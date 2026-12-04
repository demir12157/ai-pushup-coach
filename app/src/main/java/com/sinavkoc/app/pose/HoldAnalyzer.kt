package com.sinavkoc.app.pose

import com.sinavkoc.app.model.FormIssue
import com.sinavkoc.app.model.FormSeverity
import com.sinavkoc.app.model.PosePoint
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class HoldType(
    val title: String,
    val shortTitle: String,
    val description: String,
    val minBodyAngle: Float,
    val minElbowAngle: Float?,
    val maxElbowAngle: Float?,
    val targetCue: String
) {
    HIGH_PLANK(
        title = "Yüksek Plank Tutuşu",
        shortTitle = "Yüksek Plank",
        description = "Kollar tam gergin (≥ 145°), vücut omuzdan topuğa düz çizgide sabit core ve omuz tutuşu.",
        minBodyAngle = 145f,
        minElbowAngle = 145f,
        maxElbowAngle = null,
        targetCue = "Kollarını düz kilitle ve kalçanı sıkarak plank çizgisini koru"
    ),
    BOTTOM_HOLD(
        title = "Dip Şınav Tutuşu",
        shortTitle = "Dip Tutuş",
        description = "Dirsekler bükülü (≤ 115°), göğüs yere yakın pozisyonda izometrik göğüs ve triceps tutuşu.",
        minBodyAngle = 140f,
        minElbowAngle = null,
        maxElbowAngle = 115f,
        targetCue = "Dirseklerini büküp göğsünü yere yakın sabit tut"
    )
}

data class HoldPoseState(
    val holdType: HoldType,
    val isHoldingValid: Boolean = false,
    val isPostureReady: Boolean = false,
    val currentContinuousHoldMs: Long = 0L,
    val bestContinuousHoldMs: Long = 0L,
    val totalValidHoldMs: Long = 0L,
    val elbowAngle: Int? = null,
    val bodyAngle: Int? = null,
    val formScore: Int = 100,
    val stabilityPercent: Int = 100,
    val severity: FormSeverity = FormSeverity.WARNING,
    val torsoSeverity: FormSeverity = FormSeverity.GOOD,
    val armSeverity: FormSeverity = FormSeverity.GOOD,
    val feedbackText: String = "Pozisyon al — formun doğru olduğunda sayaç otomatik başlar",
    val showIdealPlankLine: Boolean = false,
    val landmarks: List<PosePoint> = emptyList(),
    val activeSideRight: Boolean = false,
    val isFrontView: Boolean = false,
    val imageWidth: Int = 480,
    val imageHeight: Int = 640,
    val fps: Int = 0
)

data class HoldAnalysisOutput(
    val state: HoldPoseState,
    val milestoneSecReached: Int? = null,
    val voiceCue: String? = null
)

data class HoldSessionResult(
    val id: String,
    val timestampMs: Long,
    val holdType: HoldType,
    val bestContinuousHoldMs: Long,
    val totalValidHoldMs: Long,
    val totalElapsedSec: Int,
    val formScore: Int,
    val stabilityPercent: Int,
    val avgBodyAngle: Int?,
    val avgElbowAngle: Int?,
    val issueCounts: Map<FormIssue, Int>
)

/**
 * Pure-logic isometric hold analyzer with form-gated timing, 1€ smoothing,
 * 3D world-landmark angle computation, and hardware IMU anti-shake.
 */
class HoldAnalyzer(private var holdType: HoldType) {

    companion object {
        private val MILESTONES_SEC = listOf(10, 20, 30, 45, 60, 90, 120)
        private const val SUSTAINED_ERROR_FRAMES = 4
        private const val MAX_DT_MS = 250L
        private const val SHAKE_LOCKOUT_MS = 850L
    }

    // 1€ adaptive smoothers for both 2D screen and 3D world landmarks
    private val screenSmoother = LandmarkStreamSmoother(33, minCutoff = 1.6f, beta = 12.0f, maxSingleFrameJump = 0.24f)
    private val worldSmoother = LandmarkStreamSmoother(33, minCutoff = 1.2f, beta = 8.0f, maxSingleFrameJump = 0.45f)

    private var smoothedElbow: Float? = null
    private var smoothedBody: Float? = null
    private var lastUseRight = false
    private var lastIsFrontView = false
    private var viewSwitchVotes = 0

    // Timing & form-gated hold counters
    private var lastFrameMs = -1L
    private var wasHoldingValid = false
    private var currentContinuousHoldMs = 0L
    private var bestContinuousHoldMs = 0L
    private var totalValidHoldMs = 0L

    // Stability & quality accumulators
    private var postureFrames = 0
    private var validHoldFrames = 0
    private var validBodyAngleSum = 0.0
    private var validElbowAngleSum = 0.0
    private var validAngleSamples = 0

    // Persistence & debounce trackers
    private var unstableUntilMs = 0L
    private var lowVisFrames = 0
    private var hipSagFrames = 0
    private var hipPikeFrames = 0
    private var armErrorFrames = 0
    private var headDropFrames = 0
    private var invalidBreakFrames = 0

    // Per-bout issue counting so a single sag doesn't spam dozens of issue counts
    private val issueCounts = mutableMapOf<FormIssue, Int>()
    private var inHipSagBout = false
    private var inHipPikeBout = false
    private var inShallowBout = false
    private var inHeadDropBout = false

    // Voice milestones emitted once per session
    private val emittedMilestones = mutableSetOf<Int>()

    @Synchronized
    fun reset(newType: HoldType = holdType) {
        holdType = newType
        screenSmoother.reset()
        worldSmoother.reset()
        smoothedElbow = null
        smoothedBody = null
        lastUseRight = false
        lastIsFrontView = false
        viewSwitchVotes = 0
        lastFrameMs = -1L
        wasHoldingValid = false
        currentContinuousHoldMs = 0L
        bestContinuousHoldMs = 0L
        totalValidHoldMs = 0L
        postureFrames = 0
        validHoldFrames = 0
        validBodyAngleSum = 0.0
        validElbowAngleSum = 0.0
        validAngleSamples = 0
        unstableUntilMs = 0L
        lowVisFrames = 0
        hipSagFrames = 0
        hipPikeFrames = 0
        armErrorFrames = 0
        headDropFrames = 0
        invalidBreakFrames = 0
        issueCounts.clear()
        inHipSagBout = false
        inHipPikeBout = false
        inShallowBout = false
        inHeadDropBout = false
        emittedMilestones.clear()
    }

    @Synchronized
    fun onCameraFlipped() {
        screenSmoother.reset()
        worldSmoother.reset()
        viewSwitchVotes = 0
        wasHoldingValid = false
    }

    @Synchronized
    fun getBestContinuousHoldMs(): Long = bestContinuousHoldMs

    @Synchronized
    fun getTotalValidHoldMs(): Long = totalValidHoldMs

    @Synchronized
    fun getIssueCounts(): Map<FormIssue, Int> = issueCounts.toMap()

    @Synchronized
    fun getStabilityPercent(): Int =
        if (postureFrames == 0) 100 else ((validHoldFrames * 100f) / postureFrames).roundToInt().coerceIn(0, 100)

    @Synchronized
    fun getFormScore(): Int {
        if (postureFrames == 0) return 100
        val stability = getStabilityPercent()
        val issuePenalty = ((issueCounts[FormIssue.HIP_SAG] ?: 0) * 6 +
            (issueCounts[FormIssue.HIP_PIKE] ?: 0) * 6 +
            (issueCounts[FormIssue.SHALLOW_DEPTH] ?: 0) * 4 +
            (issueCounts[FormIssue.HEAD_DROP] ?: 0) * 3).coerceAtMost(40)
        return ((stability * 0.7f) + ((100 - issuePenalty) * 0.3f)).roundToInt().coerceIn(30, 100)
    }

    @Synchronized
    fun buildResult(totalElapsedSec: Int, nowMs: Long = System.currentTimeMillis()): HoldSessionResult {
        val avgBody = if (validAngleSamples > 0) (validBodyAngleSum / validAngleSamples).roundToInt() else null
        val avgElbow = if (validAngleSamples > 0) (validElbowAngleSum / validAngleSamples).roundToInt() else null
        return HoldSessionResult(
            id = "$nowMs",
            timestampMs = nowMs,
            holdType = holdType,
            bestContinuousHoldMs = bestContinuousHoldMs,
            totalValidHoldMs = totalValidHoldMs,
            totalElapsedSec = totalElapsedSec.coerceAtLeast(1),
            formScore = getFormScore(),
            stabilityPercent = getStabilityPercent(),
            avgBodyAngle = avgBody,
            avgElbowAngle = avgElbow,
            issueCounts = issueCounts.toMap()
        )
    }

    @Synchronized
    fun analyze(
        landmarks: List<PosePoint>,
        imageWidth: Int = 480,
        imageHeight: Int = 640,
        isPhoneShaking: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        worldLandmarks: List<PosePoint> = emptyList(),
        fps: Int = 0
    ): HoldAnalysisOutput {
        val imgW = imageWidth.coerceAtLeast(1)
        val imgH = imageHeight.coerceAtLeast(1)

        val dtMs = if (lastFrameMs >= 0L && nowMs > lastFrameMs) {
            (nowMs - lastFrameMs).coerceIn(0L, MAX_DT_MS)
        } else {
            0L
        }
        lastFrameMs = nowMs

        // 1€ smooth BOTH 2D screen landmarks and 3D world landmarks
        val displayLandmarks = screenSmoother.smooth(landmarks, nowMs)
        val smoothWorld = if (worldLandmarks.size >= 33) {
            worldSmoother.smooth(worldLandmarks, nowMs)
        } else {
            emptyList()
        }

        // 1. Hardware IMU anti-shake lockout
        if (isPhoneShaking) {
            unstableUntilMs = nowMs + SHAKE_LOCKOUT_MS
        }

        if (nowMs < unstableUntilMs) {
            wasHoldingValid = false
            return HoldAnalysisOutput(
                state = HoldPoseState(
                    holdType = holdType,
                    isHoldingValid = false,
                    isPostureReady = false,
                    currentContinuousHoldMs = currentContinuousHoldMs,
                    bestContinuousHoldMs = bestContinuousHoldMs,
                    totalValidHoldMs = totalValidHoldMs,
                    elbowAngle = smoothedElbow?.roundToInt(),
                    bodyAngle = smoothedBody?.roundToInt(),
                    formScore = getFormScore(),
                    stabilityPercent = getStabilityPercent(),
                    severity = FormSeverity.WARNING,
                    torsoSeverity = FormSeverity.WARNING,
                    armSeverity = FormSeverity.WARNING,
                    feedbackText = "Telefon hareket ediyor! Sabit bir yere yasla",
                    showIdealPlankLine = false,
                    landmarks = displayLandmarks,
                    activeSideRight = lastUseRight,
                    isFrontView = lastIsFrontView,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    fps = fps
                )
            )
        }

        // 2. Landmark completeness guard
        if (displayLandmarks.size < 29) {
            onNonPostureBreak()
            return HoldAnalysisOutput(
                state = HoldPoseState(
                    holdType = holdType,
                    isHoldingValid = false,
                    isPostureReady = false,
                    currentContinuousHoldMs = currentContinuousHoldMs,
                    bestContinuousHoldMs = bestContinuousHoldMs,
                    totalValidHoldMs = totalValidHoldMs,
                    elbowAngle = smoothedElbow?.roundToInt(),
                    bodyAngle = smoothedBody?.roundToInt(),
                    formScore = getFormScore(),
                    stabilityPercent = getStabilityPercent(),
                    severity = FormSeverity.WARNING,
                    torsoSeverity = FormSeverity.WARNING,
                    armSeverity = FormSeverity.WARNING,
                    feedbackText = "Tüm gövden kadrajda olsun — telefonu yan veya ön açıya sabitle",
                    showIdealPlankLine = false,
                    landmarks = displayLandmarks,
                    activeSideRight = lastUseRight,
                    isFrontView = lastIsFrontView,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    fps = fps
                )
            )
        }

        val leftIdx = listOf(11, 13, 15, 23)
        val rightIdx = listOf(12, 14, 16, 24)
        val leftVis = leftIdx.map { displayLandmarks[it].visibility }.average().toFloat()
        val rightVis = rightIdx.map { displayLandmarks[it].visibility }.average().toFloat()

        // Active side selection with hysteresis
        val useRight = if (lastUseRight) {
            rightVis + 0.08f >= leftVis
        } else {
            rightVis > leftVis + 0.08f
        }
        lastUseRight = useRight

        // Auto-detect Front/Diagonal vs Side view with 5-frame hysteresis
        val lShoulder = displayLandmarks[11]
        val rShoulder = displayLandmarks[12]
        val lElbow = displayLandmarks[13]
        val rElbow = displayLandmarks[14]
        val lWrist = displayLandmarks[15]
        val rWrist = displayLandmarks[16]
        val lHip = displayLandmarks[23]
        val rHip = displayLandmarks[24]

        val bothArmsVisible = lShoulder.visibility > 0.35f && rShoulder.visibility > 0.35f &&
            lElbow.visibility > 0.30f && rElbow.visibility > 0.30f &&
            lWrist.visibility > 0.25f && rWrist.visibility > 0.25f

        val shoulderSpanPx = abs(lShoulder.x - rShoulder.x) * imgW
        val shoulderMidX = (lShoulder.x + rShoulder.x) * 0.5f
        val shoulderMidY = (lShoulder.y + rShoulder.y) * 0.5f
        val hipMidX = (lHip.x + rHip.x) * 0.5f
        val hipMidY = (lHip.y + rHip.y) * 0.5f
        val wristMidY = (lWrist.y + rWrist.y) * 0.5f
        val torsoSpanPx = abs(shoulderMidX - hipMidX) * imgW

        val rawFrontView = bothArmsVisible &&
            shoulderSpanPx > imgW * 0.13f &&
            shoulderSpanPx > torsoSpanPx * 0.85f

        if (rawFrontView != lastIsFrontView) {
            viewSwitchVotes += 1
            if (viewSwitchVotes >= 5) {
                lastIsFrontView = rawFrontView
                viewSwitchVotes = 0
            }
        } else {
            viewSwitchVotes = 0
        }
        val isFrontView = lastIsFrontView

        val chosenIdx = if (useRight) rightIdx else leftIdx
        val avgKeyVis = chosenIdx.map { displayLandmarks[it].visibility }.average().toFloat()
        val minKeyVis = chosenIdx.minOf { displayLandmarks[it].visibility }

        if (!isFrontView && (avgKeyVis < 0.30f || minKeyVis < 0.14f)) {
            lowVisFrames += 1
            if (lowVisFrames >= 5) {
                onNonPostureBreak()
                return HoldAnalysisOutput(
                    state = HoldPoseState(
                        holdType = holdType,
                        isHoldingValid = false,
                        isPostureReady = false,
                        currentContinuousHoldMs = currentContinuousHoldMs,
                        bestContinuousHoldMs = bestContinuousHoldMs,
                        totalValidHoldMs = totalValidHoldMs,
                        elbowAngle = smoothedElbow?.roundToInt(),
                        bodyAngle = smoothedBody?.roundToInt(),
                        formScore = getFormScore(),
                        stabilityPercent = getStabilityPercent(),
                        severity = FormSeverity.WARNING,
                        torsoSeverity = FormSeverity.WARNING,
                        armSeverity = FormSeverity.WARNING,
                        feedbackText = "Tüm vücudun net görünmüyor, kameradan biraz uzaklaş",
                        showIdealPlankLine = false,
                        landmarks = displayLandmarks,
                        activeSideRight = useRight,
                        isFrontView = false,
                        imageWidth = imgW,
                        imageHeight = imgH,
                        fps = fps
                    )
                )
            }
        } else {
            lowVisFrames = 0
        }

        val sIdx = if (useRight) 12 else 11
        val eIdx = if (useRight) 14 else 13
        val wIdx = if (useRight) 16 else 15
        val hIdx = if (useRight) 24 else 23
        val kIdx = if (useRight) 26 else 25
        val aIdx = if (useRight) 28 else 27
        val earIdx = if (useRight) 8 else 7

        val shoulder = displayLandmarks[sIdx]
        val elbow = displayLandmarks[eIdx]
        val wrist = displayLandmarks[wIdx]
        val hip = displayLandmarks[hIdx]
        val ankle = displayLandmarks[aIdx]
        val ear = displayLandmarks[earIdx]

        val useKnee = ankle.visibility < 0.35f
        val lowerIdx = if (useKnee) kIdx else aIdx
        val lower = displayLandmarks[lowerIdx]

        // 3. Joint angles (3D world smoothed preferred, 2D pixel aspect-corrected fallback)
        val hasWorld = smoothWorld.size >= 29
        val leftElbowAng = if (hasWorld) {
            calcAngle3D(smoothWorld[11], smoothWorld[13], smoothWorld[15])
        } else {
            calcAnglePx(lShoulder, lElbow, lWrist, imgW, imgH)
        }
        val rightElbowAng = if (hasWorld) {
            calcAngle3D(smoothWorld[12], smoothWorld[14], smoothWorld[16])
        } else {
            calcAnglePx(rShoulder, rElbow, rWrist, imgW, imgH)
        }

        val rawElbow = if (isFrontView) {
            val lw = (lElbow.visibility + lWrist.visibility).coerceAtLeast(0.1f)
            val rw = (rElbow.visibility + rWrist.visibility).coerceAtLeast(0.1f)
            (leftElbowAng * lw + rightElbowAng * rw) / (lw + rw)
        } else {
            if (useRight) rightElbowAng else leftElbowAng
        }

        val rawBody = if (hasWorld) {
            calcAngle3D(smoothWorld[sIdx], smoothWorld[hIdx], smoothWorld[lowerIdx])
        } else {
            calcAnglePx(shoulder, hip, lower, imgW, imgH)
        }

        val angleAlpha = 0.55f
        val elbowAngle = smoothedElbow?.let { it * (1f - angleAlpha) + rawElbow * angleAlpha } ?: rawElbow
        val bodyAngle = smoothedBody?.let { it * (1f - angleAlpha) + rawBody * angleAlpha } ?: rawBody
        smoothedElbow = elbowAngle
        smoothedBody = bodyAngle

        // 4. Horizontal plank/pushup posture check (rejects standing upright)
        val isPostureReady = if (isFrontView) {
            val torsoVertPx = abs(hipMidY - shoulderMidY) * imgH
            val handsNotAboveHead = (wristMidY - shoulderMidY) > -0.10f
            val notStandingTall = torsoVertPx < shoulderSpanPx * 1.45f ||
                (lHip.visibility < 0.35f && rHip.visibility < 0.35f)
            handsNotAboveHead && notStandingTall
        } else {
            val dxPx = abs(shoulder.x - hip.x) * imgW
            val dyPx = abs(shoulder.y - hip.y) * imgH
            val handsNotAboveHead = (wrist.y - shoulder.y) > -0.09f
            (dxPx > imgW * 0.045f) &&
                (dyPx / (dxPx + 0.001f) < 1.90f) &&
                handsNotAboveHead
        }

        if (!isPostureReady) {
            onNonPostureBreak()
            return HoldAnalysisOutput(
                state = HoldPoseState(
                    holdType = holdType,
                    isHoldingValid = false,
                    isPostureReady = false,
                    currentContinuousHoldMs = currentContinuousHoldMs,
                    bestContinuousHoldMs = bestContinuousHoldMs,
                    totalValidHoldMs = totalValidHoldMs,
                    elbowAngle = elbowAngle.roundToInt(),
                    bodyAngle = bodyAngle.roundToInt(),
                    formScore = getFormScore(),
                    stabilityPercent = getStabilityPercent(),
                    severity = FormSeverity.WARNING,
                    torsoSeverity = FormSeverity.WARNING,
                    armSeverity = FormSeverity.WARNING,
                    feedbackText = "${holdType.shortTitle} pozisyonuna geç — form doğru olunca sayaç başlar",
                    showIdealPlankLine = false,
                    landmarks = displayLandmarks,
                    activeSideRight = useRight,
                    isFrontView = isFrontView,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    fps = fps
                )
            )
        }

        postureFrames += 1
        val activeIssues = mutableListOf<FormIssue>()

        // 5. Body line check (hip sag / hip pike)
        val canCheckBodyLine = !isFrontView || (hasWorld && hip.visibility > 0.60f && lower.visibility > 0.60f)
        val bodyLineOk = !canCheckBodyLine || bodyAngle >= holdType.minBodyAngle

        if (!bodyLineOk) {
            val (isSag, isPike) = classifyHipDeviation(
                hasWorld = hasWorld,
                smoothWorld = smoothWorld,
                sIdx = sIdx,
                hIdx = hIdx,
                lowerIdx = lowerIdx,
                shoulder = shoulder,
                hip = hip,
                lower = lower
            )
            if (isSag) {
                hipSagFrames += 1
                hipPikeFrames = 0
                if (hipSagFrames >= SUSTAINED_ERROR_FRAMES) {
                    activeIssues.add(FormIssue.HIP_SAG)
                }
            } else if (isPike) {
                hipPikeFrames += 1
                hipSagFrames = 0
                if (hipPikeFrames >= SUSTAINED_ERROR_FRAMES) {
                    activeIssues.add(FormIssue.HIP_PIKE)
                }
            } else {
                hipSagFrames += 1
                hipPikeFrames = 0
                if (hipSagFrames >= SUSTAINED_ERROR_FRAMES) {
                    activeIssues.add(FormIssue.HIP_SAG)
                }
            }
        } else {
            hipSagFrames = 0
            hipPikeFrames = 0
            inHipSagBout = false
            inHipPikeBout = false
        }

        // 6. Head drop advisory check (side view only)
        if (!isFrontView && ear.visibility > 0.55f) {
            val torsoLenPx = hypot(
                ((shoulder.x - hip.x) * imgW).toDouble(),
                ((shoulder.y - hip.y) * imgH).toDouble()
            ).toFloat()
            val earDropPx = (ear.y - shoulder.y) * imgH
            if (torsoLenPx > imgW * 0.10f && earDropPx > torsoLenPx * 0.44f) {
                headDropFrames += 1
                if (headDropFrames >= 6) {
                    activeIssues.add(FormIssue.HEAD_DROP)
                }
            } else {
                headDropFrames = 0
                inHeadDropBout = false
            }
        } else {
            headDropFrames = 0
            inHeadDropBout = false
        }

        // 7. Elbow angle check for selected HoldType
        val minElbow = holdType.minElbowAngle
        val maxElbow = holdType.maxElbowAngle
        val elbowOk = (minElbow == null || elbowAngle >= minElbow) &&
            (maxElbow == null || elbowAngle <= maxElbow)

        if (!elbowOk) {
            armErrorFrames += 1
            if (holdType == HoldType.BOTTOM_HOLD && armErrorFrames >= SUSTAINED_ERROR_FRAMES) {
                activeIssues.add(FormIssue.SHALLOW_DEPTH)
            }
        } else {
            armErrorFrames = 0
            inShallowBout = false
        }

        // Record sustained issue counts once per bout
        if (FormIssue.HIP_SAG in activeIssues && !inHipSagBout) {
            inHipSagBout = true
            issueCounts[FormIssue.HIP_SAG] = (issueCounts[FormIssue.HIP_SAG] ?: 0) + 1
        }
        if (FormIssue.HIP_PIKE in activeIssues && !inHipPikeBout) {
            inHipPikeBout = true
            issueCounts[FormIssue.HIP_PIKE] = (issueCounts[FormIssue.HIP_PIKE] ?: 0) + 1
        }
        if (FormIssue.SHALLOW_DEPTH in activeIssues && !inShallowBout) {
            inShallowBout = true
            issueCounts[FormIssue.SHALLOW_DEPTH] = (issueCounts[FormIssue.SHALLOW_DEPTH] ?: 0) + 1
        }
        if (FormIssue.HEAD_DROP in activeIssues && !inHeadDropBout) {
            inHeadDropBout = true
            issueCounts[FormIssue.HEAD_DROP] = (issueCounts[FormIssue.HEAD_DROP] ?: 0) + 1
        }

        // 8. Form-Gated Hold Timer
        val isHoldingValid = bodyLineOk && elbowOk
        var milestoneReached: Int? = null
        var voiceCue: String? = null

        if (isHoldingValid) {
            validHoldFrames += 1
            invalidBreakFrames = 0
            validBodyAngleSum += bodyAngle
            validElbowAngleSum += elbowAngle
            validAngleSamples += 1

            if (wasHoldingValid) {
                currentContinuousHoldMs += dtMs
                totalValidHoldMs += dtMs
                if (currentContinuousHoldMs > bestContinuousHoldMs) {
                    bestContinuousHoldMs = currentContinuousHoldMs
                }
            }
            wasHoldingValid = true

            val currentSec = (currentContinuousHoldMs / 1000L).toInt()
            for (sec in MILESTONES_SEC) {
                if (currentSec >= sec && sec !in emittedMilestones) {
                    emittedMilestones.add(sec)
                    milestoneReached = sec
                    voiceCue = milestoneVoiceCue(sec)
                    break
                }
            }
        } else {
            wasHoldingValid = false
            invalidBreakFrames += 1
            if (hipSagFrames >= SUSTAINED_ERROR_FRAMES ||
                hipPikeFrames >= SUSTAINED_ERROR_FRAMES ||
                armErrorFrames >= SUSTAINED_ERROR_FRAMES ||
                invalidBreakFrames >= SUSTAINED_ERROR_FRAMES
            ) {
                currentContinuousHoldMs = 0L
            }
        }

        // 9. Per-segment severities & live Turkish coaching feedback
        val sustainedHipError = hipSagFrames >= SUSTAINED_ERROR_FRAMES || hipPikeFrames >= SUSTAINED_ERROR_FRAMES
        val torsoSeverity = when {
            sustainedHipError -> FormSeverity.ERROR
            !bodyLineOk || FormIssue.HEAD_DROP in activeIssues -> FormSeverity.WARNING
            else -> FormSeverity.GOOD
        }
        val armSeverity = when {
            !elbowOk && armErrorFrames >= SUSTAINED_ERROR_FRAMES -> FormSeverity.ERROR
            !elbowOk -> FormSeverity.WARNING
            else -> FormSeverity.GOOD
        }

        val (severity, feedback) = when {
            FormIssue.HIP_SAG in activeIssues -> {
                if (voiceCue == null) voiceCue = FormIssue.HIP_SAG.voiceCue
                FormSeverity.ERROR to "Sayaç durdu! ${FormIssue.HIP_SAG.liveCue}"
            }
            FormIssue.HIP_PIKE in activeIssues -> {
                if (voiceCue == null) voiceCue = FormIssue.HIP_PIKE.voiceCue
                FormSeverity.ERROR to "Sayaç durdu! ${FormIssue.HIP_PIKE.liveCue}"
            }
            !elbowOk && holdType == HoldType.HIGH_PLANK -> {
                if (armErrorFrames >= SUSTAINED_ERROR_FRAMES && voiceCue == null) {
                    voiceCue = "Kollarını tam düzleştir"
                }
                val sev = if (armErrorFrames >= SUSTAINED_ERROR_FRAMES) FormSeverity.ERROR else FormSeverity.WARNING
                sev to "Sayaç durdu! Kollarını düz tut (≥ ${holdType.minElbowAngle?.roundToInt() ?: 145}°)"
            }
            !elbowOk && holdType == HoldType.BOTTOM_HOLD -> {
                if (armErrorFrames >= SUSTAINED_ERROR_FRAMES && voiceCue == null) {
                    voiceCue = "Biraz daha aşağı in, dipte sabit tut"
                }
                val sev = if (armErrorFrames >= SUSTAINED_ERROR_FRAMES) FormSeverity.ERROR else FormSeverity.WARNING
                sev to "Sayaç durdu! Göğsünü yere yaklaştır (dirsek ≤ ${holdType.maxElbowAngle?.roundToInt() ?: 115}°)"
            }
            !bodyLineOk -> {
                FormSeverity.WARNING to "Vücut çizgini düzelt — kalçanı ve karnını sık"
            }
            FormIssue.HEAD_DROP in activeIssues -> {
                if (voiceCue == null) voiceCue = FormIssue.HEAD_DROP.voiceCue
                FormSeverity.WARNING to FormIssue.HEAD_DROP.liveCue
            }
            currentContinuousHoldMs >= 30_000L -> {
                FormSeverity.GOOD to "Efsane dayanıklılık! Nefesini kontrol et"
            }
            currentContinuousHoldMs >= 10_000L -> {
                FormSeverity.GOOD to "Süper çizgi! Pozisyonu sabit tut"
            }
            else -> {
                FormSeverity.GOOD to "Harika form! Sayaç aktif olarak işliyor"
            }
        }

        val showIdealPlankLine = !isFrontView && sustainedHipError

        return HoldAnalysisOutput(
            state = HoldPoseState(
                holdType = holdType,
                isHoldingValid = isHoldingValid,
                isPostureReady = true,
                currentContinuousHoldMs = currentContinuousHoldMs,
                bestContinuousHoldMs = bestContinuousHoldMs,
                totalValidHoldMs = totalValidHoldMs,
                elbowAngle = elbowAngle.roundToInt(),
                bodyAngle = bodyAngle.roundToInt(),
                formScore = getFormScore(),
                stabilityPercent = getStabilityPercent(),
                severity = severity,
                torsoSeverity = torsoSeverity,
                armSeverity = armSeverity,
                feedbackText = feedback,
                showIdealPlankLine = showIdealPlankLine,
                landmarks = displayLandmarks,
                activeSideRight = useRight,
                isFrontView = isFrontView,
                imageWidth = imgW,
                imageHeight = imgH,
                fps = fps
            ),
            milestoneSecReached = milestoneReached,
            voiceCue = voiceCue
        )
    }

    private fun onNonPostureBreak() {
        wasHoldingValid = false
        hipSagFrames = 0
        hipPikeFrames = 0
        armErrorFrames = 0
        headDropFrames = 0
        inHipSagBout = false
        inHipPikeBout = false
        inShallowBout = false
        inHeadDropBout = false
        invalidBreakFrames += 1
        if (invalidBreakFrames >= SUSTAINED_ERROR_FRAMES) {
            currentContinuousHoldMs = 0L
        }
    }

    private fun classifyHipDeviation(
        hasWorld: Boolean,
        smoothWorld: List<PosePoint>,
        sIdx: Int,
        hIdx: Int,
        lowerIdx: Int,
        shoulder: PosePoint,
        hip: PosePoint,
        lower: PosePoint
    ): Pair<Boolean, Boolean> {
        return if (hasWorld) {
            val wS = smoothWorld[sIdx]
            val wH = smoothWorld[hIdx]
            val wL = smoothWorld[lowerIdx]
            val expectedY = (wS.y + wL.y) * 0.5f
            val isSag = wH.y > expectedY + 0.025f
            val isPike = wH.y < expectedY - 0.025f
            isSag to isPike
        } else {
            val spanX = lower.x - shoulder.x
            if (abs(spanX) > 0.05f) {
                val ratio = ((hip.x - shoulder.x) / spanX).coerceIn(0f, 1f)
                val expectedY = shoulder.y + ratio * (lower.y - shoulder.y)
                val isSag = hip.y > expectedY + 0.015f
                val isPike = hip.y < expectedY - 0.015f
                isSag to isPike
            } else {
                false to false
            }
        }
    }

    private fun milestoneVoiceCue(sec: Int): String = when (sec) {
        10 -> "10 saniye! Harika gidiyorsun!"
        20 -> "20 saniye! Formunu koru!"
        30 -> "30 saniye! Süper dayanıklılık!"
        45 -> "45 saniye! İnanılmaz gidiyorsun!"
        60 -> "1 dakika! Efsane tutuş!"
        90 -> "90 saniye! Çelik gibi core!"
        120 -> "2 dakika! Şampiyon seviyesi!"
        else -> "$sec saniye! Harika devam!"
    }

    private fun calcAngle3D(a: PosePoint, b: PosePoint, c: PosePoint): Float {
        val bax = (a.x - b.x).toDouble()
        val bay = (a.y - b.y).toDouble()
        val baz = (a.z - b.z).toDouble()
        val bcx = (c.x - b.x).toDouble()
        val bcy = (c.y - b.y).toDouble()
        val bcz = (c.z - b.z).toDouble()

        val dot = bax * bcx + bay * bcy + baz * bcz
        val magBA = sqrt(bax * bax + bay * bay + baz * baz)
        val magBC = sqrt(bcx * bcx + bcy * bcy + bcz * bcz)
        if (magBA < 1e-6 || magBC < 1e-6) return 180f

        val cosTheta = (dot / (magBA * magBC)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cosTheta)).toFloat()
    }

    private fun calcAnglePx(a: PosePoint, b: PosePoint, c: PosePoint, imgW: Int, imgH: Int): Float {
        val ax = (a.x * imgW).toDouble()
        val ay = (a.y * imgH).toDouble()
        val bx = (b.x * imgW).toDouble()
        val by = (b.y * imgH).toDouble()
        val cx = (c.x * imgW).toDouble()
        val cy = (c.y * imgH).toDouble()

        val rad = atan2(cy - by, cx - bx) - atan2(ay - by, ax - bx)
        var deg = abs(Math.toDegrees(rad)).toFloat()
        if (deg > 180f) deg = 360f - deg
        return deg
    }
}
