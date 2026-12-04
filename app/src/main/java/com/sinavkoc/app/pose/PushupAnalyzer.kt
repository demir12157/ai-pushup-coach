package com.sinavkoc.app.pose

import com.sinavkoc.app.model.*
import kotlin.math.*

data class AnalysisOutput(
    val state: LivePoseState,
    val repCompleted: RepRecord? = null,
    val voiceCue: String? = null
)

class PushupAnalyzer(private var variation: PushupVariation) {
    private var phase = "IDLE"
    private var reps = 0
    private val repRecords = mutableListOf<RepRecord>()
    private val issueCounts = mutableMapOf<FormIssue, Int>()

    // 1€ (One-Euro) adaptive smoothers for BOTH 2D screen landmarks and 3D world landmarks
    private val screenSmoother = LandmarkStreamSmoother(33, minCutoff = 1.6f, beta = 12.0f, maxSingleFrameJump = 0.24f)
    private val worldSmoother = LandmarkStreamSmoother(33, minCutoff = 1.2f, beta = 8.0f, maxSingleFrameJump = 0.45f)

    private var smoothedElbow: Float? = null
    private var smoothedBody: Float? = null
    private var lastUseRight = false
    private var lastIsFrontView = false
    private var viewSwitchVotes = 0

    // Dynamic top-position auto-calibration
    private var baselineArmDrop = 0f
    private var baselineTopElbow = 160f

    // Stability & persistence trackers
    private var unstableUntilMs = 0L
    private var downHoldFrames = 0
    private var upHoldFrames = 0
    private var idleResetFrames = 0
    private var lowVisFrames = 0
    private var headDropFrames = 0
    private var hipSagFrames = 0
    private var hipPikeFrames = 0

    // Per-rep trackers
    private var repStartMs = 0L
    private var repMinElbow = 180f
    private var repMaxDepth = 0f
    private var topShoulderY = 0f
    private var maxShoulderY = 0f
    private val repIssues = mutableSetOf<FormIssue>()
    private var repBrokenFormFrames = 0
    private var attemptedDescent = false
    private var lastShallowAlertMs = 0L
    private var shallowHighlightUntilMs = 0L
    private var rejectedUntilMs = 0L
    private var rejectedFeedback = ""

    @Synchronized
    fun reset(newVariation: PushupVariation = variation) {
        variation = newVariation
        phase = "IDLE"
        reps = 0
        repRecords.clear()
        issueCounts.clear()
        screenSmoother.reset()
        worldSmoother.reset()
        smoothedElbow = null
        smoothedBody = null
        lastUseRight = false
        lastIsFrontView = false
        viewSwitchVotes = 0
        baselineArmDrop = 0f
        baselineTopElbow = variation.thresholds.upAngle.coerceAtLeast(155f)
        unstableUntilMs = 0L
        downHoldFrames = 0
        upHoldFrames = 0
        idleResetFrames = 0
        lowVisFrames = 0
        headDropFrames = 0
        hipSagFrames = 0
        hipPikeFrames = 0
        repStartMs = 0L
        repMinElbow = 180f
        repMaxDepth = 0f
        topShoulderY = 0f
        maxShoulderY = 0f
        repIssues.clear()
        repBrokenFormFrames = 0
        attemptedDescent = false
        lastShallowAlertMs = 0L
        shallowHighlightUntilMs = 0L
        rejectedUntilMs = 0L
        rejectedFeedback = ""
    }

    @Synchronized
    fun onCameraFlipped() {
        screenSmoother.reset()
        worldSmoother.reset()
        downHoldFrames = 0
        upHoldFrames = 0
        viewSwitchVotes = 0
    }

    @Synchronized
    fun getReps(): Int = reps

    @Synchronized
    fun getIssueCounts(): Map<FormIssue, Int> = issueCounts.toMap()

    @Synchronized
    fun getAverageScore(): Int =
        if (repRecords.isEmpty()) 100 else (repRecords.sumOf { it.score } / repRecords.size)

    @Synchronized
    fun analyze(
        landmarks: List<PosePoint>,
        imageWidth: Int = 480,
        imageHeight: Int = 640,
        isPhoneShaking: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        worldLandmarks: List<PosePoint> = emptyList(),
        fps: Int = 0
    ): AnalysisOutput {
        val imgW = imageWidth.coerceAtLeast(1)
        val imgH = imageHeight.coerceAtLeast(1)

        // 1€ smooth BOTH 2D screen landmarks and 3D world landmarks
        val displayLandmarks = screenSmoother.smooth(landmarks, nowMs)
        val smoothWorld = if (worldLandmarks.size >= 33) {
            worldSmoother.smooth(worldLandmarks, nowMs)
        } else {
            emptyList()
        }

        // 1. Hardware IMU shake detection
        if (isPhoneShaking) {
            unstableUntilMs = nowMs + 850L
            downHoldFrames = 0
            upHoldFrames = 0
        }

        if (nowMs < unstableUntilMs) {
            return AnalysisOutput(
                LivePoseState(
                    phase = phase,
                    reps = reps,
                    elbowAngle = smoothedElbow?.roundToInt(),
                    bodyAngle = smoothedBody?.roundToInt(),
                    depthPercent = 0f,
                    severity = FormSeverity.WARNING,
                    torsoSeverity = FormSeverity.WARNING,
                    armSeverity = FormSeverity.WARNING,
                    feedbackText = "Telefon hareket ediyor! Sabit bir yere yasla",
                    currentScore = getAverageScore(),
                    landmarks = displayLandmarks,
                    activeSideRight = lastUseRight,
                    isFrontView = lastIsFrontView,
                    isPostureReady = false,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    fps = fps
                )
            )
        }

        if (displayLandmarks.size < 29) {
            downHoldFrames = 0
            upHoldFrames = 0
            return AnalysisOutput(
                LivePoseState(
                    phase = phase,
                    reps = reps,
                    elbowAngle = smoothedElbow?.roundToInt(),
                    bodyAngle = smoothedBody?.roundToInt(),
                    depthPercent = 0f,
                    severity = FormSeverity.WARNING,
                    torsoSeverity = FormSeverity.WARNING,
                    armSeverity = FormSeverity.WARNING,
                    feedbackText = "Kameraya önüne veya yanına geç — tüm gövden kadrajda olsun",
                    currentScore = getAverageScore(),
                    landmarks = displayLandmarks,
                    activeSideRight = lastUseRight,
                    isFrontView = lastIsFrontView,
                    isPostureReady = false,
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

        // Side selection with hysteresis
        val useRight = if (lastUseRight) {
            rightVis + 0.08f >= leftVis
        } else {
            rightVis > leftVis + 0.08f
        }
        lastUseRight = useRight

        // Auto-detect FRONT/DIAGONAL vs SIDE view with hysteresis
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
                downHoldFrames = 0
                upHoldFrames = 0
                return AnalysisOutput(
                    LivePoseState(
                        phase = phase,
                        reps = reps,
                        severity = FormSeverity.WARNING,
                        torsoSeverity = FormSeverity.WARNING,
                        armSeverity = FormSeverity.WARNING,
                        feedbackText = "Tüm vücudun net görünmüyor, kameradan biraz uzaklaş",
                        currentScore = getAverageScore(),
                        landmarks = displayLandmarks,
                        activeSideRight = useRight,
                        isFrontView = false,
                        isPostureReady = false,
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
        val knee = displayLandmarks[kIdx]
        val ankle = displayLandmarks[aIdx]
        val ear = displayLandmarks[earIdx]

        val useKnee = variation.thresholds.useKneeLine || ankle.visibility < 0.35f
        val lowerIdx = if (useKnee) kIdx else aIdx
        val lower = displayLandmarks[lowerIdx]

        // 2. Compute left, right, and active elbow angles (3D world smoothed preferred, 2D pixel fallback)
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
            // Weighted average of both arms by visibility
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

        // Light final angle stabilization (One-Euro already smoothed landmarks cleanly!)
        val angleAlpha = 0.55f
        val elbowAngle = smoothedElbow?.let { it * (1f - angleAlpha) + rawElbow * angleAlpha } ?: rawElbow
        val bodyAngle = smoothedBody?.let { it * (1f - angleAlpha) + rawBody * angleAlpha } ?: rawBody
        smoothedElbow = elbowAngle
        smoothedBody = bodyAngle

        // 3. Pushup posture verification (supports Front, Diagonal, AND Side profiles)
        val isPushupPosture = if (isFrontView) {
            val torsoVertPx = abs(hipMidY - shoulderMidY) * imgH
            val handsNotAboveHead = (wristMidY - shoulderMidY) > -0.10f
            val notStandingTall = torsoVertPx < shoulderSpanPx * 1.45f ||
                (lHip.visibility < 0.35f && rHip.visibility < 0.35f)
            handsNotAboveHead && notStandingTall
        } else {
            val dxPx = abs(shoulder.x - hip.x) * imgW
            val dyPx = abs(shoulder.y - hip.y) * imgH
            val maxVertRatio = when (variation.id) {
                PushupVariationId.KNEE, PushupVariationId.INCLINE -> 2.6f
                else -> 1.90f
            }
            val handsNotAboveHead = (wrist.y - shoulder.y) > -0.09f
            (dxPx > imgW * 0.045f) &&
                (dyPx / (dxPx + 0.001f) < maxVertRatio) &&
                handsNotAboveHead
        }

        val activeShoulderY = if (isFrontView) shoulderMidY else shoulder.y
        val activeWristY = if (isFrontView) wristMidY else wrist.y
        val currentArmDrop = (activeWristY - activeShoulderY).coerceAtLeast(-0.08f)

        // Scale-invariant arm length in normalized Y-equivalent units
        val armLenNorm = if (isFrontView) {
            val lLen = distNorm(lShoulder, lElbow, imgW, imgH) + distNorm(lElbow, lWrist, imgW, imgH)
            val rLen = distNorm(rShoulder, rElbow, imgW, imgH) + distNorm(rElbow, rWrist, imgW, imgH)
            ((lLen + rLen) * 0.5f).coerceAtLeast(0.08f)
        } else {
            (distNorm(shoulder, elbow, imgW, imgH) + distNorm(elbow, wrist, imgW, imgH)).coerceAtLeast(0.08f)
        }

        if (!isPushupPosture) {
            idleResetFrames += 1
            downHoldFrames = 0
            upHoldFrames = 0
            if (idleResetFrames >= 12) {
                phase = "IDLE"
                attemptedDescent = false
                repMinElbow = 180f
                repMaxDepth = 0f
                repIssues.clear()
                repBrokenFormFrames = 0
            }
            return AnalysisOutput(
                LivePoseState(
                    phase = phase,
                    reps = reps,
                    elbowAngle = elbowAngle.roundToInt(),
                    leftElbowAngle = leftElbowAng.roundToInt(),
                    rightElbowAngle = rightElbowAng.roundToInt(),
                    bodyAngle = bodyAngle.roundToInt(),
                    depthPercent = 0f,
                    severity = FormSeverity.WARNING,
                    torsoSeverity = FormSeverity.WARNING,
                    armSeverity = FormSeverity.WARNING,
                    feedbackText = "Şınav pozisyonuna geç (ön veya yan açıdan çalışır)",
                    currentScore = getAverageScore(),
                    landmarks = displayLandmarks,
                    activeSideRight = useRight,
                    isFrontView = isFrontView,
                    isPostureReady = false,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    fps = fps
                )
            )
        } else {
            idleResetFrames = 0
        }

        val t = variation.thresholds
        val activeIssues = mutableListOf<FormIssue>()

        // 4. Sustained hip sag / hip pike detection
        val canCheckBodyLine = !isFrontView || (hasWorld && hip.visibility > 0.60f && lower.visibility > 0.60f)
        if (canCheckBodyLine && bodyAngle < t.minBodyAngle) {
            val isSag = if (hasWorld) {
                val wS = smoothWorld[sIdx]
                val wH = smoothWorld[hIdx]
                val wL = smoothWorld[lowerIdx]
                val expectedY = (wS.y + wL.y) * 0.5f
                wH.y > expectedY + 0.03f
            } else {
                val spanX = lower.x - shoulder.x
                if (abs(spanX) > 0.05f) {
                    val ratio = ((hip.x - shoulder.x) / spanX).coerceIn(0f, 1f)
                    val expectedY = shoulder.y + ratio * (lower.y - shoulder.y)
                    hip.y > expectedY + 0.02f
                } else false
            }

            val isPike = if (hasWorld) {
                val wS = smoothWorld[sIdx]
                val wH = smoothWorld[hIdx]
                val wL = smoothWorld[lowerIdx]
                val expectedY = (wS.y + wL.y) * 0.5f
                wH.y < expectedY - 0.03f
            } else {
                val spanX = lower.x - shoulder.x
                if (abs(spanX) > 0.05f) {
                    val ratio = ((hip.x - shoulder.x) / spanX).coerceIn(0f, 1f)
                    val expectedY = shoulder.y + ratio * (lower.y - shoulder.y)
                    hip.y < expectedY - 0.02f
                } else false
            }

            if (isSag) {
                hipSagFrames += 1
                hipPikeFrames = 0
                if (hipSagFrames >= 5) activeIssues.add(FormIssue.HIP_SAG)
            } else if (isPike) {
                hipPikeFrames += 1
                hipSagFrames = 0
                if (hipPikeFrames >= 5) activeIssues.add(FormIssue.HIP_PIKE)
            } else {
                hipSagFrames = 0
                hipPikeFrames = 0
            }
        } else {
            hipSagFrames = 0
            hipPikeFrames = 0
        }

        // Head drop (6 consecutive frames, side view only)
        if (!isFrontView && ear.visibility > 0.55f) {
            val torsoLenPx = hypot(((shoulder.x - hip.x) * imgW).toDouble(), ((shoulder.y - hip.y) * imgH).toDouble()).toFloat()
            val earDropPx = (ear.y - shoulder.y) * imgH
            if (torsoLenPx > imgW * 0.10f && earDropPx > torsoLenPx * 0.44f) {
                headDropFrames += 1
                if (headDropFrames >= 6) activeIssues.add(FormIssue.HEAD_DROP)
            } else {
                headDropFrames = 0
            }
        } else {
            headDropFrames = 0
        }

        // 5. Multi-Signal Fused Depth Score (Elbow Flexion + Normalized Vertical Arm Compression)
        val topElbowRef = baselineTopElbow.coerceIn(t.upAngle, 175f)
        val elbowSpan = (topElbowRef - t.downAngle).coerceAtLeast(25f)
        val elbowDepth = ((topElbowRef - elbowAngle) / elbowSpan).coerceIn(0f, 1.25f)

        val verticalDepth = if (baselineArmDrop > 0.045f) {
            ((baselineArmDrop - currentArmDrop) / (baselineArmDrop * 0.52f)).coerceIn(0f, 1.25f)
        } else {
            elbowDepth
        }

        val fusedDepth = if (isFrontView) {
            (0.48f * elbowDepth + 0.52f * verticalDepth).coerceIn(0f, 1.2f)
        } else {
            (0.68f * elbowDepth + 0.32f * verticalDepth).coerceIn(0f, 1.2f)
        }
        val depthPercent = (fusedDepth * 100f).coerceIn(0f, 100f)

        if (phase == "UP" || phase == "DOWN") {
            if (elbowAngle < repMinElbow) repMinElbow = elbowAngle
            if (fusedDepth > repMaxDepth) repMaxDepth = fusedDepth
            if (activeShoulderY > maxShoulderY) maxShoulderY = activeShoulderY
            repIssues.addAll(activeIssues)
            if (FormIssue.HIP_SAG in activeIssues || FormIssue.HIP_PIKE in activeIssues) {
                repBrokenFormFrames += 1
            }
        }

        var completedRep: RepRecord? = null
        var voiceCue: String? = null

        // 6. Schmitt-Trigger Hysteresis State Machine
        when (phase) {
            "IDLE" -> {
                if (elbowAngle >= t.upAngle - 16f) {
                    upHoldFrames += 1
                    if (upHoldFrames >= 3) {
                        phase = "UP"
                        upHoldFrames = 0
                        downHoldFrames = 0
                        repStartMs = nowMs
                        repMinElbow = elbowAngle
                        repMaxDepth = 0f
                        topShoulderY = activeShoulderY
                        maxShoulderY = activeShoulderY
                        baselineArmDrop = currentArmDrop.coerceAtLeast(0.05f)
                        baselineTopElbow = elbowAngle.coerceIn(t.upAngle, 172f)
                        repIssues.clear()
                        repBrokenFormFrames = 0
                    }
                } else {
                    upHoldFrames = 0
                }
            }
            "UP" -> {
                if (elbowAngle >= t.upAngle - 6f && !attemptedDescent) {
                    // Gently auto-calibrate user's natural plank height & lockout angle
                    topShoulderY = topShoulderY * 0.85f + activeShoulderY * 0.15f
                    maxShoulderY = topShoulderY
                    if (currentArmDrop > 0.04f) {
                        baselineArmDrop = baselineArmDrop * 0.85f + currentArmDrop * 0.15f
                    }
                    baselineTopElbow = baselineTopElbow * 0.90f + elbowAngle.coerceIn(t.upAngle, 174f) * 0.10f
                }

                if (fusedDepth >= 0.30f && !attemptedDescent) {
                    attemptedDescent = true
                    repStartMs = nowMs
                }

                // Enter DOWN when fused depth hits >= 72% AND elbow clearly bent (<= 128°)
                val hitBottom = (fusedDepth >= 0.72f && elbowAngle <= 128f) || elbowAngle <= t.downAngle
                if (hitBottom) {
                    downHoldFrames += 1
                    if (downHoldFrames >= 2) {
                        phase = "DOWN"
                        downHoldFrames = 0
                        upHoldFrames = 0
                    }
                } else {
                    downHoldFrames = 0
                    // Shallow half-rep coaching
                    if (attemptedDescent &&
                        repMaxDepth in 0.36f..0.70f &&
                        fusedDepth <= 0.20f &&
                        elbowAngle >= t.upAngle - 6f
                    ) {
                        attemptedDescent = false
                        repMinElbow = 180f
                        repMaxDepth = 0f
                        if (nowMs - lastShallowAlertMs > 3000L) {
                            lastShallowAlertMs = nowMs
                            shallowHighlightUntilMs = nowMs + 1800L
                            issueCounts[FormIssue.SHALLOW_DEPTH] = (issueCounts[FormIssue.SHALLOW_DEPTH] ?: 0) + 1
                            activeIssues.add(FormIssue.SHALLOW_DEPTH)
                            voiceCue = FormIssue.SHALLOW_DEPTH.voiceCue
                        }
                    }
                }
            }
            "DOWN" -> {
                val backAtTop = (fusedDepth <= 0.28f && elbowAngle >= t.upAngle - 6f) || elbowAngle >= t.upAngle
                if (backAtTop) {
                    upHoldFrames += 1
                    if (upHoldFrames >= 2) {
                        val durationMs = if (repStartMs > 0L) nowMs - repStartMs else 1500L
                        val verticalTravel = maxShoulderY - topShoulderY
                        val minTravel = (armLenNorm * 0.10f).coerceIn(0.02f, 0.045f)

                        val formBroken = repBrokenFormFrames >= 6 ||
                            FormIssue.HIP_SAG in activeIssues ||
                            FormIssue.HIP_PIKE in activeIssues

                        if (durationMs >= 450L && verticalTravel >= minTravel) {
                            if (formBroken) {
                                val brokenIssue = when {
                                    FormIssue.HIP_SAG in repIssues -> FormIssue.HIP_SAG
                                    FormIssue.HIP_PIKE in repIssues -> FormIssue.HIP_PIKE
                                    else -> FormIssue.HIP_SAG
                                }
                                issueCounts[brokenIssue] = (issueCounts[brokenIssue] ?: 0) + 1
                                rejectedUntilMs = nowMs + 2200L
                                rejectedFeedback = "Tekrar sayılmadı! ${brokenIssue.liveCue}"
                                voiceCue = "Sayılmadı! ${brokenIssue.voiceCue}"
                            } else {
                                reps += 1
                                if (durationMs < 750L) {
                                    repIssues.add(FormIssue.TOO_FAST)
                                }

                                val issues = repIssues.toList()
                                issues.forEach { issue ->
                                    issueCounts[issue] = (issueCounts[issue] ?: 0) + 1
                                }

                                var score = 100
                                if (FormIssue.HEAD_DROP in repIssues) score -= 10
                                if (FormIssue.TOO_FAST in repIssues) score -= 12
                                score = score.coerceIn(50, 100)

                                completedRep = RepRecord(
                                    repNumber = reps,
                                    minElbowAngle = repMinElbow.roundToInt(),
                                    durationMs = durationMs,
                                    score = score,
                                    issues = issues
                                )
                                repRecords.add(completedRep)
                            }
                        }

                        phase = "UP"
                        upHoldFrames = 0
                        downHoldFrames = 0
                        repStartMs = nowMs
                        repMinElbow = 180f
                        repMaxDepth = 0f
                        topShoulderY = activeShoulderY
                        maxShoulderY = activeShoulderY
                        repIssues.clear()
                        repBrokenFormFrames = 0
                        attemptedDescent = false
                    }
                } else {
                    upHoldFrames = 0
                }
            }
        }

        // Per-segment color severities
        val torsoSeverity = when {
            FormIssue.HIP_SAG in activeIssues || FormIssue.HIP_PIKE in activeIssues || nowMs < rejectedUntilMs -> FormSeverity.ERROR
            FormIssue.HEAD_DROP in activeIssues -> FormSeverity.WARNING
            else -> FormSeverity.GOOD
        }
        val armSeverity = when {
            FormIssue.SHALLOW_DEPTH in activeIssues || nowMs < shallowHighlightUntilMs -> FormSeverity.WARNING
            else -> FormSeverity.GOOD
        }

        val (severity, feedback) = if (nowMs < rejectedUntilMs) {
            FormSeverity.ERROR to rejectedFeedback
        } else if (activeIssues.isNotEmpty()) {
            val primary = activeIssues.first()
            if (voiceCue == null) voiceCue = primary.voiceCue
            val sev = if (primary == FormIssue.HIP_SAG || primary == FormIssue.HIP_PIKE) {
                FormSeverity.ERROR
            } else {
                FormSeverity.WARNING
            }
            sev to primary.liveCue
        } else if (phase == "DOWN") {
            FormSeverity.GOOD to "Süper derinlik! Şimdi güçlü it"
        } else if (phase == "UP" && reps > 0) {
            FormSeverity.GOOD to "Harika form! Tempoyu koru"
        } else {
            FormSeverity.GOOD to "Hazır! Kontrollü şekilde aşağı in"
        }

        return AnalysisOutput(
            state = LivePoseState(
                phase = phase,
                reps = reps,
                elbowAngle = elbowAngle.roundToInt(),
                leftElbowAngle = leftElbowAng.roundToInt(),
                rightElbowAngle = rightElbowAng.roundToInt(),
                bodyAngle = bodyAngle.roundToInt(),
                depthPercent = depthPercent,
                severity = severity,
                torsoSeverity = torsoSeverity,
                armSeverity = armSeverity,
                feedbackText = feedback,
                currentScore = getAverageScore(),
                landmarks = displayLandmarks,
                activeSideRight = useRight,
                isFrontView = isFrontView,
                isPostureReady = true,
                showIdealPlankLine = !isFrontView && torsoSeverity == FormSeverity.ERROR,
                imageWidth = imgW,
                imageHeight = imgH,
                fps = fps
            ),
            repCompleted = completedRep,
            voiceCue = voiceCue
        )
    }

    private fun distNorm(a: PosePoint, b: PosePoint, imgW: Int, imgH: Int): Float {
        val dx = (a.x - b.x) * (imgW.toFloat() / imgH.toFloat())
        val dy = a.y - b.y
        return hypot(dx.toDouble(), dy.toDouble()).toFloat()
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
