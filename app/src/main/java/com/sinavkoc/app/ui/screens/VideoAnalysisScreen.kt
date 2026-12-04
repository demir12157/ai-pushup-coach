package com.sinavkoc.app.ui.screens

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sinavkoc.app.model.*
import com.sinavkoc.app.pose.AnalyzedVideoFrame
import com.sinavkoc.app.pose.VideoAnalysisResult
import com.sinavkoc.app.pose.VideoPoseAnalyzer
import com.sinavkoc.app.pose.VideoRepMarker
import com.sinavkoc.app.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.roundToInt

private val VIDEO_LEFT_ARM_EDGES = listOf(11 to 13, 13 to 15)
private val VIDEO_RIGHT_ARM_EDGES = listOf(12 to 14, 14 to 16)
private val VIDEO_LEFT_TORSO_EDGES = listOf(7 to 11, 11 to 23, 23 to 25, 25 to 27)
private val VIDEO_RIGHT_TORSO_EDGES = listOf(8 to 12, 12 to 24, 24 to 26, 26 to 28)
private val VIDEO_BRIDGE_EDGES = listOf(11 to 12, 23 to 24)

@Composable
fun VideoAnalysisScreen(
    initialVariationId: PushupVariationId = PushupVariationId.STANDARD,
    onSaveSession: (WorkoutSession) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val videoAnalyzer = remember(context) { VideoPoseAnalyzer(context.applicationContext) }

    var selectedVariationId by remember(initialVariationId) { mutableStateOf(initialVariationId) }
    val selectedVariation = remember(selectedVariationId) { PushupCatalog.get(selectedVariationId) }

    var isAnalyzing by remember { mutableStateOf(false) }
    var progressPercent by remember { mutableIntStateOf(0) }
    var progressFrame by remember { mutableIntStateOf(0) }
    var progressTotal by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var analysisResult by remember { mutableStateOf<VideoAnalysisResult?>(null) }
    var currentFrameIndex by remember { mutableIntStateOf(0) }
    var isPlaying by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var showSkeleton by remember { mutableStateOf(true) }

    var analysisJob by remember { mutableStateOf<Job?>(null) }

    // Cancel any running analysis job when leaving the screen
    DisposableEffect(Unit) {
        onDispose {
            analysisJob?.cancel()
            mainHandler.removeCallbacksAndMessages(null)
        }
    }

    // Recycle thumbnails cleanly whenever analysisResult is replaced or screen is disposed
    DisposableEffect(analysisResult) {
        val current = analysisResult
        onDispose {
            current?.recycleBitmaps()
        }
    }

    fun startAnalysis(uri: Uri) {
        analysisJob?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        isPlaying = false
        currentFrameIndex = 0
        analysisResult = null
        errorMessage = null
        progressPercent = 0
        progressFrame = 0
        progressTotal = 0
        isAnalyzing = true

        val targetVariation = PushupCatalog.get(selectedVariationId)
        var launchedJob: Job? = null
        launchedJob = coroutineScope.launch {
            try {
                val result = videoAnalyzer.analyzeVideo(
                    uri = uri,
                    variation = targetVariation,
                    sampleFps = 10,
                    maxDurationMs = 60_000L,
                    onProgress = { pct, frame, total ->
                        mainHandler.post {
                            if (analysisJob === launchedJob) {
                                progressPercent = pct
                                progressFrame = frame
                                progressTotal = total
                            }
                        }
                    }
                )
                if (analysisJob === launchedJob) {
                    analysisResult = result
                    currentFrameIndex = 0
                    isPlaying = result.frames.size > 1
                } else {
                    result.recycleBitmaps()
                }
            } catch (_: CancellationException) {
                // User cancelled or exited screen cleanly
            } catch (e: Exception) {
                if (analysisJob === launchedJob) {
                    errorMessage = e.message ?: "Video analiz edilirken bir hata oluştu."
                }
            } finally {
                if (analysisJob === launchedJob) {
                    isAnalyzing = false
                }
            }
        }
        analysisJob = launchedJob
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            startAnalysis(uri)
        }
    }

    fun launchVideoPicker() {
        videoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
        )
    }

    // Smooth replay loop
    LaunchedEffect(isPlaying, playbackSpeed, analysisResult) {
        val res = analysisResult ?: return@LaunchedEffect
        if (!isPlaying || res.frames.size <= 1) return@LaunchedEffect
        val baseFrameDelayMs = (1000L / res.sampledFps.coerceAtLeast(1)).coerceIn(45L, 250L)
        val frameDelayMs = (baseFrameDelayMs / playbackSpeed).roundToInt().toLong().coerceAtLeast(35L)
        while (isPlaying) {
            delay(frameDelayMs)
            currentFrameIndex = if (currentFrameIndex >= res.frames.lastIndex) {
                0
            } else {
                currentFrameIndex + 1
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                IconButton(
                    onClick = {
                        analysisJob?.cancel()
                        isPlaying = false
                        onClose()
                    },
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(SurfaceDark)
                        .border(1.dp, BorderSlate, CircleShape)
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Kapat",
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = "Video Form Analizi",
                        color = TextPrimary,
                        fontWeight = FontWeight.Black,
                        fontSize = 17.sp
                    )
                    Text(
                        text = "%100 Cihaz İçi AI",
                        color = Emerald,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (analysisResult != null) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (showSkeleton) Sky.copy(alpha = 0.18f) else SurfaceDark)
                        .border(
                            1.dp,
                            if (showSkeleton) Sky.copy(alpha = 0.5f) else BorderSlate,
                            RoundedCornerShape(20.dp)
                        )
                        .clickable { showSkeleton = !showSkeleton }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        if (showSkeleton) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                        contentDescription = "İskelet",
                        tint = if (showSkeleton) Sky else TextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "İskelet",
                        color = if (showSkeleton) Sky else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Main Screen Content
        when {
            isAnalyzing -> {
                AnalyzingLoadingContent(
                    variation = selectedVariation,
                    progressPercent = progressPercent,
                    currentFrame = progressFrame,
                    totalFrames = progressTotal,
                    onCancel = {
                        analysisJob?.cancel()
                        mainHandler.removeCallbacksAndMessages(null)
                        isAnalyzing = false
                    }
                )
            }

            analysisResult != null -> {
                val result = analysisResult!!
                val safeIndex = currentFrameIndex.coerceIn(0, result.frames.lastIndex)
                VideoResultContent(
                    result = result,
                    currentFrameIndex = safeIndex,
                    isPlaying = isPlaying,
                    playbackSpeed = playbackSpeed,
                    showSkeleton = showSkeleton,
                    onSelectFrame = { idx ->
                        isPlaying = false
                        currentFrameIndex = idx.coerceIn(0, result.frames.lastIndex)
                    },
                    onTogglePlay = {
                        if (!isPlaying && safeIndex >= result.frames.lastIndex) {
                            currentFrameIndex = 0
                        }
                        isPlaying = !isPlaying
                    },
                    onStepFrame = { delta ->
                        isPlaying = false
                        currentFrameIndex = (safeIndex + delta).coerceIn(0, result.frames.lastIndex)
                    },
                    onToggleSpeed = {
                        playbackSpeed = if (playbackSpeed >= 1.0f) 0.5f else 1.0f
                    },
                    onPickAnother = { launchVideoPicker() },
                    onSaveSession = {
                        isPlaying = false
                        onSaveSession(result.toWorkoutSession())
                    }
                )
            }

            else -> {
                EmptyPickerContent(
                    selectedVariationId = selectedVariationId,
                    selectedVariation = selectedVariation,
                    errorMessage = errorMessage,
                    onSelectVariation = { selectedVariationId = it },
                    onPickVideo = { launchVideoPicker() }
                )
            }
        }
    }
}

@Composable
private fun EmptyPickerContent(
    selectedVariationId: PushupVariationId,
    selectedVariation: PushupVariation,
    errorMessage: String?,
    onSelectVariation: (PushupVariationId) -> Unit,
    onPickVideo: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Privacy & On-Device Hero Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(SurfaceElevated, EmeraldDark.copy(alpha = 0.32f))
                    )
                )
                .border(1.dp, Emerald.copy(alpha = 0.35f), RoundedCornerShape(22.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Emerald.copy(alpha = 0.16f))
                    .border(1.dp, Emerald.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    Icons.Default.VerifiedUser,
                    contentDescription = null,
                    tint = Emerald,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "%100 Cihaz İçi AI • Videoların cihazından çıkmaz",
                    color = Emerald,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Text(
                text = "Kayıtlı Şınav Videonu Analiz Et",
                color = TextPrimary,
                fontSize = 21.sp,
                fontWeight = FontWeight.Black,
                lineHeight = 26.sp
            )

            Text(
                text = "Galerindeki şınav videonu seç; yapay zeka her kareyi cihazında tarayarak iskelet çizimi, dirsek-bel açıları, tekrar zaman çizelgesi ve form raporu oluştursun.",
                color = TextSecondary,
                fontSize = 13.sp,
                lineHeight = 19.sp
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FeatureMiniPill(Icons.Default.Timer, "Maks. 60 sn", Sky, Modifier.weight(1f))
                FeatureMiniPill(Icons.Default.AutoAwesome, "İskelet Tekrarı", Emerald, Modifier.weight(1f))
                FeatureMiniPill(Icons.Default.Speed, "Tekrar Kartları", Purple, Modifier.weight(1f))
            }
        }

        // Variation Chip Selector
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Şınav Varyasyonu",
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
                Text(
                    text = selectedVariation.difficulty,
                    color = Sky,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(end = 4.dp)
            ) {
                items(PushupCatalog.variations) { variation ->
                    val selected = variation.id == selectedVariationId
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) Emerald else SurfaceDark)
                            .border(
                                1.dp,
                                if (selected) Emerald else BorderSlate,
                                RoundedCornerShape(14.dp)
                            )
                            .clickable { onSelectVariation(variation.id) }
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = variation.shortName,
                            color = if (selected) BgDark else TextPrimary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            // Camera angle tip card
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(SurfaceDark)
                    .border(1.dp, BorderSlate, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    Icons.Default.Videocam,
                    contentDescription = null,
                    tint = Sky,
                    modifier = Modifier.size(18.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = selectedVariation.name,
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        text = selectedVariation.cameraTip,
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        }

        // Error banner if previous attempt failed
        if (errorMessage != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(CoralRed.copy(alpha = 0.14f))
                    .border(1.dp, CoralRed.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = CoralRed,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = errorMessage,
                    color = TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }
        }

        Spacer(Modifier.height(4.dp))

        // Primary Gallery Picker CTA
        Button(
            onClick = onPickVideo,
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
        ) {
            Icon(
                Icons.Default.VideoLibrary,
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = "Galeriden Video Seç",
                fontWeight = FontWeight.ExtraBold,
                fontSize = 16.sp
            )
        }

        Text(
            text = "En iyi sonuç için kameranın sabit durduğu ve tüm gövdenin kadrajda olduğu 5–60 saniyelik videolar seç.",
            color = TextSecondary,
            fontSize = 11.5.sp,
            textAlign = TextAlign.Center,
            lineHeight = 16.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
        )

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun FeatureMiniPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(BgDark.copy(alpha = 0.65f))
            .border(1.dp, BorderSlate, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            color = TextPrimary,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun AnalyzingLoadingContent(
    variation: PushupVariation,
    progressPercent: Int,
    currentFrame: Int,
    totalFrames: Int,
    onCancel: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(SurfaceElevated)
                .border(1.dp, BorderSlate, RoundedCornerShape(24.dp))
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    progress = { (progressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.size(84.dp),
                    color = Emerald,
                    trackColor = BorderSlate,
                    strokeWidth = 6.dp
                )
                Text(
                    text = "%$progressPercent",
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Black
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Videon cihazında analiz ediliyor... %$progressPercent",
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center
                )
                val frameLabel = if (totalFrames > 0) {
                    "Kare $currentFrame / $totalFrames • ${variation.shortName}"
                } else {
                    "Video hazırlanıyor • ${variation.shortName}"
                }
                Text(
                    text = frameLabel,
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }

            LinearProgressIndicator(
                progress = { (progressPercent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = Emerald,
                trackColor = BorderSlate
            )

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Emerald.copy(alpha = 0.12f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    Icons.Default.VerifiedUser,
                    contentDescription = null,
                    tint = Emerald,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "İnternet kullanılmaz • Sadece cihazında işlenir",
                    color = Emerald,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, CoralRed.copy(alpha = 0.45f))
            ) {
                Text(
                    text = "İptal",
                    color = CoralRed,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
        }
    }
}

@Composable
private fun VideoResultContent(
    result: VideoAnalysisResult,
    currentFrameIndex: Int,
    isPlaying: Boolean,
    playbackSpeed: Float,
    showSkeleton: Boolean,
    onSelectFrame: (Int) -> Unit,
    onTogglePlay: () -> Unit,
    onStepFrame: (Int) -> Unit,
    onToggleSpeed: () -> Unit,
    onPickAnother: () -> Unit,
    onSaveSession: () -> Unit
) {
    val currentFrame = result.frames[currentFrameIndex]
    val poseState = currentFrame.poseState
    val issues = remember(result) {
        result.issueCounts.entries.filter { it.value > 0 }.sortedByDescending { it.value }
    }

    val severityColor = when (poseState.severity) {
        FormSeverity.GOOD -> Emerald
        FormSeverity.WARNING -> Amber
        FormSeverity.ERROR -> CoralRed
    }

    val scoreColor = when {
        result.totalReps == 0 -> TextSecondary
        result.avgFormScore >= 85 -> Emerald
        result.avgFormScore >= 70 -> Amber
        else -> CoralRed
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Skeleton Video Replay Viewer Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(SurfaceDark)
                .border(1.dp, BorderSlate, RoundedCornerShape(20.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(330.dp)
                    .background(Color.Black)
            ) {
                if (!currentFrame.thumbnail.isRecycled) {
                    val imageBitmap = remember(currentFrame) {
                        currentFrame.thumbnail.asImageBitmap()
                    }
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = "Analiz edilen video karesi",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (showSkeleton && poseState.landmarks.size >= 29) {
                    VideoSkeletonOverlay(
                        frame = currentFrame,
                        variation = result.variation,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Top-left Phase & Rep pills
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val phaseLabel = when (poseState.phase) {
                        "UP" -> "HAZIR"
                        "DOWN" -> "DİPTE"
                        else -> "BEKLİYOR"
                    }
                    val phaseColor = when (poseState.phase) {
                        "UP" -> Emerald
                        "DOWN" -> Sky
                        else -> Amber
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .border(1.dp, phaseColor.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = phaseLabel,
                            color = phaseColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.72f))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "Tekrar: ${poseState.reps}",
                            color = Color.White,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Top-right angle view pill
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (poseState.isFrontView) "ÖN AÇI" else "YAN AÇI",
                        color = Sky,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Bottom-left Angle Badges
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    poseState.elbowAngle?.let { elbow ->
                        OverlayMetricBadge("Dirsek ${elbow}°", Sky)
                    }
                    poseState.bodyAngle?.let { body ->
                        val bodyTint = if (body < result.variation.thresholds.minBodyAngle) {
                            CoralRed
                        } else {
                            Emerald
                        }
                        OverlayMetricBadge("Bel ${body}°", bodyTint)
                    }
                }

                // Bottom-right Timestamp
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.76f))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "${formatVideoTimestamp(currentFrame.timestampMs)} / ${formatVideoTimestamp(result.durationMs)}",
                        color = Color.White,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Live frame feedback strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(severityColor.copy(alpha = 0.14f))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    if (poseState.severity == FormSeverity.GOOD) {
                        Icons.Default.CheckCircle
                    } else {
                        Icons.Default.Warning
                    },
                    contentDescription = null,
                    tint = severityColor,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = poseState.feedbackText,
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2
                )
            }

            // Scrubber + Rep Markers + Transport Controls
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val maxIndex = result.frames.lastIndex.coerceAtLeast(1)

                // Timeline with visual rep markers stacked cleanly above Slider
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (result.repMarkers.isNotEmpty() && result.frames.size > 1) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(14.dp)
                                .padding(horizontal = 10.dp)
                        ) {
                            result.repMarkers.forEach { marker ->
                                val fraction = (marker.frameIndex.toFloat() / maxIndex.toFloat())
                                    .coerceIn(0f, 1f)
                                val x = fraction * size.width
                                val markerColor = if (marker.rep.issues.isEmpty()) Emerald else Amber
                                val isNearCurrent = abs(currentFrameIndex - marker.frameIndex) <= 1
                                drawLine(
                                    color = markerColor.copy(alpha = 0.7f),
                                    start = Offset(x, 5f),
                                    end = Offset(x, size.height),
                                    strokeWidth = if (isNearCurrent) 4.5f else 3f,
                                    cap = StrokeCap.Round
                                )
                                drawCircle(
                                    color = markerColor,
                                    radius = if (isNearCurrent) 5.5f else 4f,
                                    center = Offset(x, 5f)
                                )
                            }
                        }
                    }

                    Slider(
                        value = currentFrameIndex.toFloat(),
                        onValueChange = { value ->
                            onSelectFrame(value.roundToInt())
                        },
                        valueRange = 0f..maxIndex.toFloat(),
                        enabled = result.frames.size > 1,
                        colors = SliderDefaults.colors(
                            thumbColor = Emerald,
                            activeTrackColor = Emerald,
                            inactiveTrackColor = BorderSlate
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Playback controls row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Speed toggle
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (playbackSpeed < 1.0f) Sky.copy(alpha = 0.2f) else SurfaceElevated
                            )
                            .border(
                                1.dp,
                                if (playbackSpeed < 1.0f) Sky.copy(alpha = 0.5f) else BorderSlate,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable { onToggleSpeed() }
                            .padding(horizontal = 11.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = if (playbackSpeed < 1.0f) "0.5x" else "1x",
                            color = if (playbackSpeed < 1.0f) Sky else TextPrimary,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 12.sp
                        )
                    }

                    // Step back / Play-Pause / Step forward
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        IconButton(
                            onClick = { onStepFrame(-1) },
                            enabled = currentFrameIndex > 0,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(SurfaceElevated)
                        ) {
                            Icon(
                                Icons.Default.SkipPrevious,
                                contentDescription = "Önceki kare",
                                tint = if (currentFrameIndex > 0) TextPrimary else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        IconButton(
                            onClick = onTogglePlay,
                            enabled = result.frames.size > 1,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Emerald)
                        ) {
                            Icon(
                                if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (isPlaying) "Duraklat" else "Oynat",
                                tint = BgDark,
                                modifier = Modifier.size(26.dp)
                            )
                        }

                        IconButton(
                            onClick = { onStepFrame(1) },
                            enabled = currentFrameIndex < result.frames.lastIndex,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(SurfaceElevated)
                        ) {
                            Icon(
                                Icons.Default.SkipNext,
                                contentDescription = "Sonraki kare",
                                tint = if (currentFrameIndex < result.frames.lastIndex) TextPrimary else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    // Frame counter pill
                    Text(
                        text = "${currentFrameIndex + 1}/${result.frames.size}",
                        color = TextSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // 2. Four Summary Stat Pills (2x2 clean grid)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnalysisStatCard(
                    title = "Tekrar",
                    value = "${result.totalReps}",
                    valueColor = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                AnalysisStatCard(
                    title = "Form Puanı",
                    value = if (result.totalReps > 0) "%${result.avgFormScore}" else "--",
                    valueColor = scoreColor,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnalysisStatCard(
                    title = "Ort. Derinlik",
                    value = result.avgMinElbowAngle?.let { "${it}°" } ?: "--",
                    valueColor = Sky,
                    modifier = Modifier.weight(1f)
                )
                AnalysisStatCard(
                    title = "Ort. Tempo",
                    value = result.avgTempoMs?.let { formatTempoSec(it) } ?: "--",
                    valueColor = Purple,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 3. Form Summary & Detected Mistakes
        if (result.totalReps == 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Amber.copy(alpha = 0.12f))
                    .border(1.dp, Amber.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = Amber,
                    modifier = Modifier.size(20.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Tamamlanmış Şınav Algılanmadı",
                        color = Amber,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.5.sp
                    )
                    Text(
                        text = "Zaman çizelgesini kaydırarak kare kare kontrol edebilir veya tüm gövdenin kadrajda olduğu başka bir video deneyebilirsin.",
                        color = TextPrimary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        } else if (issues.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Emerald.copy(alpha = 0.14f))
                    .border(1.dp, Emerald.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = Emerald,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = "Harika teknik! Bu videoda belirgin bir form hatası tespit edilmedi.",
                    color = TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }
        }

        if (issues.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Tespit Edilen Form Hataları",
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
                issues.forEach { (issue, count) ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Amber.copy(alpha = 0.10f))
                            .border(1.dp, Amber.copy(alpha = 0.32f), RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = Amber,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = issue.label,
                                    color = Amber,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                            Text(
                                text = "$count kez",
                                color = Amber,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 12.sp
                            )
                        }
                        Text(
                            text = issue.recommendation,
                            color = TextPrimary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
            }
        }

        // 4. Per-Rep Micro-Progression Cards (tappable to jump straight to that rep)
        if (result.repMarkers.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Tekrar Bazlı Detay (${result.repMarkers.size})",
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                    Text(
                        text = "Anına atlamak için dokun",
                        color = Sky,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                result.repMarkers.forEach { marker ->
                    RepBreakdownCard(
                        marker = marker,
                        isBest = marker.rep.repNumber == result.bestRepNumber,
                        isSelected = abs(currentFrameIndex - marker.frameIndex) <= 1,
                        onClick = { onSelectFrame(marker.frameIndex) }
                    )
                }
            }
        }

        // 5. Action Buttons ("Başka Video" & "Antrenmanı Kaydet")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onPickAnother,
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, BorderSlate)
            ) {
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = null,
                    tint = TextPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Başka Video",
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.5.sp
                )
            }

            Button(
                onClick = onSaveSession,
                enabled = result.totalReps > 0,
                modifier = Modifier
                    .weight(1.35f)
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Emerald,
                    contentColor = BgDark,
                    disabledContainerColor = SurfaceElevated,
                    disabledContentColor = TextSecondary
                )
            ) {
                Icon(
                    Icons.Default.Save,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Antrenmanı Kaydet",
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 13.5.sp
                )
            }
        }

        Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun VideoSkeletonOverlay(
    frame: AnalyzedVideoFrame,
    variation: PushupVariation,
    modifier: Modifier = Modifier
) {
    val liveState = frame.poseState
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

    // Pre-allocated Paints and RectF (zero allocation in Canvas draw loop)
    val badgeBgPaint = remember {
        android.graphics.Paint().apply {
            color = android.graphics.Color.argb(205, 9, 13, 22)
            isAntiAlias = true
        }
    }
    val badgeStrokePaint = remember {
        android.graphics.Paint().apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 2.5f
            isAntiAlias = true
        }
    }
    val badgeTextPaint = remember {
        android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            textSize = 24f
            isFakeBoldText = true
            isAntiAlias = true
        }
    }
    val badgeRect = remember { android.graphics.RectF() }
    val dashedEffect = remember { PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f) }

    Canvas(modifier = modifier) {
        val lms = liveState.landmarks
        if (lms.size < 29 || frame.thumbnail.isRecycled) return@Canvas

        // ContentScale.Fit alignment parity: min(boxW/imgW, boxH/imgH)
        val imgW = frame.thumbnail.width.toFloat().coerceAtLeast(1f)
        val imgH = frame.thumbnail.height.toFloat().coerceAtLeast(1f)
        val scale = min(size.width / imgW, size.height / imgH)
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
                drawLine(color.copy(alpha = 0.28f), start, end, strokeWidth = 16f, cap = StrokeCap.Round)
                drawLine(color, start, end, strokeWidth = 7.5f, cap = StrokeCap.Round)
            } else {
                drawLine(color.copy(alpha = 0.32f), start, end, strokeWidth = 4.5f, cap = StrokeCap.Round)
            }
        }

        // Dashed ideal plank guide line when hip sag/pike occurs in side view
        if (liveState.showIdealPlankLine) {
            val sIdx = if (liveState.activeSideRight) 12 else 11
            val kIdx = if (liveState.activeSideRight) 26 else 25
            val aIdx = if (liveState.activeSideRight) 28 else 27
            val lowerIdx = if (variation.thresholds.useKneeLine || lms[aIdx].visibility < 0.35f) kIdx else aIdx
            if (lms[sIdx].visibility >= 0.35f && lms[lowerIdx].visibility >= 0.35f) {
                drawLine(
                    color = Emerald.copy(alpha = 0.88f),
                    start = mapPoint(lms[sIdx]),
                    end = mapPoint(lms[lowerIdx]),
                    strokeWidth = 5f,
                    cap = StrokeCap.Round,
                    pathEffect = dashedEffect
                )
            }
        }

        if (liveState.isFrontView) {
            for ((a, b) in VIDEO_BRIDGE_EDGES) drawBone(a, b, torsoColor, primary = true)
            for ((a, b) in VIDEO_LEFT_TORSO_EDGES + VIDEO_RIGHT_TORSO_EDGES) drawBone(a, b, torsoColor, primary = false)
            for ((a, b) in VIDEO_LEFT_ARM_EDGES + VIDEO_RIGHT_ARM_EDGES) drawBone(a, b, armColor, primary = true)
        } else {
            val backArm = if (liveState.activeSideRight) VIDEO_LEFT_ARM_EDGES else VIDEO_RIGHT_ARM_EDGES
            val backTorso = if (liveState.activeSideRight) VIDEO_LEFT_TORSO_EDGES else VIDEO_RIGHT_TORSO_EDGES
            val activeArm = if (liveState.activeSideRight) VIDEO_RIGHT_ARM_EDGES else VIDEO_LEFT_ARM_EDGES
            val activeTorso = if (liveState.activeSideRight) VIDEO_RIGHT_TORSO_EDGES else VIDEO_LEFT_TORSO_EDGES

            for ((a, b) in backArm + backTorso + VIDEO_BRIDGE_EDGES) drawBone(a, b, torsoColor, primary = false)
            for ((a, b) in activeTorso) drawBone(a, b, torsoColor, primary = true)
            for ((a, b) in activeArm) drawBone(a, b, armColor, primary = true)
        }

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
            val radius = 32f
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
                style = Stroke(width = 3.5f, cap = StrokeCap.Round)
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

        val nose = lms[0]
        if (nose.visibility >= 0.45f) {
            drawCircle(
                color = torsoColor.copy(alpha = 0.55f),
                radius = 20f,
                center = mapPoint(nose),
                style = Stroke(width = 3.5f)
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
            drawCircle(color.copy(alpha = 0.32f), radius = 15f, center = center)
            drawCircle(color, radius = 9.5f, center = center)
            drawCircle(Color.White, radius = 5.5f, center = center)
        }

        torsoJoints.forEach { drawJointNode(it, torsoColor) }
        armJoints.forEach { drawJointNode(it, armColor) }

        fun drawJointLabel(idx: Int, text: String, borderColor: Color) {
            val p = lms[idx]
            if (p.visibility < 0.35f) return
            val pos = mapPoint(p)
            val tw = badgeTextPaint.measureText(text)
            val boxW = tw + 20f
            val boxH = 34f
            val maxLeft = (size.width - boxW - 8f).coerceAtLeast(8f)
            val maxTop = (size.height - boxH - 42f).coerceAtLeast(42f)
            val left = (pos.x + 14f).coerceIn(8f, maxLeft)
            val top = (pos.y - 32f).coerceIn(42f, maxTop)
            badgeRect.set(left, top, left + boxW, top + boxH)
            badgeStrokePaint.color = borderColor.toArgb()
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawRoundRect(badgeRect, 10f, 10f, badgeBgPaint)
                canvas.nativeCanvas.drawRoundRect(badgeRect, 10f, 10f, badgeStrokePaint)
                canvas.nativeCanvas.drawText(text, left + 10f, top + 24f, badgeTextPaint)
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

@Composable
private fun OverlayMetricBadge(text: String, accent: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.76f))
            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = accent,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun AnalysisStatCard(
    title: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceDark)
            .border(1.dp, BorderSlate, RoundedCornerShape(16.dp))
            .padding(vertical = 12.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = value,
            color = valueColor,
            fontSize = 22.sp,
            fontWeight = FontWeight.Black
        )
        Text(
            text = title,
            color = TextSecondary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun RepBreakdownCard(
    marker: VideoRepMarker,
    isBest: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val rep = marker.rep
    val scoreColor = when {
        rep.score >= 85 -> Emerald
        rep.score >= 70 -> Amber
        else -> CoralRed
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (isSelected) EmeraldDark.copy(alpha = 0.35f) else SurfaceDark)
            .border(
                width = if (isSelected) 1.5.dp else 1.dp,
                color = if (isSelected) Emerald else BorderSlate,
                shape = RoundedCornerShape(16.dp)
            )
            .clickable { onClick() }
            .padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) Emerald else SurfaceElevated)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "#${rep.repNumber}",
                        color = if (isSelected) BgDark else TextPrimary,
                        fontWeight = FontWeight.Black,
                        fontSize = 13.sp
                    )
                }

                if (isBest) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Amber.copy(alpha = 0.18f))
                            .border(1.dp, Amber.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            Icons.Default.Star,
                            contentDescription = null,
                            tint = Amber,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = "En İyi",
                            color = Amber,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }

                Text(
                    text = formatVideoTimestamp(marker.timestampMs),
                    color = TextSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Text(
                text = "%${rep.score}",
                color = scoreColor,
                fontWeight = FontWeight.Black,
                fontSize = 16.sp
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Min Dirsek: ${rep.minElbowAngle}°",
                color = Sky,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Tempo: ${formatTempoSec(rep.durationMs)}",
                color = TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        if (rep.issues.isEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = Emerald,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "Temiz tekrar",
                    color = Emerald,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(rep.issues) { issue ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Amber.copy(alpha = 0.16f))
                            .border(1.dp, Amber.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = issue.label,
                            color = Amber,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

private fun formatVideoTimestamp(ms: Long): String {
    val safeMs = ms.coerceAtLeast(0L)
    val totalTenths = safeMs / 100L
    val tenths = (totalTenths % 10L).toInt()
    val totalSec = (totalTenths / 10L).toInt()
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "%02d:%02d.%d".format(mins, secs, tenths)
}

private fun formatTempoSec(durationMs: Long): String {
    val safeMs = durationMs.coerceAtLeast(0L)
    val tenths = ((safeMs + 50L) / 100L).toInt()
    val whole = tenths / 10
    val frac = tenths % 10
    return "$whole.${frac}sn"
}
