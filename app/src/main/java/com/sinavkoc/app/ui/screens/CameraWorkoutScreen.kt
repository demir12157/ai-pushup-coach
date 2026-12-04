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
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.ui.draw.scale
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.sinavkoc.app.audio.VoiceCoach
import com.sinavkoc.app.model.*
import com.sinavkoc.app.pose.PoseLandmarkerHelper
import com.sinavkoc.app.pose.PushupAnalyzer
import com.sinavkoc.app.ui.theme.*
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*

private val LEFT_ARM_EDGES = listOf(11 to 13, 13 to 15)
private val RIGHT_ARM_EDGES = listOf(12 to 14, 14 to 16)
private val LEFT_TORSO_EDGES = listOf(7 to 11, 11 to 23, 23 to 25, 25 to 27)
private val RIGHT_TORSO_EDGES = listOf(8 to 12, 12 to 24, 24 to 26, 26 to 28)
private val BRIDGE_EDGES = listOf(11 to 12, 23 to 24)

@Composable
fun CameraWorkoutScreen(
    variation: PushupVariation,
    targetReps: Int?,
    voiceEnabled: Boolean,
    showSkeleton: Boolean,
    voiceCoach: VoiceCoach,
    onToggleVoice: () -> Unit,
    onToggleSkeleton: () -> Unit,
    onFinish: (WorkoutSession?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var isFrontCamera by remember { mutableStateOf(true) }
    var liveState by remember { mutableStateOf(LivePoseState()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var elapsedSec by remember { mutableIntStateOf(0) }
    var repPulse by remember { mutableStateOf(false) }

    val repScale by animateFloatAsState(
        targetValue = if (repPulse) 1.25f else 1f,
        animationSpec = tween(durationMillis = 170),
        label = "repScale"
    )

    LaunchedEffect(liveState.reps) {
        if (liveState.reps > 0) {
            repPulse = true
            delay(190)
            repPulse = false
        }
    }

    val analyzer = remember(variation.id) { PushupAnalyzer(variation) }
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val isPhoneShakingRef = remember { AtomicBoolean(false) }

    // Pre-allocated native Paints (zero allocation inside Canvas draw loop!)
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
    val dashedEffect = remember { PathEffect.dashPathEffect(floatArrayOf(18f, 12f), 0f) }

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

    LaunchedEffect(Unit) {
        voiceCoach.speak(
            "${variation.name} başladı. Telefonu önüne veya yanına sabitleyip pozisyon al.",
            priority = true
        )
        while (true) {
            delay(1000)
            elapsedSec += 1
        }
    }

    val landmarkerHelper = remember(variation.id) {
        PoseLandmarkerHelper(
            context = context,
            onResult = { points, worldPoints, imgW, imgH, fps ->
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
                    liveState = out.state
                    if (out.repCompleted != null) {
                        voiceCoach.announceRep(
                            out.state.reps,
                            targetReps,
                            out.repCompleted.issues.isEmpty()
                        )
                    } else if (out.voiceCue != null) {
                        voiceCoach.speak(out.voiceCue)
                    }
                }
            },
            onError = { msg ->
                mainHandler.post { errorMsg = msg }
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            voiceCoach.stop()
            landmarkerHelper.close()
            cameraExecutor.shutdown()
        }
    }

    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    // Bind Preview & ImageAnalysis with IDENTICAL 4:3 AspectRatioStrategy -> Sub-pixel FOV parity!
    LaunchedEffect(isFrontCamera) {
        analyzer.onCameraFlipped()
        errorMsg = null
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val cameraProvider = providerFuture.get()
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
                            landmarkerHelper.detectLiveStream(imageProxy, isFrontCamera)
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

    val formColor = when (liveState.severity) {
        FormSeverity.GOOD -> Emerald
        FormSeverity.WARNING -> Amber
        FormSeverity.ERROR -> CoralRed
    }
    val torsoColor = when {
        !liveState.isPostureReady -> Amber
        liveState.torsoSeverity == FormSeverity.ERROR -> CoralRed
        liveState.torsoSeverity == FormSeverity.WARNING -> Amber
        else -> Emerald
    }
    val armColor = when {
        !liveState.isPostureReady -> Amber
        liveState.armSeverity == FormSeverity.WARNING -> Amber
        liveState.phase == "DOWN" -> Sky
        else -> Emerald
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // Real Hardware Camera Preview
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize()
        )

        // Sub-pixel FILL_CENTER Pro Skeleton Overlay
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

                // Draw dashed ideal plank guide line when hips sag or pike in side view!
                if (liveState.showIdealPlankLine) {
                    val sIdx = if (liveState.activeSideRight) 12 else 11
                    val kIdx = if (liveState.activeSideRight) 26 else 25
                    val aIdx = if (liveState.activeSideRight) 28 else 27
                    val lowerIdx = if (variation.thresholds.useKneeLine || lms[aIdx].visibility < 0.35f) kIdx else aIdx
                    if (lms[sIdx].visibility >= 0.35f && lms[lowerIdx].visibility >= 0.35f) {
                        drawLine(
                            color = Emerald.copy(alpha = 0.85f),
                            start = mapPoint(lms[sIdx]),
                            end = mapPoint(lms[lowerIdx]),
                            strokeWidth = 6f,
                            cap = StrokeCap.Round,
                            pathEffect = dashedEffect
                        )
                    }
                }

                if (liveState.isFrontView) {
                    // Front/Diagonal View: draw BOTH arms & shoulders brightly!
                    for ((a, b) in BRIDGE_EDGES) drawBone(a, b, torsoColor, primary = true)
                    for ((a, b) in LEFT_TORSO_EDGES + RIGHT_TORSO_EDGES) drawBone(a, b, torsoColor, primary = false)
                    for ((a, b) in LEFT_ARM_EDGES + RIGHT_ARM_EDGES) drawBone(a, b, armColor, primary = true)
                } else {
                    // Side Profile View: highlight active side torso & arm independently
                    val backArm = if (liveState.activeSideRight) LEFT_ARM_EDGES else RIGHT_ARM_EDGES
                    val backTorso = if (liveState.activeSideRight) LEFT_TORSO_EDGES else RIGHT_TORSO_EDGES
                    val activeArm = if (liveState.activeSideRight) RIGHT_ARM_EDGES else LEFT_ARM_EDGES
                    val activeTorso = if (liveState.activeSideRight) RIGHT_TORSO_EDGES else LEFT_TORSO_EDGES

                    for ((a, b) in backArm + backTorso + BRIDGE_EDGES) drawBone(a, b, torsoColor, primary = false)
                    for ((a, b) in activeTorso) drawBone(a, b, torsoColor, primary = true)
                    for ((a, b) in activeArm) drawBone(a, b, armColor, primary = true)
                }

                // Draw curved elbow flexion arc at active elbow(s)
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

                // Subtle head ring around nose
                val nose = lms[0]
                if (nose.visibility >= 0.45f) {
                    val headCenter = mapPoint(nose)
                    drawCircle(
                        color = torsoColor.copy(alpha = 0.55f),
                        radius = 28f,
                        center = headCenter,
                        style = Stroke(width = 4f)
                    )
                }

                // Joint nodes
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

                // Crisp live angle pills next to real joints
                fun drawJointLabel(idx: Int, text: String, borderColor: Color) {
                    val p = lms[idx]
                    if (p.visibility < 0.35f) return
                    val pos = mapPoint(p)
                    val tw = badgeTextPaint.measureText(text)
                    val left = (pos.x + 20f).coerceIn(12f, size.width - tw - 44f)
                    val top = (pos.y - 42f).coerceIn(120f, size.height - 270f)
                    val rect = android.graphics.RectF(left, top, left + tw + 26f, top + 44f)
                    badgeStrokePaint.color = borderColor.toArgb()
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.drawRoundRect(rect, 13f, 13f, badgeBgPaint)
                        canvas.nativeCanvas.drawRoundRect(rect, 13f, 13f, badgeStrokePaint)
                        canvas.nativeCanvas.drawText(text, left + 13f, top + 31f, badgeTextPaint)
                    }
                }

                if (liveState.isFrontView) {
                    liveState.leftElbowAngle?.let { drawJointLabel(13, "Sol ${it}°", armColor) }
                    liveState.rightElbowAngle?.let { drawJointLabel(14, "Sağ ${it}°", armColor) }
                } else {
                    val elbowIdx = if (liveState.activeSideRight) 14 else 13
                    val hipIdx = if (liveState.activeSideRight) 24 else 23
                    liveState.elbowAngle?.let { drawJointLabel(elbowIdx, "Dirsek ${it}°", armColor) }
                    liveState.bodyAngle?.let { drawJointLabel(hipIdx, "Bel ${it}°", torsoColor) }
                }
            }
        }

        // Top Bar HUD
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.82f), Color.Transparent))
                )
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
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
                    Text(variation.name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    val mins = elapsedSec / 60
                    val secs = elapsedSec % 60
                    val fpsSuffix = if (liveState.fps > 0) "  •  ${liveState.fps} FPS" else ""
                    Text(
                        text = "%02d:%02d  •  Form %%%d%s".format(mins, secs, liveState.currentScore, fpsSuffix),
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

        // Right-side Depth Gauge + Angle Readout + Mode/Phase Pills
        Column(
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 6.dp, vertical = 3.dp)
            ) {
                Text(
                    if (liveState.isFrontView) "ÖN AÇI" else "YAN AÇI",
                    color = Sky,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            val phaseLabel = when (liveState.phase) {
                "UP" -> "HAZIR"
                "DOWN" -> "DİPTE"
                else -> "BEKLİYOR"
            }
            val phaseBg = when (liveState.phase) {
                "UP" -> Emerald.copy(alpha = 0.28f)
                "DOWN" -> Sky.copy(alpha = 0.35f)
                else -> Amber.copy(alpha = 0.28f)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(phaseBg)
                    .padding(horizontal = 6.dp, vertical = 3.dp)
            ) {
                Text(phaseLabel, color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
            }
            Text("DERİNLİK", color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
            Box(
                modifier = Modifier
                    .width(12.dp)
                    .height(140.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.BottomCenter
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight((liveState.depthPercent / 100f).coerceIn(0f, 1f))
                        .clip(RoundedCornerShape(6.dp))
                        .background(Brush.verticalGradient(listOf(Sky, Emerald)))
                )
            }
            Text(
                text = liveState.elbowAngle?.let { "${it}°" } ?: "--",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            if (!liveState.isFrontView) {
                liveState.bodyAngle?.let { body ->
                    Text(
                        text = "Bel ${body}°",
                        color = if (body < variation.thresholds.minBodyAngle) CoralRed else Emerald,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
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

        // Bottom HUD: Feedback Banner + Target Bar + Counter + Finish
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.90f)))
                )
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(formColor.copy(alpha = 0.22f))
                    .border(1.dp, formColor.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    if (liveState.severity == FormSeverity.GOOD) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = formColor,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = liveState.feedbackText,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            if (targetReps != null && targetReps > 0) {
                val pct = (liveState.reps.toFloat() / targetReps).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color.White.copy(alpha = 0.15f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(pct)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(Emerald)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${liveState.reps}",
                        color = if (repPulse) Emerald else Color.White,
                        fontSize = 58.sp,
                        fontWeight = FontWeight.Black,
                        lineHeight = 58.sp,
                        modifier = Modifier.scale(repScale)
                    )
                    Column(modifier = Modifier.padding(bottom = 8.dp)) {
                        Text(
                            text = if (targetReps != null) "/ $targetReps HEDEF" else "TEKRAR",
                            color = TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        val kcal = ((liveState.reps * variation.caloriesPerRep) * 10f).roundToInt() / 10f
                        Text("$kcal kcal", color = Emerald, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Button(
                    onClick = {
                        val reps = analyzer.getReps()
                        if (reps == 0) {
                            onFinish(null)
                        } else {
                            val session = WorkoutSession(
                                id = "${System.currentTimeMillis()}",
                                timestampMs = System.currentTimeMillis(),
                                variationId = variation.id,
                                reps = reps,
                                targetReps = targetReps,
                                durationSec = elapsedSec.coerceAtLeast(1),
                                avgFormScore = analyzer.getAverageScore(),
                                calories = ((reps * variation.caloriesPerRep) * 10f).roundToInt() / 10f,
                                issueCounts = analyzer.getIssueCounts()
                            )
                            onFinish(session)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark),
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 14.dp)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Bitir & Kaydet", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                }
            }
        }
    }
}
