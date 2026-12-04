package com.sinavkoc.app.ui.screens

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sinavkoc.app.audio.VoiceCoach
import com.sinavkoc.app.model.FormSeverity
import com.sinavkoc.app.model.PosePoint
import com.sinavkoc.app.pose.HoldAnalyzer
import com.sinavkoc.app.pose.HoldPoseState
import com.sinavkoc.app.pose.HoldSessionResult
import com.sinavkoc.app.pose.HoldType
import com.sinavkoc.app.pose.PoseLandmarkerHelper
import com.sinavkoc.app.ui.theme.*
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

private val HOLD_LEFT_ARM_EDGES = listOf(11 to 13, 13 to 15)
private val HOLD_RIGHT_ARM_EDGES = listOf(12 to 14, 14 to 16)
private val HOLD_LEFT_TORSO_EDGES = listOf(7 to 11, 11 to 23, 23 to 25, 25 to 27)
private val HOLD_RIGHT_TORSO_EDGES = listOf(8 to 12, 12 to 24, 24 to 26, 26 to 28)
private val HOLD_BRIDGE_EDGES = listOf(11 to 12, 23 to 24)

@Composable
fun HoldWorkoutScreen(
    holdType: HoldType,
    targetHoldSec: Int? = 30,
    voiceEnabled: Boolean,
    showSkeleton: Boolean,
    voiceCoach: VoiceCoach,
    onToggleVoice: () -> Unit,
    onToggleSkeleton: () -> Unit,
    onFinish: (HoldSessionResult?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var isFrontCamera by remember { mutableStateOf(true) }
    var liveState by remember(holdType) { mutableStateOf(HoldPoseState(holdType = holdType)) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var elapsedSec by remember(holdType) { mutableIntStateOf(0) }
    var targetAnnounced by remember(holdType) { mutableStateOf(false) }

    LaunchedEffect(targetHoldSec) {
        targetAnnounced = false
    }

    val analyzer = remember(holdType) { HoldAnalyzer(holdType) }
    val latestTargetHoldSec by rememberUpdatedState(targetHoldSec)
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val isPhoneShakingRef = remember { AtomicBoolean(false) }
    val isDisposedRef = remember(holdType) { AtomicBoolean(false) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    // Pre-allocated native Paints (zero allocation inside Canvas draw loop)
    val badgeBgPaint = remember {
        android.graphics.Paint().apply {
            color = android.graphics.Color.argb(200, 9, 13, 22)
            isAntiAlias = true
        }
    }
    val badgeStrokePaint = remember {
        android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 3f
            isAntiAlias = true
        }
    }
    val badgeTextPaint = remember {
        android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = 30f
            isFakeBoldText = true
            isAntiAlias = true
        }
    }
    val badgeRect = remember { android.graphics.RectF() }
    val dashedEffect = remember { PathEffect.dashPathEffect(floatArrayOf(18f, 12f), 0f) }

    // Subtle pulse for active form-lock ring & dot
    val pulseTransition = rememberInfiniteTransition(label = "holdPulse")
    val activePulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850),
            repeatMode = RepeatMode.Reverse
        ),
        label = "activePulseAlpha"
    )

    // Hardware IMU listener (gyroscope + accelerometer)
    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                when (event.sensor.type) {
                    Sensor.TYPE_GYROSCOPE -> {
                        val mag = sqrt(
                            event.values[0] * event.values[0] +
                                event.values[1] * event.values[1] +
                                event.values[2] * event.values[2]
                        )
                        if (mag > 1.35f) {
                            isPhoneShakingRef.set(true)
                        }
                    }
                    Sensor.TYPE_ACCELEROMETER -> {
                        val mag = sqrt(
                            event.values[0] * event.values[0] +
                                event.values[1] * event.values[1] +
                                event.values[2] * event.values[2]
                        )
                        if (abs(mag - 9.81f) > 2.8f) {
                            isPhoneShakingRef.set(true)
                        }
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        gyro?.let { sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        accel?.let { sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }

        onDispose {
            sensorManager?.unregisterListener(listener)
        }
    }

    LaunchedEffect(holdType) {
        voiceCoach.speak(
            "${holdType.title} başladı. ${holdType.targetCue}.",
            priority = true
        )
        while (true) {
            delay(1000)
            elapsedSec += 1
        }
    }

    val landmarkerHelper = remember(holdType) {
        PoseLandmarkerHelper(
            context = context,
            onResult = { points, worldPoints, imgW, imgH, fps ->
                if (isDisposedRef.get()) return@PoseLandmarkerHelper
                val shaking = isPhoneShakingRef.getAndSet(false)
                val out = analyzer.analyze(
                    landmarks = points,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    isPhoneShaking = shaking,
                    worldLandmarks = worldPoints,
                    fps = fps
                )
                mainHandler.post {
                    if (isDisposedRef.get()) return@post
                    liveState = out.state

                    val activeTargetSec = latestTargetHoldSec
                    val targetMs = activeTargetSec?.takeIf { it > 0 }?.times(1000L)
                    val justReachedTarget = targetMs != null &&
                        !targetAnnounced &&
                        out.state.currentContinuousHoldMs >= targetMs

                    if (justReachedTarget) {
                        targetAnnounced = true
                        voiceCoach.playRepBeep(true)
                        voiceCoach.speak(
                            "Hedefine ulaştın! $activeTargetSec saniye tamamlandı, devam edebilirsin!",
                            priority = true
                        )
                    } else if (out.milestoneSecReached != null) {
                        voiceCoach.playRepBeep(true)
                        voiceCoach.speak(
                            out.voiceCue ?: "${out.milestoneSecReached} saniye! Harika!",
                            priority = true
                        )
                    } else if (out.voiceCue != null) {
                        voiceCoach.speak(out.voiceCue)
                    }
                }
            },
            onError = { msg ->
                mainHandler.post {
                    if (!isDisposedRef.get()) errorMsg = msg
                }
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            cameraExecutor.shutdown()
        }
    }

    DisposableEffect(landmarkerHelper) {
        onDispose {
            isDisposedRef.set(true)
            mainHandler.removeCallbacksAndMessages(null)
            voiceCoach.stop()
            runCatching { cameraProviderRef?.unbindAll() }
            runCatching {
                cameraExecutor.execute { landmarkerHelper.close() }
            }.onFailure {
                landmarkerHelper.close()
            }
        }
    }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    // Bind Preview & ImageAnalysis with IDENTICAL 4:3 AspectRatioStrategy -> Sub-pixel FOV parity!
    LaunchedEffect(isFrontCamera, holdType) {
        analyzer.onCameraFlipped()
        errorMsg = null
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (isDisposedRef.get()) return@addListener
            try {
                val cameraProvider = providerFuture.get()
                cameraProviderRef = cameraProvider
                val displayRotation = previewView.display?.rotation ?: Surface.ROTATION_0

                val previewSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()

                val analysisSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(480, 640),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(previewSelector)
                    .setTargetRotation(displayRotation)
                    .build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisSelector)
                    .setTargetRotation(displayRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { imgAnalysis ->
                        imgAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                            if (isDisposedRef.get()) {
                                imageProxy.close()
                            } else {
                                landmarkerHelper.detectLiveStream(imageProxy, isFrontCamera)
                            }
                        }
                    }

                val selector = if (isFrontCamera) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
            } catch (e: Exception) {
                errorMsg = "Kamera başlatılamadı: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(context))
    }

    val formColor = when {
        liveState.isHoldingValid -> Emerald
        liveState.severity == FormSeverity.ERROR -> CoralRed
        else -> Amber
    }
    val torsoColor = when {
        !liveState.isPostureReady -> Amber
        liveState.torsoSeverity == FormSeverity.ERROR -> CoralRed
        liveState.torsoSeverity == FormSeverity.WARNING -> Amber
        else -> Emerald
    }
    val armColor = when {
        !liveState.isPostureReady -> Amber
        liveState.armSeverity == FormSeverity.ERROR -> CoralRed
        liveState.armSeverity == FormSeverity.WARNING -> Amber
        liveState.holdType == HoldType.BOTTOM_HOLD && liveState.isHoldingValid -> Sky
        else -> Emerald
    }

    val targetProgress = if (targetHoldSec != null && targetHoldSec > 0) {
        (liveState.currentContinuousHoldMs.toFloat() / (targetHoldSec * 1000f)).coerceIn(0f, 1f)
    } else {
        if (liveState.isHoldingValid) 1f else 0.15f
    }
    val animatedRingProgress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = tween(durationMillis = 180),
        label = "holdRingProgress"
    )

    val statusLabel = when {
        liveState.isHoldingValid -> "AKTİF TUTUŞ"
        liveState.isPostureReady -> "DURAKLATILDI"
        else -> "POZİSYON BEKLENİYOR"
    }
    val statusColor = when {
        liveState.isHoldingValid -> Emerald
        liveState.isPostureReady -> CoralRed
        else -> Amber
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // Real Hardware Camera Preview
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize()
        )

        // Sub-pixel FILL_CENTER Pro Skeleton Overlay + Dashed Ideal Plank Guide Line
        if (showSkeleton && liveState.landmarks.size >= 29) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val lms = liveState.landmarks
                val imgW = liveState.imageWidth.toFloat().coerceAtLeast(1f)
                val imgH = liveState.imageHeight.toFloat().coerceAtLeast(1f)

                val scale = max(size.width / imgW, size.height / imgH)
                val offsetX = (size.width - imgW * scale) / 2f
                val offsetY = (size.height - imgH * scale) / 2f

                fun mapPoint(p: PosePoint): Offset = Offset(
                    x = p.x * imgW * scale + offsetX,
                    y = p.y * imgH * scale + offsetY
                )

                fun drawBone(aIdx: Int, bIdx: Int, color: Color, primary: Boolean) {
                    val pA = lms[aIdx]
                    val pB = lms[bIdx]
                    if (pA.visibility < 0.30f || pB.visibility < 0.30f) return
                    val start = mapPoint(pA)
                    val end = mapPoint(pB)
                    if (primary) {
                        drawLine(color.copy(alpha = 0.28f), start, end, strokeWidth = 22f, cap = StrokeCap.Round)
                        drawLine(color, start, end, strokeWidth = 10f, cap = StrokeCap.Round)
                    } else {
                        drawLine(color.copy(alpha = 0.32f), start, end, strokeWidth = 6f, cap = StrokeCap.Round)
                    }
                }

                // Dashed ideal plank guide line when hips sag or pike in side view
                if (liveState.showIdealPlankLine) {
                    val sIdx = if (liveState.activeSideRight) 12 else 11
                    val kIdx = if (liveState.activeSideRight) 26 else 25
                    val aIdx = if (liveState.activeSideRight) 28 else 27
                    val lowerIdx = if (lms[aIdx].visibility < 0.35f) kIdx else aIdx
                    if (lms[sIdx].visibility >= 0.35f && lms[lowerIdx].visibility >= 0.35f) {
                        drawLine(
                            color = Emerald.copy(alpha = 0.90f),
                            start = mapPoint(lms[sIdx]),
                            end = mapPoint(lms[lowerIdx]),
                            strokeWidth = 7f,
                            cap = StrokeCap.Round,
                            pathEffect = dashedEffect
                        )
                    }
                }

                if (liveState.isFrontView) {
                    for ((a, b) in HOLD_BRIDGE_EDGES) drawBone(a, b, torsoColor, primary = true)
                    for ((a, b) in HOLD_LEFT_TORSO_EDGES + HOLD_RIGHT_TORSO_EDGES) drawBone(a, b, torsoColor, primary = false)
                    for ((a, b) in HOLD_LEFT_ARM_EDGES + HOLD_RIGHT_ARM_EDGES) drawBone(a, b, armColor, primary = true)
                } else {
                    val backArm = if (liveState.activeSideRight) HOLD_LEFT_ARM_EDGES else HOLD_RIGHT_ARM_EDGES
                    val backTorso = if (liveState.activeSideRight) HOLD_LEFT_TORSO_EDGES else HOLD_RIGHT_TORSO_EDGES
                    val activeArm = if (liveState.activeSideRight) HOLD_RIGHT_ARM_EDGES else HOLD_LEFT_ARM_EDGES
                    val activeTorso = if (liveState.activeSideRight) HOLD_RIGHT_TORSO_EDGES else HOLD_LEFT_TORSO_EDGES

                    for ((a, b) in backArm + backTorso + HOLD_BRIDGE_EDGES) drawBone(a, b, torsoColor, primary = false)
                    for ((a, b) in activeTorso) drawBone(a, b, torsoColor, primary = true)
                    for ((a, b) in activeArm) drawBone(a, b, armColor, primary = true)
                }

                // Curved elbow flexion arc
                fun drawElbowArc(sIdx: Int, eIdx: Int, wIdx: Int) {
                    val pS = lms[sIdx]
                    val pE = lms[eIdx]
                    val pW = lms[wIdx]
                    if (pS.visibility < 0.35f || pE.visibility < 0.35f || pW.visibility < 0.35f) return
                    val oS = mapPoint(pS)
                    val oE = mapPoint(pE)
                    val oW = mapPoint(pW)
                    val a1 = Math.toDegrees(atan2((oS.y - oE.y).toDouble(), (oS.x - oE.x).toDouble())).toFloat()
                    val a2 = Math.toDegrees(atan2((oW.y - oE.y).toDouble(), (oW.x - oE.x).toDouble())).toFloat()
                    var sweep = (a2 - a1) % 360f
                    if (sweep > 180f) sweep -= 360f
                    if (sweep < -180f) sweep += 360f
                    val radius = 44f
                    drawArc(
                        color = armColor.copy(alpha = 0.25f),
                        startAngle = a1,
                        sweepAngle = sweep,
                        useCenter = true,
                        topLeft = Offset(oE.x - radius, oE.y - radius),
                        size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f)
                    )
                    drawArc(
                        color = armColor,
                        startAngle = a1,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = Offset(oE.x - radius, oE.y - radius),
                        size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
                        style = Stroke(width = 4f, cap = StrokeCap.Round)
                    )
                }

                if (liveState.isFrontView) {
                    drawElbowArc(11, 13, 15)
                    drawElbowArc(12, 14, 16)
                } else if (liveState.activeSideRight) {
                    drawElbowArc(12, 14, 16)
                } else {
                    drawElbowArc(11, 13, 15)
                }

                // Subtle head ring
                val nose = lms[0]
                if (nose.visibility >= 0.45f) {
                    drawCircle(
                        color = torsoColor.copy(alpha = 0.55f),
                        radius = 28f,
                        center = mapPoint(nose),
                        style = Stroke(width = 4f)
                    )
                }

                val armJoints = if (liveState.isFrontView) {
                    listOf(11, 13, 15, 12, 14, 16)
                } else if (liveState.activeSideRight) {
                    listOf(12, 14, 16)
                } else {
                    listOf(11, 13, 15)
                }
                val torsoJoints = if (liveState.isFrontView) {
                    listOf(23, 24)
                } else if (liveState.activeSideRight) {
                    listOf(8, 24, 26, 28)
                } else {
                    listOf(7, 23, 25, 27)
                }

                fun drawJointNode(idx: Int, color: Color) {
                    val p = lms[idx]
                    if (p.visibility < 0.32f) return
                    val center = mapPoint(p)
                    drawCircle(color.copy(alpha = 0.35f), radius = 21f, center = center)
                    drawCircle(color, radius = 13f, center = center)
                    drawCircle(Color.White, radius = 7.5f, center = center)
                }

                torsoJoints.forEach { drawJointNode(it, torsoColor) }
                armJoints.forEach { drawJointNode(it, armColor) }

                fun drawJointLabel(idx: Int, text: String, borderColor: Color) {
                    val p = lms[idx]
                    if (p.visibility < 0.35f) return
                    val pos = mapPoint(p)
                    val tw = badgeTextPaint.measureText(text)
                    val maxLeft = (size.width - tw - 44f).coerceAtLeast(12f)
                    val maxTop = (size.height - 300f).coerceAtLeast(140f)
                    val left = (pos.x + 20f).coerceIn(12f, maxLeft)
                    val top = (pos.y - 42f).coerceIn(140f, maxTop)
                    badgeRect.set(left, top, left + tw + 26f, top + 44f)
                    badgeStrokePaint.color = borderColor.toArgb()
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.drawRoundRect(badgeRect, 13f, 13f, badgeBgPaint)
                        canvas.nativeCanvas.drawRoundRect(badgeRect, 13f, 13f, badgeStrokePaint)
                        canvas.nativeCanvas.drawText(text, left + 13f, top + 31f, badgeTextPaint)
                    }
                }

                val elbowIdx = if (liveState.activeSideRight) 14 else 13
                val hipIdx = if (liveState.activeSideRight) 24 else 23
                liveState.elbowAngle?.let { drawJointLabel(elbowIdx, "Dirsek ${it}°", armColor) }
                if (!liveState.isFrontView) {
                    liveState.bodyAngle?.let { drawJointLabel(hipIdx, "Bel ${it}°", torsoColor) }
                }
            }
        }

        // Top Bar HUD + Status Chip
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.86f), Color.Transparent))
                )
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IconButton(
                        onClick = { onFinish(null) },
                        modifier = Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f))
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Kapat", tint = Color.White)
                    }
                    Column {
                        Text(holdType.title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        val mins = elapsedSec / 60
                        val secs = elapsedSec % 60
                        val fpsSuffix = if (liveState.fps > 0) "  •  ${liveState.fps} FPS" else ""
                        Text(
                            text = String.format(
                                Locale.US,
                                "%02d:%02d  •  Form %%%d%s",
                                mins,
                                secs,
                                liveState.formScore,
                                fpsSuffix
                            ),
                            color = Emerald,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(
                        onClick = onToggleVoice,
                        modifier = Modifier.size(40.dp).clip(CircleShape)
                            .background(if (voiceEnabled) Emerald.copy(alpha = 0.25f) else Color.Black.copy(alpha = 0.55f))
                    ) {
                        Icon(
                            if (voiceEnabled) Icons.Default.VolumeUp else Icons.Default.VolumeOff,
                            contentDescription = "Sesli Koç",
                            tint = if (voiceEnabled) Emerald else Color.White
                        )
                    }
                    IconButton(
                        onClick = onToggleSkeleton,
                        modifier = Modifier.size(40.dp).clip(CircleShape)
                            .background(if (showSkeleton) Sky.copy(alpha = 0.25f) else Color.Black.copy(alpha = 0.55f))
                    ) {
                        Icon(
                            if (showSkeleton) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                            contentDescription = "İskelet",
                            tint = if (showSkeleton) Sky else Color.White
                        )
                    }
                    IconButton(
                        onClick = { isFrontCamera = !isFrontCamera },
                        modifier = Modifier.size(40.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f))
                    ) {
                        Icon(Icons.Default.Cameraswitch, contentDescription = "Kamera Çevir", tint = Color.White)
                    }
                }
            }

            // Live Hold Status Chip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(statusColor.copy(alpha = 0.20f))
                        .border(1.dp, statusColor.copy(alpha = 0.70f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(
                                statusColor.copy(
                                    alpha = if (liveState.isHoldingValid) activePulseAlpha else 0.9f
                                )
                            )
                    )
                    Text(
                        text = statusLabel,
                        color = Color.White,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.8.sp
                    )
                }
            }
        }

        // Right-side Live Angle & View Telemetry
        Column(
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 7.dp, vertical = 3.dp)
            ) {
                Text(
                    text = if (liveState.isFrontView) "ÖN AÇI" else "YAN AÇI",
                    color = Sky,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 7.dp, vertical = 4.dp)
            ) {
                val targetAngleLabel = when (holdType) {
                    HoldType.HIGH_PLANK -> "KOL ≥${holdType.minElbowAngle?.toInt() ?: 145}°"
                    HoldType.BOTTOM_HOLD -> "KOL ≤${holdType.maxElbowAngle?.toInt() ?: 115}°"
                }
                Text(
                    text = targetAngleLabel,
                    color = TextSecondary,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .border(1.dp, armColor.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("DİRSEK", color = TextSecondary, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = liveState.elbowAngle?.let { "${it}°" } ?: "--",
                    color = armColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
            if (!liveState.isFrontView) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .border(1.dp, torsoColor.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("BEL", color = TextSecondary, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = liveState.bodyAngle?.let { "${it}°" } ?: "--",
                        color = torsoColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }

        // Error overlay if any
        if (errorMsg != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(16.dp)
            ) {
                Text(errorMsg ?: "", color = CoralRed, fontSize = 14.sp)
            }
        }

        // Bottom HUD: Coaching Banner + Target Progress + Form-Lock Ring + Stopwatch + Micro-Stats + Save
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.92f)))
                )
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Live Turkish coaching banner
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(formColor.copy(alpha = 0.20f))
                    .border(1.dp, formColor.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = when {
                        liveState.isHoldingValid -> Icons.Default.CheckCircle
                        liveState.isPostureReady -> Icons.Default.PauseCircle
                        else -> Icons.Default.Warning
                    },
                    contentDescription = null,
                    tint = formColor,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = liveState.feedbackText,
                    color = Color.White,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            // Target hold progress bar
            if (targetHoldSec != null && targetHoldSec > 0) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Hedef: $targetHoldSec sn kesintisiz",
                            color = TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "%${(targetProgress * 100f).toInt()}",
                            color = if (targetProgress >= 1f) Emerald else TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color.White.copy(alpha = 0.15f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(animatedRingProgress.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (liveState.isHoldingValid) Emerald else formColor)
                        )
                    }
                }
            }

            // Micro-stats strip: Best / Total / Stability
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HoldMicroStatChip(
                    label = "En İyi",
                    value = formatHoldStopwatch(liveState.bestContinuousHoldMs),
                    accent = Emerald,
                    modifier = Modifier.weight(1f)
                )
                HoldMicroStatChip(
                    label = "Toplam",
                    value = formatHoldStopwatch(liveState.totalValidHoldMs),
                    accent = Sky,
                    modifier = Modifier.weight(1f)
                )
                HoldMicroStatChip(
                    label = "Stabilite",
                    value = "%${liveState.stabilityPercent}",
                    accent = if (liveState.stabilityPercent >= 80) Emerald else Amber,
                    modifier = Modifier.weight(1f)
                )
            }

            // Hero Row: Live Form-Lock Ring + Big Digital Stopwatch + Finish Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Animated Form-Lock Ring
                    Box(
                        modifier = Modifier.size(50.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val strokeW = 5.dp.toPx()
                            drawCircle(
                                color = Color.White.copy(alpha = 0.14f),
                                style = Stroke(width = strokeW)
                            )
                            val sweep = if (targetHoldSec != null && targetHoldSec > 0) {
                                360f * animatedRingProgress.coerceIn(0.04f, 1f)
                            } else {
                                if (liveState.isHoldingValid) 360f else 90f
                            }
                            drawArc(
                                color = statusColor.copy(
                                    alpha = if (liveState.isHoldingValid) activePulseAlpha else 0.9f
                                ),
                                startAngle = -90f,
                                sweepAngle = sweep,
                                useCenter = false,
                                style = Stroke(width = strokeW, cap = StrokeCap.Round)
                            )
                        }
                        Icon(
                            imageVector = when {
                                liveState.isHoldingValid -> Icons.Default.Timer
                                liveState.isPostureReady -> Icons.Default.Pause
                                else -> Icons.Default.AccessibilityNew
                            },
                            contentDescription = null,
                            tint = statusColor,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    // Big Digital Hold Stopwatch (00:42.3)
                    Column {
                        Text(
                            text = formatHoldStopwatch(liveState.currentContinuousHoldMs),
                            color = if (liveState.isHoldingValid) Emerald else Color.White,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 34.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = if (liveState.isHoldingValid) "FORM KİLİTLİ" else "FORM BEKLENİYOR",
                            color = statusColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.8.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                val canSave = liveState.totalValidHoldMs >= 1000L
                Button(
                    onClick = {
                        if (analyzer.getTotalValidHoldMs() < 1000L) {
                            onFinish(null)
                        } else {
                            onFinish(analyzer.buildResult(elapsedSec))
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (canSave) Emerald else SurfaceElevated,
                        contentColor = if (canSave) BgDark else TextPrimary
                    ),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "Bitir & Kaydet",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 13.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
private fun HoldMicroStatChip(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceDark.copy(alpha = 0.82f))
            .border(1.dp, BorderSlate, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = value,
            color = accent,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

private fun formatHoldStopwatch(ms: Long): String {
    val safeMs = ms.coerceAtLeast(0L)
    val totalTenths = safeMs / 100L
    val tenths = (totalTenths % 10L).toInt()
    val totalSec = totalTenths / 10L
    val secs = (totalSec % 60L).toInt()
    val mins = (totalSec / 60L).toInt()
    return String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
}
