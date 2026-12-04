package com.sinavkoc.app.pose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import com.sinavkoc.app.model.FormIssue
import com.sinavkoc.app.model.LivePoseState
import com.sinavkoc.app.model.PosePoint
import com.sinavkoc.app.model.PushupVariation
import com.sinavkoc.app.model.RepRecord
import com.sinavkoc.app.model.WorkoutSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class AnalyzedVideoFrame(
    val timestampMs: Long,
    val thumbnail: Bitmap,
    val poseState: LivePoseState,
    val repCompleted: RepRecord? = null
)

data class VideoRepMarker(
    val rep: RepRecord,
    val frameIndex: Int,
    val timestampMs: Long
)

data class VideoAnalysisResult(
    val variation: PushupVariation,
    val durationMs: Long,
    val sampledFps: Int,
    val frames: List<AnalyzedVideoFrame>,
    val repMarkers: List<VideoRepMarker>,
    val totalReps: Int,
    val avgFormScore: Int,
    val avgMinElbowAngle: Int?,
    val avgTempoMs: Long?,
    val bestRepNumber: Int?,
    val issueCounts: Map<FormIssue, Int>
) {
    fun recycleBitmaps() {
        frames.forEach { frame ->
            if (!frame.thumbnail.isRecycled) {
                frame.thumbnail.recycle()
            }
        }
    }

    fun toWorkoutSession(): WorkoutSession {
        val durationSec = ((durationMs + 500L) / 1000L).toInt().coerceAtLeast(1)
        val calories = ((totalReps * variation.caloriesPerRep) * 10f).roundToInt() / 10f
        return WorkoutSession(
            id = "${System.currentTimeMillis()}",
            timestampMs = System.currentTimeMillis(),
            variationId = variation.id,
            reps = totalReps,
            targetReps = null,
            durationSec = durationSec,
            avgFormScore = avgFormScore,
            calories = calories,
            issueCounts = issueCounts
        )
    }
}

class VideoPoseAnalyzer(private val context: Context) {

    companion object {
        private const val MODEL_ASSET_PATH = "pose_landmarker_full.task"
        private const val MAX_ANALYSIS_WIDTH = 480
        private const val MAX_ANALYSIS_HEIGHT = 854
        private const val MAX_THUMB_SIDE = 320
        private const val MAX_STORED_FRAMES = 300
    }

    suspend fun analyzeVideo(
        uri: Uri,
        variation: PushupVariation,
        sampleFps: Int = 10,
        maxDurationMs: Long = 60_000L,
        onProgress: (percent: Int, currentFrame: Int, totalFrames: Int) -> Unit = { _, _, _ -> }
    ): VideoAnalysisResult = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        var landmarker: PoseLandmarker? = null
        var usingGpu = false
        val frames = mutableListOf<AnalyzedVideoFrame>()
        val repMarkers = mutableListOf<VideoRepMarker>()
        val thumbPaint = Paint(Paint.FILTER_BITMAP_FLAG)

        try {
            retriever.setDataSource(context, uri)

            val rawDurationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L

            if (rawDurationMs <= 0L) {
                throw IllegalArgumentException("Video süresi okunamadı. Lütfen geçerli bir video seç.")
            }

            val effectiveDurationMs = rawDurationMs.coerceAtMost(maxDurationMs)
            val metaW = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val metaH = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0

            val (displayW, displayH) = if (rotation == 90 || rotation == 270) {
                metaH to metaW
            } else {
                metaW to metaH
            }

            val (targetAnalysisW, targetAnalysisH) = computeBoundedSize(
                srcW = displayW,
                srcH = displayH,
                maxW = MAX_ANALYSIS_WIDTH,
                maxH = MAX_ANALYSIS_HEIGHT
            )

            val clampedFps = sampleFps.coerceIn(5, 15)
            val desiredStepMs = (1000L / clampedFps).coerceAtLeast(66L)
            val rawFrameCount = ((effectiveDurationMs / desiredStepMs) + 1L).toInt().coerceAtLeast(1)
            val stepMs = if (rawFrameCount > MAX_STORED_FRAMES) {
                (effectiveDurationMs / (MAX_STORED_FRAMES - 1).coerceAtLeast(1)).coerceAtLeast(desiredStepMs)
            } else {
                desiredStepMs
            }
            val actualFps = (1000.0 / stepMs.toDouble()).roundToInt().coerceAtLeast(1)

            val timestampsMs = buildList {
                var t = 0L
                while (t <= effectiveDurationMs && size < MAX_STORED_FRAMES) {
                    add(t)
                    t += stepMs
                }
                if (isEmpty()) add(0L)
            }

            landmarker = createVideoLandmarker(Delegate.GPU)?.also { usingGpu = true }
                ?: createVideoLandmarker(Delegate.CPU).also { usingGpu = false }
                ?: throw IllegalStateException("AI Pose modeli başlatılamadı.")

            val pushupAnalyzer = PushupAnalyzer(variation)
            val totalFrames = timestampsMs.size
            var lastMonotonicTsMs = 0L

            onProgress(0, 0, totalFrames)

            for ((index, rawMs) in timestampsMs.withIndex()) {
                currentCoroutineContext().ensureActive()

                val analysisBitmap = extractScaledArgbFrame(
                    retriever = retriever,
                    timeUs = rawMs * 1000L,
                    targetW = targetAnalysisW,
                    targetH = targetAnalysisH
                )

                if (analysisBitmap != null) {
                    try {
                        // Strictly monotonically increasing (> 0L) for both MediaPipe VIDEO mode and PushupAnalyzer
                        val monotonicTsMs = maxOf(rawMs + 1L, lastMonotonicTsMs + 1L)
                        lastMonotonicTsMs = monotonicTsMs

                        val mpImage = BitmapImageBuilder(analysisBitmap).build()
                        val detectionResult: PoseLandmarkerResult? = try {
                            landmarker?.detectForVideo(mpImage, monotonicTsMs)
                        } catch (e: Exception) {
                            if (usingGpu) {
                                // Fallback cleanly to CPU delegate if GPU fails mid-stream on some GPUs
                                try {
                                    landmarker?.close()
                                } catch (_: Exception) {
                                }
                                landmarker = createVideoLandmarker(Delegate.CPU)
                                usingGpu = false
                                try {
                                    landmarker?.detectForVideo(mpImage, monotonicTsMs)
                                } catch (_: Exception) {
                                    null
                                }
                            } else {
                                null
                            }
                        }

                        val firstPose = detectionResult?.landmarks()?.firstOrNull()
                        val firstWorld = detectionResult?.worldLandmarks()?.firstOrNull()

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

                        val output = pushupAnalyzer.analyze(
                            landmarks = points,
                            imageWidth = analysisBitmap.width,
                            imageHeight = analysisBitmap.height,
                            isPhoneShaking = false,
                            nowMs = monotonicTsMs,
                            worldLandmarks = worldPoints,
                            fps = actualFps
                        )

                        val thumbnail = createCompactThumbnail(analysisBitmap, thumbPaint)
                        val frameIndex = frames.size
                        frames.add(
                            AnalyzedVideoFrame(
                                timestampMs = rawMs,
                                thumbnail = thumbnail,
                                poseState = output.state,
                                repCompleted = output.repCompleted
                            )
                        )

                        output.repCompleted?.let { rep ->
                            repMarkers.add(
                                VideoRepMarker(
                                    rep = rep,
                                    frameIndex = frameIndex,
                                    timestampMs = rawMs
                                )
                            )
                        }
                    } finally {
                        if (!analysisBitmap.isRecycled) {
                            analysisBitmap.recycle()
                        }
                    }
                }

                val currentCount = index + 1
                val percent = ((currentCount * 100f) / totalFrames.toFloat())
                    .roundToInt()
                    .coerceIn(0, 100)
                onProgress(percent, currentCount, totalFrames)
            }

            if (frames.isEmpty()) {
                throw IllegalStateException("Videodan kare çıkarılamadı. Farklı bir video formatı dene.")
            }

            currentCoroutineContext().ensureActive()

            val totalReps = pushupAnalyzer.getReps()
            val avgFormScore = if (repMarkers.isNotEmpty()) {
                pushupAnalyzer.getAverageScore()
            } else {
                0
            }
            val avgMinElbowAngle = repMarkers
                .takeIf { it.isNotEmpty() }
                ?.map { it.rep.minElbowAngle }
                ?.average()
                ?.roundToInt()
            val avgTempoMs = repMarkers
                .takeIf { it.isNotEmpty() }
                ?.map { it.rep.durationMs }
                ?.average()
                ?.roundToLong()
            val bestRepNumber = repMarkers
                .sortedWith(
                    compareByDescending<VideoRepMarker> { it.rep.score }
                        .thenBy { it.rep.issues.size }
                        .thenBy { it.rep.minElbowAngle }
                        .thenBy { it.rep.repNumber }
                )
                .firstOrNull()
                ?.rep
                ?.repNumber

            VideoAnalysisResult(
                variation = variation,
                durationMs = effectiveDurationMs,
                sampledFps = actualFps,
                frames = frames,
                repMarkers = repMarkers,
                totalReps = totalReps,
                avgFormScore = avgFormScore,
                avgMinElbowAngle = avgMinElbowAngle,
                avgTempoMs = avgTempoMs,
                bestRepNumber = bestRepNumber,
                issueCounts = pushupAnalyzer.getIssueCounts()
            )
        } catch (t: Throwable) {
            frames.forEach { frame ->
                if (!frame.thumbnail.isRecycled) {
                    frame.thumbnail.recycle()
                }
            }
            frames.clear()
            throw t
        } finally {
            try {
                landmarker?.close()
            } catch (_: Exception) {
            }
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun createVideoLandmarker(delegate: Delegate): PoseLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_ASSET_PATH)
                .setDelegate(delegate)
                .build()

            val options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.VIDEO)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.45f)
                .setMinPosePresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.45f)
                .build()

            PoseLandmarker.createFromOptions(context, options)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractScaledArgbFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        targetW: Int,
        targetH: Int
    ): Bitmap? {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST,
                targetW,
                targetH
            ) ?: retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                targetW,
                targetH
            )
        } else {
            val full = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val (scaledW, scaledH) = computeBoundedSize(
                srcW = full.width,
                srcH = full.height,
                maxW = MAX_ANALYSIS_WIDTH,
                maxH = MAX_ANALYSIS_HEIGHT
            )
            if (scaledW < full.width || scaledH < full.height) {
                val scaled = Bitmap.createScaledBitmap(full, scaledW, scaledH, true)
                if (scaled !== full && !full.isRecycled) {
                    full.recycle()
                }
                scaled
            } else {
                full
            }
        } ?: return null

        return if (raw.config == Bitmap.Config.ARGB_8888) {
            raw
        } else {
            val argb: Bitmap? = raw.copy(Bitmap.Config.ARGB_8888, false)
            if (!raw.isRecycled) {
                raw.recycle()
            }
            argb
        }
    }

    private fun createCompactThumbnail(source: Bitmap, paint: Paint): Bitmap {
        val (thumbW, thumbH) = computeBoundedSize(
            srcW = source.width,
            srcH = source.height,
            maxW = MAX_THUMB_SIDE,
            maxH = MAX_THUMB_SIDE
        )
        val thumb = Bitmap.createBitmap(thumbW, thumbH, Bitmap.Config.RGB_565)
        val canvas = Canvas(thumb)
        val srcRect = Rect(0, 0, source.width, source.height)
        val dstRect = Rect(0, 0, thumbW, thumbH)
        canvas.drawBitmap(source, srcRect, dstRect, paint)
        return thumb
    }

    private fun computeBoundedSize(srcW: Int, srcH: Int, maxW: Int, maxH: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) {
            return maxW to maxH
        }
        val scale = minOf(
            1f,
            maxW.toFloat() / srcW.toFloat(),
            maxH.toFloat() / srcH.toFloat()
        )
        val outW = (srcW * scale).roundToInt().coerceAtLeast(16)
        val outH = (srcH * scale).roundToInt().coerceAtLeast(16)
        return outW to outH
    }
}
