package com.sinavkoc.app.pose

import com.sinavkoc.app.model.FormIssue
import com.sinavkoc.app.model.FormSeverity
import com.sinavkoc.app.model.PosePoint
import com.sinavkoc.app.model.PushupCatalog
import com.sinavkoc.app.model.PushupVariationId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PushupAnalyzerTest {

    private fun makeSidePose(elbowBend: Float, hipSag: Float = 0f): List<PosePoint> {
        val list = MutableList(33) { PosePoint(0.5f, 0.5f, 0.1f) }
        list[0] = PosePoint(0.20f, 0.42f + elbowBend * 0.14f, 0.99f)
        list[7] = PosePoint(0.24f, 0.42f + elbowBend * 0.14f, 0.99f)
        list[11] = PosePoint(0.34f, 0.45f + elbowBend * 0.16f, 0.99f)
        list[13] = PosePoint(0.33f - elbowBend * 0.12f, 0.58f + elbowBend * 0.05f, 0.99f)
        list[15] = PosePoint(0.35f, 0.72f, 0.99f)
        list[23] = PosePoint(0.58f, 0.54f + elbowBend * 0.09f + hipSag, 0.99f)
        list[25] = PosePoint(0.74f, 0.62f + elbowBend * 0.04f, 0.99f)
        list[27] = PosePoint(0.88f, 0.70f, 0.99f)
        return list
    }

    @Test
    fun oneEuroFilterDampsStationaryJitterAndTracksFastMotion() {
        val filter = OneEuroFilter1D(minCutoff = 1.5f, beta = 10.0f)
        var last = 0f
        // Feed alternating +-0.02 jitter around 0.50
        for (i in 0 until 30) {
            val raw = 0.50f + if (i % 2 == 0) 0.02f else -0.02f
            last = filter.filter(raw, 1f / 30f)
        }
        // Filtered value stays close to 0.50 (jitter heavily damped)
        assertTrue(abs(last - 0.50f) < 0.012f)

        // Now ramp rapidly toward 0.80 — filter should follow smoothly with minimal lag
        for (i in 1..15) {
            last = filter.filter(0.50f + i * 0.02f, 1f / 30f)
        }
        assertTrue(last > 0.72f)
    }

    @Test
    fun landmarkSmootherGuardsAgainstLowConfidenceTeleportSpike() {
        val smoother = LandmarkStreamSmoother()
        val normal = makeSidePose(0f)
        smoother.smooth(normal, 1000L)
        val stable = smoother.smooth(normal, 1033L)

        // Single-frame low-confidence teleport spike on wrist
        val glitched = normal.toMutableList()
        glitched[15] = PosePoint(0.95f, 0.10f, 0.25f)
        val filtered = smoother.smooth(glitched, 1066L)

        // Wrist should barely budge from its stable position
        assertTrue(abs(filtered[15].x - stable[15].x) < 0.08f)
    }

    @Test
    fun countsValidSidePushupWithRealisticTiming() {
        val analyzer = PushupAnalyzer(PushupCatalog.get(PushupVariationId.STANDARD))
        var t = 1000L
        repeat(8) {
            analyzer.analyze(makeSidePose(0f), 480, 640, false, t)
            t += 50L
        }
        repeat(12) {
            analyzer.analyze(makeSidePose(1f), 480, 640, false, t)
            t += 60L
        }
        repeat(12) {
            analyzer.analyze(makeSidePose(0f), 480, 640, false, t)
            t += 60L
        }
        assertEquals(1, analyzer.getReps())
    }

    @Test
    fun countsDeepKneePushupWhenShouldersReachWristLevel() {
        val analyzer = PushupAnalyzer(PushupCatalog.get(PushupVariationId.KNEE))
        fun kneePose(bend: Float): List<PosePoint> {
            val list = MutableList(33) { PosePoint(0.5f, 0.5f, 0.1f) }
            list[7] = PosePoint(0.28f, 0.44f + bend * 0.24f, 0.95f)
            list[11] = PosePoint(0.35f, 0.48f + bend * 0.24f, 0.95f)
            list[13] = PosePoint(0.33f - bend * 0.14f, 0.60f + bend * 0.08f, 0.95f)
            list[15] = PosePoint(0.35f, 0.72f, 0.95f)
            list[23] = PosePoint(0.50f, 0.61f + bend * 0.09f, 0.95f)
            list[25] = PosePoint(0.65f, 0.73f, 0.95f)
            list[27] = PosePoint(0.75f, 0.69f, 0.30f)
            return list
        }

        var t = 1000L
        repeat(8) {
            analyzer.analyze(kneePose(0f), 480, 640, false, t)
            t += 60L
        }
        repeat(12) {
            analyzer.analyze(kneePose(1f), 480, 640, false, t)
            t += 70L
        }
        repeat(12) {
            analyzer.analyze(kneePose(0f), 480, 640, false, t)
            t += 70L
        }
        assertEquals(1, analyzer.getReps())
    }

    @Test
    fun countsFrontFacingPushup() {
        val analyzer = PushupAnalyzer(PushupCatalog.get(PushupVariationId.STANDARD))
        fun frontPose(bend: Float): List<PosePoint> {
            val list = MutableList(33) { PosePoint(0.5f, 0.5f, 0.1f) }
            list[0] = PosePoint(0.50f, 0.34f + bend * 0.18f, 0.98f)
            list[11] = PosePoint(0.32f, 0.38f + bend * 0.20f, 0.98f)
            list[12] = PosePoint(0.68f, 0.38f + bend * 0.20f, 0.98f)
            list[13] = PosePoint(0.24f - bend * 0.12f, 0.54f + bend * 0.05f, 0.98f)
            list[14] = PosePoint(0.76f + bend * 0.12f, 0.54f + bend * 0.05f, 0.98f)
            list[15] = PosePoint(0.26f, 0.72f, 0.98f)
            list[16] = PosePoint(0.74f, 0.72f, 0.98f)
            list[23] = PosePoint(0.40f, 0.48f + bend * 0.10f, 0.90f)
            list[24] = PosePoint(0.60f, 0.48f + bend * 0.10f, 0.90f)
            return list
        }

        var t = 1000L
        var lastFront = false
        repeat(10) {
            val out = analyzer.analyze(frontPose(0f), 480, 640, false, t)
            lastFront = out.state.isFrontView
            t += 60L
        }
        assertTrue(lastFront)
        repeat(12) {
            analyzer.analyze(frontPose(1f), 480, 640, false, t)
            t += 70L
        }
        repeat(12) {
            analyzer.analyze(frontPose(0f), 480, 640, false, t)
            t += 70L
        }
        assertEquals(1, analyzer.getReps())
    }

    @Test
    fun doesNotCountStandingUprightInFrontView() {
        val analyzer = PushupAnalyzer(PushupCatalog.get(PushupVariationId.STANDARD))
        val standing = MutableList(33) { PosePoint(0.5f, 0.5f, 0.1f) }.apply {
            this[11] = PosePoint(0.38f, 0.25f, 0.98f)
            this[12] = PosePoint(0.62f, 0.25f, 0.98f)
            this[13] = PosePoint(0.36f, 0.42f, 0.98f)
            this[14] = PosePoint(0.64f, 0.42f, 0.98f)
            this[15] = PosePoint(0.36f, 0.58f, 0.98f)
            this[16] = PosePoint(0.64f, 0.58f, 0.98f)
            // Tall vertical torso (> 1.45x shoulder width)
            this[23] = PosePoint(0.42f, 0.58f, 0.98f)
            this[24] = PosePoint(0.58f, 0.58f, 0.98f)
        }
        var t = 1000L
        var ready = true
        repeat(10) {
            val out = analyzer.analyze(standing, 480, 640, false, t)
            ready = out.state.isPostureReady
            t += 60L
        }
        assertFalse(ready)
        assertEquals(0, analyzer.getReps())
    }

    @Test
    fun blocksCountingWhilePhoneIsShaking() {
        val analyzer = PushupAnalyzer(PushupCatalog.get(PushupVariationId.STANDARD))
        var t = 1000L
        repeat(12) {
            analyzer.analyze(makeSidePose(if (it % 2 == 0) 0f else 1f), 480, 640, isPhoneShaking = true, nowMs = t)
            t += 200L
        }
        assertEquals(0, analyzer.getReps())
    }

    @Test
    fun detectsHipSagShowsIdealPlankLineAndRejectsRedRep() {
        val analyzer = PushupAnalyzer(PushupCatalog.get(PushupVariationId.STANDARD))
        var sawError = false
        var sawPlankGuide = false
        var t = 1000L
        repeat(10) {
            val out = analyzer.analyze(makeSidePose(0f, hipSag = 0.22f), 480, 640, false, t)
            if (out.state.torsoSeverity == FormSeverity.ERROR) sawError = true
            if (out.state.showIdealPlankLine) sawPlankGuide = true
            t += 60L
        }
        repeat(12) {
            analyzer.analyze(makeSidePose(1f, hipSag = 0.22f), 480, 640, false, t)
            t += 70L
        }
        repeat(12) {
            analyzer.analyze(makeSidePose(0f, hipSag = 0.22f), 480, 640, false, t)
            t += 70L
        }
        assertTrue(sawError)
        assertTrue(sawPlankGuide)
        assertEquals(0, analyzer.getReps())
        assertTrue((analyzer.getIssueCounts()[FormIssue.HIP_SAG] ?: 0) > 0)
    }
}
