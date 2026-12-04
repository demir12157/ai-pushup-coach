package com.sinavkoc.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import com.sinavkoc.app.model.PosePoint
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class PoseLandmarkerHelper(
    context: Context,
    private val onResult: (
        points: List<PosePoint>,
        worldPoints: List<PosePoint>,
        imageWidth: Int,
        imageHeight: Int,
        fps: Int
    ) -> Unit,
    private val onError: (String) -> Unit
) {
    private var poseLandmarker: PoseLandmarker? = null

    // Reusable buffers to eliminate per-frame heap allocations & GC stutters
    private var rawBuffer: Bitmap? = null
    private var packedBuffer: ByteBuffer? = null
    private var rowScratch: ByteArray? = null
    private val rotatedRing = arrayOfNulls<Bitmap>(3)
    private var ringIndex = 0
    private val transformMatrix = Matrix()

    // Zero-lag backpressure gate: never pile up frames in MediaPipe queue
    private val isProcessing = AtomicBoolean(false)
    private val lastSubmitMs = AtomicLong(0L)

    // Rolling FPS meter
    private var fpsWindowStartMs = SystemClock.uptimeMillis()
    private var fpsFrameCount = 0
    @Volatile
    private var currentFps = 0

    init {
        poseLandmarker = createLandmarker(context, Delegate.GPU)
            ?: createLandmarker(context, Delegate.CPU)

        if (poseLandmarker == null) {
            onError("AI Pose modeli başlatılamadı")
        }
    }

    private fun createLandmarker(context: Context, delegate: Delegate): PoseLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath("pose_landmarker_full.task")
                .setDelegate(delegate)
                .build()

            val options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.50f)
                .setMinPosePresenceConfidence(0.50f)
                .setMinTrackingConfidence(0.50f)
                .setResultListener { result: PoseLandmarkerResult, input ->
                    isProcessing.set(false)
                    updateFps()

                    val imgW = input.width
                    val imgH = input.height
                    val firstPose = result.landmarks().firstOrNull()
                    val firstWorld = result.worldLandmarks().firstOrNull()

                    val points = firstPose?.map { lm ->
                        PosePoint(
                            x = lm.x(),
                            y = lm.y(),
                            visibility = lm.visibility().orElse(0.5f),
                            z = lm.z()
                        )
                    } ?: emptyList()

                    val worldPoints = firstWorld?.map { lm ->
                        PosePoint(
                            x = lm.x(),
                            y = lm.y(),
                            visibility = lm.visibility().orElse(0.5f),
                            z = lm.z()
                        )
                    } ?: emptyList()

                    onResult(points, worldPoints, imgW, imgH, currentFps)
                }
                .setErrorListener { e ->
                    isProcessing.set(false)
                    onError(e.message ?: "Pose takip hatası")
                }
                .build()

            PoseLandmarker.createFromOptions(context, options)
        } catch (_: Exception) {
            null
        }
    }

    private fun updateFps() {
        fpsFrameCount += 1
        val now = SystemClock.uptimeMillis()
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1000L) {
            currentFps = ((fpsFrameCount * 1000L) / elapsed).toInt()
            fpsFrameCount = 0
            fpsWindowStartMs = now
        }
    }

    fun detectLiveStream(imageProxy: ImageProxy, isFrontCamera: Boolean) {
        val landmarker = poseLandmarker
        if (landmarker == null) {
            imageProxy.close()
            return
        }

        val nowMs = SystemClock.uptimeMillis()
        // Safety release if MediaPipe ever silently drops a frame
        if (isProcessing.get() && (nowMs - lastSubmitMs.get() > 1000L)) {
            isProcessing.set(false)
        }
        // Drop incoming frame immediately if MediaPipe is still busy -> minimum latency!
        if (!isProcessing.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }

        try {
            val w = imageProxy.width
            val h = imageProxy.height
            val plane = imageProxy.planes[0]
            val srcBuf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride

            val raw = rawBuffer?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                    rawBuffer?.recycle()
                    rawBuffer = it
                }

            srcBuf.rewind()
            val expectedRowBytes = w * 4
            if (pixelStride == 4 && rowStride == expectedRowBytes) {
                raw.copyPixelsFromBuffer(srcBuf)
            } else {
                // Stride-safe copy for hardware-aligned GPU buffers (Samsung/Snapdragon/MediaTek)
                val packedSize = expectedRowBytes * h
                val packed = packedBuffer?.takeIf { it.capacity() == packedSize }
                    ?: ByteBuffer.allocateDirect(packedSize).also { packedBuffer = it }
                val rowTmp = rowScratch?.takeIf { it.size == expectedRowBytes }
                    ?: ByteArray(expectedRowBytes).also { rowScratch = it }

                packed.rewind()
                for (row in 0 until h) {
                    srcBuf.position(row * rowStride)
                    srcBuf.get(rowTmp, 0, expectedRowBytes)
                    packed.put(rowTmp, 0, expectedRowBytes)
                }
                packed.rewind()
                raw.copyPixelsFromBuffer(packed)
            }

            val rotation = imageProxy.imageInfo.rotationDegrees
            val swapped = (rotation == 90 || rotation == 270)
            val outW = if (swapped) h else w
            val outH = if (swapped) w else h

            val slot = ringIndex % rotatedRing.size
            ringIndex = (ringIndex + 1) % rotatedRing.size
            val dst = rotatedRing[slot]?.takeIf { it.width == outW && it.height == outH }
                ?: Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also {
                    rotatedRing[slot]?.recycle()
                    rotatedRing[slot] = it
                }

            transformMatrix.reset()
            // Translate center to origin, rotate, mirror if front camera, translate to output center
            transformMatrix.postTranslate(-w / 2f, -h / 2f)
            if (rotation != 0) {
                transformMatrix.postRotate(rotation.toFloat())
            }
            if (isFrontCamera) {
                transformMatrix.postScale(-1f, 1f)
            }
            transformMatrix.postTranslate(outW / 2f, outH / 2f)

            val canvas = Canvas(dst)
            canvas.drawBitmap(raw, transformMatrix, null)

            lastSubmitMs.set(nowMs)
            val mpImage = BitmapImageBuilder(dst).build()
            landmarker.detectAsync(mpImage, nowMs)
        } catch (_: Exception) {
            isProcessing.set(false)
        } finally {
            imageProxy.close()
        }
    }

    fun close() {
        isProcessing.set(false)
        try {
            poseLandmarker?.close()
        } catch (_: Exception) {
        }
        poseLandmarker = null
        rawBuffer?.recycle()
        rawBuffer = null
        for (i in rotatedRing.indices) {
            rotatedRing[i]?.recycle()
            rotatedRing[i] = null
        }
    }
}
