package com.sinavkoc.app.pose

import com.sinavkoc.app.model.PosePoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 1€ (One-Euro) adaptive low-pass filter (Casiez et al., CHI 2012).
 * Minimizes jitter when joints are still while keeping near-zero lag during fast motion.
 */
class OneEuroFilter1D(
    private val minCutoff: Float = 1.5f,
    private val beta: Float = 10.0f,
    private val dCutoff: Float = 1.0f
) {
    private var prevValue: Float? = null
    private var prevDeriv: Float = 0f

    fun reset() {
        prevValue = null
        prevDeriv = 0f
    }

    fun filter(value: Float, dtSec: Float): Float {
        val dt = dtSec.coerceIn(1f / 120f, 0.25f)
        val prev = prevValue
        if (prev == null) {
            prevValue = value
            prevDeriv = 0f
            return value
        }

        val rawDeriv = (value - prev) / dt
        val alphaD = alpha(dCutoff, dt)
        val smoothedDeriv = prevDeriv + alphaD * (rawDeriv - prevDeriv)
        prevDeriv = smoothedDeriv

        val cutoff = minCutoff + beta * abs(smoothedDeriv)
        val alphaX = alpha(cutoff, dt)
        val filtered = prev + alphaX * (value - prev)
        prevValue = filtered
        return filtered
    }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = (1.0 / (2.0 * PI * cutoff.coerceAtLeast(0.01f))).toFloat()
        return 1.0f / (1.0f + tau / dt)
    }
}

/**
 * Multi-landmark 3D One-Euro smoother with single-frame teleport / occlusion spike guard.
 */
class LandmarkStreamSmoother(
    private val landmarkCount: Int = 33,
    minCutoff: Float = 1.6f,
    beta: Float = 12.0f,
    private val maxSingleFrameJump: Float = 0.25f
) {
    private val xFilters = Array(landmarkCount) { OneEuroFilter1D(minCutoff, beta) }
    private val yFilters = Array(landmarkCount) { OneEuroFilter1D(minCutoff, beta) }
    private val zFilters = Array(landmarkCount) { OneEuroFilter1D(minCutoff, beta * 0.7f) }
    private var lastPoints: List<PosePoint> = emptyList()
    private var lastTimestampMs: Long = 0L

    fun reset() {
        for (i in 0 until landmarkCount) {
            xFilters[i].reset()
            yFilters[i].reset()
            zFilters[i].reset()
        }
        lastPoints = emptyList()
        lastTimestampMs = 0L
    }

    fun smooth(raw: List<PosePoint>, nowMs: Long): List<PosePoint> {
        if (raw.size < landmarkCount) {
            reset()
            return raw
        }

        val dtSec = if (lastTimestampMs == 0L) {
            1f / 30f
        } else {
            ((nowMs - lastTimestampMs).coerceAtLeast(8L)) / 1000f
        }
        lastTimestampMs = nowMs

        // If tracking paused > 600ms, re-seed cleanly without drag
        if (dtSec > 0.6f || lastPoints.size != landmarkCount) {
            reset()
            lastTimestampMs = nowMs
            val seeded = raw.mapIndexed { i, p ->
                PosePoint(
                    x = xFilters[i].filter(p.x, 1f / 30f),
                    y = yFilters[i].filter(p.y, 1f / 30f),
                    visibility = p.visibility,
                    z = zFilters[i].filter(p.z, 1f / 30f)
                )
            }
            lastPoints = seeded
            return seeded
        }

        val out = ArrayList<PosePoint>(landmarkCount)
        for (i in 0 until landmarkCount) {
            val prev = lastPoints[i]
            val curr = raw[i]
            val jump = hypot((curr.x - prev.x).toDouble(), (curr.y - prev.y).toDouble()).toFloat()

            // Teleport guard: reject implausible 1-frame low-confidence occlusion spikes
            val usePoint = if (jump > maxSingleFrameJump && curr.visibility < 0.55f) {
                PosePoint(
                    x = prev.x + (curr.x - prev.x) * 0.15f,
                    y = prev.y + (curr.y - prev.y) * 0.15f,
                    visibility = prev.visibility * 0.8f + curr.visibility * 0.2f,
                    z = prev.z + (curr.z - prev.z) * 0.15f
                )
            } else {
                curr
            }

            val fx = xFilters[i].filter(usePoint.x, dtSec)
            val fy = yFilters[i].filter(usePoint.y, dtSec)
            val fz = zFilters[i].filter(usePoint.z, dtSec)
            val fVis = prev.visibility * 0.55f + usePoint.visibility * 0.45f

            out.add(PosePoint(x = fx, y = fy, visibility = fVis, z = fz))
        }

        lastPoints = out
        return out
    }
}
