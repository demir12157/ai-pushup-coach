package com.sinavkoc.app.pose

import com.sinavkoc.app.model.FormIssue
import com.sinavkoc.app.model.FormSeverity
import com.sinavkoc.app.model.PosePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldAnalyzerTest {

    private fun makeSidePose(elbowBend: Float, hipOffsetY: Float = 0f): List<PosePoint> {
        val list = MutableList(33) { PosePoint(0.5f, 0.5f, 0.1f) }
        list[0] = PosePoint(0.20f, 0.42f + elbowBend * 0.14f, 0.99f)
        list[7] = PosePoint(0.24f, 0.42f + elbowBend * 0.14f, 0.99f)
        list[11] = PosePoint(0.34f, 0.45f + elbowBend * 0.16f, 0.99f)
        list[13] = PosePoint(0.33f - elbowBend * 0.12f, 0.58f + elbowBend * 0.05f, 0.99f)
        list[15] = PosePoint(0.35f, 0.72f, 0.99f)
        list[23] = PosePoint(0.58f, 0.54f + elbowBend * 0.09f + hipOffsetY, 0.99f)
        list[25] = PosePoint(0.74f, 0.62f + elbowBend * 0.04f, 0.99f)
        list[27] = PosePoint(0.88f, 0.70f, 0.99f)
        return list
    }

    private fun makeSideWorldPose(elbowBend: Float): List<PosePoint> {
        val list = MutableList(33) { PosePoint(0f, 0f, 0.1f, 0f) }
        // Straight horizontal plank in 3D metric space (meters)
        list[11] = PosePoint(-0.45f, -0.35f + elbowBend * 0.22f, 0.99f, 0f)
        list[13] = PosePoint(-0.46f - elbowBend * 0.18f, -0.08f + elbowBend * 0.08f, 0.99f, 0f)
        list[15] = PosePoint(-0.44f, 0.20f, 0.99f, 0f)
        list[23] = PosePoint(0.05f, -0.22f + elbowBend * 0.11f, 0.99f, 0f)
        list[25] = PosePoint(0.45f, -0.11f + elbowBend * 0.05f, 0.99f, 0f)
        list[27] = PosePoint(0.82f, 0.00f, 0.99f, 0f)
        return list
    }

    @Test
    fun highPlankAccumulatesValidHoldTimeAndEmitsTenSecondMilestoneOnce() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        var t = 1000L
        val milestones = mutableListOf<Int>()
        var lastOut: HoldAnalysisOutput? = null

        // 210 frames @ 50ms = 10.5s continuous high plank hold
        repeat(210) {
            val out = analyzer.analyze(makeSidePose(0f), 480, 640, isPhoneShaking = false, nowMs = t)
            out.milestoneSecReached?.let { milestones.add(it) }
            lastOut = out
            t += 50L
        }

        val state = lastOut!!.state
        assertTrue(state.isPostureReady)
        assertTrue(state.isHoldingValid)
        assertTrue("Expected >= 10000ms hold, got ${state.totalValidHoldMs}", state.totalValidHoldMs >= 10_000L)
        assertEquals(state.totalValidHoldMs, state.bestContinuousHoldMs)
        assertEquals(listOf(10), milestones)
        assertEquals(100, state.stabilityPercent)
        assertEquals(100, state.formScore)

        val result = analyzer.buildResult(totalElapsedSec = 11, nowMs = t)
        assertEquals(HoldType.HIGH_PLANK, result.holdType)
        assertTrue(result.bestContinuousHoldMs >= 10_000L)
        assertNotNull(result.avgBodyAngle)
        assertNotNull(result.avgElbowAngle)
        assertTrue(result.avgBodyAngle!! >= 145)
        assertTrue(result.avgElbowAngle!! >= 145)
        assertTrue(result.issueCounts.isEmpty())
    }

    @Test
    fun hipSagPausesTimerResetsContinuousHoldAndShowsIdealPlankLine() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        var t = 1000L

        // Build up 2.0s of valid high plank
        repeat(41) {
            analyzer.analyze(makeSidePose(0f), 480, 640, false, t)
            t += 50L
        }
        val beforeSagTotal = analyzer.getTotalValidHoldMs()
        assertTrue(beforeSagTotal >= 1900L)

        // Now sag hips strongly: first 6 frames to settle filter + trigger sustained error
        var sawError = false
        var sawPlankGuide = false
        var lastState: HoldPoseState? = null
        repeat(6) {
            val out = analyzer.analyze(makeSidePose(0f, hipOffsetY = 0.24f), 480, 640, false, t)
            if (out.state.torsoSeverity == FormSeverity.ERROR) sawError = true
            if (out.state.showIdealPlankLine) sawPlankGuide = true
            lastState = out.state
            t += 50L
        }
        val totalOnceSagActive = analyzer.getTotalValidHoldMs()

        // 10 more frames of hip sag MUST add exactly 0ms to hold timers
        repeat(10) {
            val out = analyzer.analyze(makeSidePose(0f, hipOffsetY = 0.24f), 480, 640, false, t)
            if (out.state.torsoSeverity == FormSeverity.ERROR) sawError = true
            if (out.state.showIdealPlankLine) sawPlankGuide = true
            lastState = out.state
            t += 50L
        }

        assertTrue(sawError)
        assertTrue(sawPlankGuide)
        assertFalse(lastState!!.isHoldingValid)
        assertEquals(0L, lastState!!.currentContinuousHoldMs)
        assertEquals(totalOnceSagActive, analyzer.getTotalValidHoldMs())
        assertTrue(analyzer.getBestContinuousHoldMs() in beforeSagTotal..(beforeSagTotal + 150L))
        assertTrue(totalOnceSagActive - beforeSagTotal <= 150L)
        assertEquals(1, analyzer.getIssueCounts()[FormIssue.HIP_SAG])
    }

    @Test
    fun hipPikePausesTimerAndShowsIdealPlankLine() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        var t = 1000L

        repeat(30) {
            analyzer.analyze(makeSidePose(0f), 480, 640, false, t)
            t += 50L
        }

        var sawError = false
        var sawPlankGuide = false
        var lastState: HoldPoseState? = null
        repeat(12) {
            val out = analyzer.analyze(makeSidePose(0f, hipOffsetY = -0.24f), 480, 640, false, t)
            if (out.state.torsoSeverity == FormSeverity.ERROR) sawError = true
            if (out.state.showIdealPlankLine) sawPlankGuide = true
            lastState = out.state
            t += 50L
        }

        assertTrue(sawError)
        assertTrue(sawPlankGuide)
        assertFalse(lastState!!.isHoldingValid)
        assertEquals(0L, lastState!!.currentContinuousHoldMs)
        assertEquals(1, analyzer.getIssueCounts()[FormIssue.HIP_PIKE])
    }

    @Test
    fun rejectsStandingUprightPostureAndDoesNotIncrementTimer() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        val standingFront = MutableList(33) { PosePoint(0.5f, 0.5f, 0.1f) }.apply {
            this[11] = PosePoint(0.38f, 0.25f, 0.98f)
            this[12] = PosePoint(0.62f, 0.25f, 0.98f)
            this[13] = PosePoint(0.36f, 0.42f, 0.98f)
            this[14] = PosePoint(0.64f, 0.42f, 0.98f)
            this[15] = PosePoint(0.36f, 0.58f, 0.98f)
            this[16] = PosePoint(0.64f, 0.58f, 0.98f)
            this[23] = PosePoint(0.42f, 0.58f, 0.98f)
            this[24] = PosePoint(0.58f, 0.58f, 0.98f)
        }

        var t = 1000L
        var lastState: HoldPoseState? = null
        repeat(20) {
            lastState = analyzer.analyze(standingFront, 480, 640, false, t).state
            t += 50L
        }

        assertFalse(lastState!!.isPostureReady)
        assertFalse(lastState!!.isHoldingValid)
        assertEquals(0L, analyzer.getTotalValidHoldMs())
        assertEquals(0L, analyzer.getBestContinuousHoldMs())
    }

    @Test
    fun phoneShakePausesHoldTimerDuringImuLockout() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        var t = 1000L

        // Establish 1.0s valid hold
        repeat(21) {
            analyzer.analyze(makeSidePose(0f), 480, 640, isPhoneShaking = false, nowMs = t)
            t += 50L
        }
        val holdBeforeShake = analyzer.getTotalValidHoldMs()
        assertTrue(holdBeforeShake >= 950L)

        // Trigger IMU shake once, then feed frames during the 850ms lockout window
        val shakeOut = analyzer.analyze(makeSidePose(0f), 480, 640, isPhoneShaking = true, nowMs = t)
        assertFalse(shakeOut.state.isHoldingValid)
        t += 100L

        repeat(7) {
            val out = analyzer.analyze(makeSidePose(0f), 480, 640, isPhoneShaking = false, nowMs = t)
            assertFalse(out.state.isHoldingValid)
            t += 100L
        }
        // Total hold time MUST NOT have increased during shake lockout
        assertEquals(holdBeforeShake, analyzer.getTotalValidHoldMs())

        // After lockout (> 850ms), valid hold resumes
        t += 200L
        repeat(10) {
            analyzer.analyze(makeSidePose(0f), 480, 640, isPhoneShaking = false, nowMs = t)
            t += 50L
        }
        assertTrue(analyzer.getTotalValidHoldMs() > holdBeforeShake)
    }

    @Test
    fun bottomHoldRequiresBentElbowsAndCountsDeepHold() {
        val analyzer = HoldAnalyzer(HoldType.BOTTOM_HOLD)
        var t = 1000L

        // Straight arms (high plank) must NOT count for BOTTOM_HOLD
        var lastStraightState: HoldPoseState? = null
        repeat(12) {
            lastStraightState = analyzer.analyze(makeSidePose(elbowBend = 0f), 480, 640, false, t).state
            t += 50L
        }
        assertFalse(lastStraightState!!.isHoldingValid)
        assertEquals(FormSeverity.ERROR, lastStraightState!!.armSeverity)
        assertEquals(0L, analyzer.getTotalValidHoldMs())
        assertTrue((analyzer.getIssueCounts()[FormIssue.SHALLOW_DEPTH] ?: 0) >= 1)

        // Drop into bent-elbow bottom hold (elbow <= 115 deg, straight body >= 140 deg)
        var lastDeepState: HoldPoseState? = null
        repeat(50) {
            lastDeepState = analyzer.analyze(makeSidePose(elbowBend = 1f), 480, 640, false, t).state
            t += 50L
        }
        assertTrue(lastDeepState!!.isHoldingValid)
        assertEquals(FormSeverity.GOOD, lastDeepState!!.armSeverity)
        assertTrue("Expected >= 2000ms bottom hold, got ${analyzer.getTotalValidHoldMs()}", analyzer.getTotalValidHoldMs() >= 2000L)
        assertTrue(analyzer.getBestContinuousHoldMs() >= 2000L)
    }

    @Test
    fun tracksBestContinuousHoldVsTotalValidHoldAcrossTwoSeparateHolds() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        var t = 1000L

        // First hold: ~3.0s
        repeat(61) {
            analyzer.analyze(makeSidePose(0f), 480, 640, false, t)
            t += 50L
        }
        val firstHoldMs = analyzer.getBestContinuousHoldMs()
        assertTrue("First hold should be ~3000ms, got $firstHoldMs", firstHoldMs >= 2900L)

        // Break form with sustained hip sag (resets currentContinuousHoldMs to 0)
        repeat(12) {
            analyzer.analyze(makeSidePose(0f, hipOffsetY = 0.24f), 480, 640, false, t)
            t += 50L
        }

        // Second shorter hold: ~1.5s
        var lastState: HoldPoseState? = null
        repeat(35) {
            lastState = analyzer.analyze(makeSidePose(0f), 480, 640, false, t).state
            t += 50L
        }

        assertTrue(lastState!!.isHoldingValid)
        // Best continuous remains the 3.0s first hold
        assertTrue(analyzer.getBestContinuousHoldMs() in firstHoldMs..(firstHoldMs + 150L))
        // Current continuous is the shorter ~1.5s second hold
        assertTrue(lastState!!.currentContinuousHoldMs in 1000L..2000L)
        // Total valid hold combines both holds (> best continuous)
        assertTrue(analyzer.getTotalValidHoldMs() > analyzer.getBestContinuousHoldMs() + 900L)
        assertTrue(analyzer.getStabilityPercent() < 100)
    }

    @Test
    fun supports3DWorldLandmarksAndResetClearsAllCounters() {
        val analyzer = HoldAnalyzer(HoldType.HIGH_PLANK)
        var t = 1000L

        repeat(25) {
            analyzer.analyze(
                landmarks = makeSidePose(0f),
                imageWidth = 480,
                imageHeight = 640,
                isPhoneShaking = false,
                nowMs = t,
                worldLandmarks = makeSideWorldPose(0f)
            )
            t += 50L
        }
        assertTrue(analyzer.getTotalValidHoldMs() >= 1000L)

        analyzer.reset(HoldType.BOTTOM_HOLD)
        assertEquals(0L, analyzer.getTotalValidHoldMs())
        assertEquals(0L, analyzer.getBestContinuousHoldMs())
        assertTrue(analyzer.getIssueCounts().isEmpty())
        assertEquals(100, analyzer.getStabilityPercent())
        assertEquals(100, analyzer.getFormScore())
    }
}
