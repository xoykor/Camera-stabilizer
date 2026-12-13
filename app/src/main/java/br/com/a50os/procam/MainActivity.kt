package br.com.a50os.procam

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoGraph
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Highlight
import androidx.compose.material.icons.rounded.Straighten
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import br.com.a50os.procam.camera.AspectRatioMode
import br.com.a50os.procam.camera.Camera2Controller
import br.com.a50os.procam.camera.CameraUiState
import br.com.a50os.procam.camera.FlashMode
import br.com.a50os.procam.camera.ShootMode
import br.com.a50os.procam.camera.StabilityLevel
import br.com.a50os.procam.camera.StabilizationMode
import br.com.a50os.procam.camera.WhiteBalanceMode
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val AccentCyan = Color(0xFF38BDF8)
private val AccentEmerald = Color(0xFF34D399)
private val AccentAmber = Color(0xFFFBBF24)
private val AccentCoral = Color(0xFFF87171)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = AccentCyan, background = Color.Black)) {
                ProCamApp()
            }
        }
    }
}

@Composable
private fun ProCamApp() {
    val context = LocalContext.current
    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
        hasPermission = perms[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        hasAudioPermission = perms[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    LaunchedEffect(Unit) {
        if (!hasPermission || !hasAudioPermission) {
            launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    if (!hasPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Permissão de câmera necessária", color = Color.White, fontSize = 18.sp)
                Button(onClick = { launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) }) {
                    Text("Permitir Câmera")
                }
            }
        }
        return
    }

    val controller = remember { Camera2Controller(context) }
    val state by controller.state.collectAsStateWithLifecycle()
    var focusTapPoint by remember { mutableStateOf<Offset?>(null) }
    var proControlTab by remember { mutableIntStateOf(0) } // 0=ISO, 1=Shutter, 2=WB, 3=Foco

    DisposableEffect(Unit) {
        controller.startBackground()
        onDispose {
            controller.stopBackground()
        }
    }

    LaunchedEffect(focusTapPoint) {
        if (focusTapPoint != null) {
            delay(900)
            focusTapPoint = null
        }
    }

    LaunchedEffect(state.statusMessage) {
        if (state.statusMessage != null) {
            delay(2800)
            controller.clearStatus()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        val activeRatio = if (state.shootMode == ShootMode.VIDEO) AspectRatioMode.RATIO_16_9 else state.aspectRatio
        val previewBoxModifier = activeRatio.portraitBoxRatio?.let { ratio ->
            Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .aspectRatio(ratio)
                .clip(RoundedCornerShape(4.dp))
        } ?: Modifier.fillMaxSize()

        Box(modifier = previewBoxModifier) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            focusTapPoint = offset
                            val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            controller.triggerTapFocus(nx, ny)
                        }
                    },
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) {
                                val r = h.surfaceFrame
                                controller.onPreviewSurfaceAvailable(h.surface, r.width().coerceAtLeast(1), r.height().coerceAtLeast(1))
                            }
                            override fun surfaceChanged(h: SurfaceHolder, fmt: Int, w: Int, hgt: Int) {
                                controller.onPreviewSurfaceAvailable(h.surface, w, hgt)
                            }
                            override fun surfaceDestroyed(h: SurfaceHolder) {
                                controller.onPreviewSurfaceDestroyed()
                            }
                        })
                    }
                },
                update = { _ -> }
            )

            // Sobreposicoes inteligentes alinhadas ao enquadramento real
            ViewfinderOverlays(
                showGrid = state.gridEnabled,
                showHorizon = state.horizonEnabled,
                horizonDeg = state.horizonDegrees,
                focusTap = focusTapPoint
            )
        }

        // Barra superior + Telemetria + Histograma
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Color.Black.copy(alpha = 0.45f))
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = controller::cycleFlashMode) {
                    val icon = when (state.flashMode) {
                        FlashMode.OFF -> Icons.Rounded.FlashOff
                        FlashMode.AUTO -> Icons.Rounded.FlashAuto
                        FlashMode.ON -> Icons.Rounded.FlashOn
                        FlashMode.TORCH -> Icons.Rounded.Highlight
                    }
                    Icon(icon, contentDescription = "Flash", tint = if (state.flashMode == FlashMode.OFF) Color.White else AccentAmber)
                }

                // Botao Estabilizacao (EIS OFF / EIS / ACAO / HORIZ.)
                val stabColor = when (state.stabilizationMode) {
                    StabilizationMode.OFF -> Color.Gray
                    StabilizationMode.STANDARD -> AccentCyan
                    StabilizationMode.STRONG -> AccentAmber
                    StabilizationMode.HORIZON_LOCK -> AccentEmerald
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(stabColor.copy(alpha = 0.2f))
                        .clickable { controller.cycleStabilizationMode() }
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = state.stabilizationMode.shortLabel,
                        color = stabColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Botao Proporcao (4:3 / 16:9 / 1:1 / Full)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(AccentCyan.copy(alpha = 0.2f))
                        .clickable(enabled = !state.isRecording && state.shootMode != ShootMode.VIDEO) { controller.cycleAspectRatio() }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = if (state.shootMode == ShootMode.VIDEO) "16:9" else state.aspectRatio.label,
                        color = AccentCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Botao RAW (.DNG)
                val rawActive = state.rawEnabled
                val rawSupported = state.activeLens?.supportsRaw == true
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            when {
                                rawActive -> AccentEmerald.copy(alpha = 0.25f)
                                rawSupported -> Color.White.copy(alpha = 0.12f)
                                else -> AccentAmber.copy(alpha = 0.14f)
                            }
                        )
                        .clickable { controller.toggleRaw() }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = if (rawActive) "RAW+JPG" else if (rawSupported) "RAW OFF" else "RAW (HAL)",
                        color = if (rawActive) AccentEmerald else if (rawSupported) Color.White else AccentAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                IconButton(onClick = controller::toggleGrid) {
                    Icon(Icons.Rounded.GridOn, contentDescription = "Grade", tint = if (state.gridEnabled) AccentCyan else Color.Gray)
                }
                IconButton(onClick = controller::toggleHorizon) {
                    Icon(Icons.Rounded.Straighten, contentDescription = "Horizonte", tint = if (state.horizonEnabled) AccentCyan else Color.Gray)
                }
                IconButton(onClick = controller::toggleHistogram) {
                    Icon(Icons.Rounded.AutoGraph, contentDescription = "Histograma", tint = if (state.histogramEnabled) AccentCyan else Color.Gray)
                }
            }

            // Linha HUD do sensor + Histograma ao vivo
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val lens = state.activeLens
                val shutterStr = formatShutter(if (state.shootMode == ShootMode.PRO_MANUAL) state.manualShutterNs else state.liveShutterNs)
                val isoVal = if (state.shootMode == ShootMode.PRO_MANUAL) state.effectiveIso else state.liveIso
                val isoStr = isoVal?.toString() ?: "—"
                val isoModeTag = if (state.shootMode == ShootMode.PRO_MANUAL && state.isIsoAuto) " (Auto)" else ""
                val boostTag = if (state.shootMode == ShootMode.PRO_MANUAL && state.digitalGainBoost > 1.06f) {
                    String.format(Locale.US, " • Ganho %.1fx", state.digitalGainBoost)
                } else {
                    ""
                }
                Column {
                    Text(
                        text = "${lens?.hardwareLevelName ?: "…"} • ISO $isoStr$isoModeTag • $shutterStr$boostTag",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (state.isRecording) {
                        val secs = state.recordingDurationMs / 1000L
                        Text(
                            text = String.format(Locale.US, "● REC %02d:%02d", secs / 60L, secs % 60L),
                            color = AccentCoral,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    } else {
                        val stabColor = when (state.stabilityLevel) {
                            StabilityLevel.STEADY -> AccentEmerald
                            StabilityLevel.MOVING -> AccentAmber
                            StabilityLevel.SHAKY -> AccentCoral
                        }
                        val cropTxt = if (state.activeCropPercent > 0) " • -${state.activeCropPercent}%" else ""
                        Text(
                            text = "IMU ${state.imuRateHz}Hz • ${state.stabilityLevel.label}$cropTxt",
                            color = stabColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    if (state.highlightClippingPercent >= 4f) {
                        Text(
                            text = String.format(Locale.US, "Alerta: %.0f%% altas luzes estouradas", state.highlightClippingPercent),
                            color = AccentCoral,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                if (state.histogramEnabled) {
                    HistogramView(
                        bins = state.histogramBins,
                        clipping = state.highlightClippingPercent >= 4f,
                        modifier = Modifier
                            .size(width = 104.dp, height = 34.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(2.dp)
                    )
                }
            }
        }

        // Deck inferior: Controles inteligentes + Lentes + Obturador
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(Color.Black.copy(alpha = 0.72f))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            state.statusMessage?.let { msg ->
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF1C2432))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(msg, color = Color.White, fontSize = 12.sp)
                }
            }

            // Painel de controle contextual (AUTO+ -> EV | PRO -> ISO/Shutter/WB/Foco | VIDEO -> EIS/RS/EV)
            if (state.shootMode == ShootMode.AUTO_SMART) {
                val lens = state.activeLens
                val evMin = lens?.aeCompRange?.lower ?: -6
                val evMax = lens?.aeCompRange?.upper ?: 6
                val evVal = state.evStep * (lens?.aeCompStep ?: 0.33f)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = String.format(Locale.US, "EV %+.1f", evVal),
                        color = AccentCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Slider(
                        value = state.evStep.toFloat(),
                        onValueChange = { controller.setEvStep(it.roundToInt()) },
                        valueRange = evMin.toFloat()..evMax.toFloat(),
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan)
                    )
                }
            } else if (state.shootMode == ShootMode.VIDEO) {
                VideoControlPanel(state = state, controller = controller)
            } else {
                ProControlPanel(
                    state = state,
                    selectedTab = proControlTab,
                    onSelectTab = { proControlTab = it },
                    controller = controller
                )
            }

            // Controles de Zoom real (1x / 2x / 4x) + Troca Frontal/Traseira
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val maxZ = state.activeLens?.maxZoomRatio ?: 4.0f
                val zoomSteps = listOf(1.0f, 2.0f, 4.0f).filter { it <= maxZ + 0.05f }
                zoomSteps.forEach { z ->
                    val selected = abs(state.zoomRatio - z) < 0.15f
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 6.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(if (selected) AccentCyan.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.1f))
                            .clickable { controller.setZoomRatio(z) }
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "${z.roundToInt()}x",
                            color = if (selected) AccentCyan else Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                IconButton(onClick = controller::switchFrontBack) {
                    Icon(
                        Icons.Rounded.Cameraswitch,
                        contentDescription = "Trocar câmera",
                        tint = Color.White
                    )
                }
            }

            // Seletor de Modo (AUTO+ / PRO / VIDEO) + Botao de Disparo/Gravacao
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ModeChip("AUTO+", state.shootMode == ShootMode.AUTO_SMART) {
                    controller.setShootMode(ShootMode.AUTO_SMART)
                }

                // Botao Obturador / Gravar Video
                val isVideo = state.shootMode == ShootMode.VIDEO
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .border(4.dp, Color.White, CircleShape)
                        .padding(if (isVideo && state.isRecording) 16.dp else 6.dp)
                        .clip(if (isVideo && state.isRecording) RoundedCornerShape(8.dp) else CircleShape)
                        .background(
                            when {
                                isVideo -> AccentCoral
                                state.isCapturing -> AccentAmber
                                else -> Color.White
                            }
                        )
                        .clickable(enabled = isVideo || !state.isCapturing) {
                            if (isVideo) {
                                controller.toggleVideoRecording(hasAudioPermission)
                            } else {
                                controller.capturePhoto()
                            }
                        }
                )

                ModeChip("PRO", state.shootMode == ShootMode.PRO_MANUAL) {
                    controller.setShootMode(ShootMode.PRO_MANUAL)
                }
                ModeChip("VÍDEO", state.shootMode == ShootMode.VIDEO) {
                    controller.setShootMode(ShootMode.VIDEO)
                }
            }
        }
    }
}

@Composable
private fun VideoControlPanel(state: CameraUiState, controller: Camera2Controller) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            StabilizationMode.entries.forEach { mode ->
                val sel = state.stabilizationMode == mode
                val color = when (mode) {
                    StabilizationMode.OFF -> Color.Gray
                    StabilizationMode.STANDARD -> AccentCyan
                    StabilizationMode.STRONG -> AccentAmber
                    StabilizationMode.HORIZON_LOCK -> AccentEmerald
                }
                Text(
                    text = mode.shortLabel,
                    color = if (sel) color else Color.LightGray,
                    fontSize = 11.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (sel) color.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f))
                        .clickable { controller.setStabilizationMode(mode) }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                )
            }
            Text(
                text = if (state.rollingShutterCompensation) "RS ON" else "RS OFF",
                color = if (state.rollingShutterCompensation) AccentCyan else Color.Gray,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (state.rollingShutterCompensation) AccentCyan.copy(alpha = 0.2f)
                        else Color.White.copy(alpha = 0.08f)
                    )
                    .clickable { controller.toggleRollingShutter() }
                    .padding(horizontal = 8.dp, vertical = 5.dp)
            )
        }
        val lens = state.activeLens
        val evMin = lens?.aeCompRange?.lower ?: -6
        val evMax = lens?.aeCompRange?.upper ?: 6
        val evVal = state.evStep * (lens?.aeCompStep ?: 0.33f)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = String.format(Locale.US, "EV %+.1f", evVal),
                color = AccentCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Slider(
                value = state.evStep.toFloat(),
                onValueChange = { controller.setEvStep(it.roundToInt()) },
                valueRange = evMin.toFloat()..evMax.toFloat(),
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan)
            )
        }
    }
}

@Composable
private fun ModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) AccentCyan else Color.Gray,
        fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    )
}

@Composable
private fun ProControlPanel(
    state: CameraUiState,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    controller: Camera2Controller
) {
    val tabs = listOf("ISO", "Shutter", "EV", "WB", "Foco")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            tabs.forEachIndexed { idx, name ->
                val sel = idx == selectedTab
                Text(
                    text = name,
                    color = if (sel) AccentAmber else Color.LightGray,
                    fontSize = 12.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (sel) AccentAmber.copy(alpha = 0.18f) else Color.Transparent)
                        .clickable { onSelectTab(idx) }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        val lens = state.activeLens
        when (selectedTab) {
            0 -> { // ISO (com escala fotográfica logarítmica até ISO 6400 + botão AUTO)
                val isoStops = listOf(50, 80, 100, 160, 200, 320, 400, 640, 800, 1250, 1600, 2200, 3200, 4500, 6400)
                val curIso = state.effectiveIso
                val curIdx = isoStops.minByOrNull { abs(it - curIso) }?.let { isoStops.indexOf(it) } ?: 4
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (state.isIsoAuto) AccentEmerald.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.1f))
                            .clickable { controller.setIsoAuto(!state.isIsoAuto) }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (state.isIsoAuto) "AUTO" else "MANUAL",
                            color = if (state.isIsoAuto) AccentEmerald else Color.LightGray,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "ISO $curIso",
                        color = AccentAmber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Slider(
                        value = curIdx.toFloat(),
                        onValueChange = { controller.setManualIso(isoStops[it.roundToInt().coerceIn(0, isoStops.lastIndex)]) },
                        valueRange = 0f..(isoStops.lastIndex.toFloat()),
                        steps = isoStops.size - 2,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = AccentAmber, activeTrackColor = AccentAmber)
                    )
                }
            }
            1 -> { // Shutter (da esquerda = mais lento 1/10s até direita = mais rápido 1/8000s + compensação ISO Auto)
                val steps = listOf(
                    100_000_000L, // 1/10s
                    66_666_666L,  // 1/15s
                    33_333_333L,  // 1/30s
                    16_666_666L,  // 1/60s
                    8_000_000L,   // 1/125s
                    4_000_000L,   // 1/250s
                    2_000_000L,   // 1/500s
                    1_000_000L,   // 1/1000s
                    500_000L,     // 1/2000s
                    250_000L,     // 1/4000s
                    125_000L      // 1/8000s
                )
                val curIdx = steps.minByOrNull { abs(it - state.manualShutterNs) }?.let { steps.indexOf(it) } ?: 3
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (state.isShutterAuto) AccentEmerald.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.1f))
                                .clickable { controller.setShutterAuto(!state.isShutterAuto) }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = if (state.isShutterAuto) "AUTO" else formatShutter(state.manualShutterNs),
                                color = if (state.isShutterAuto) AccentEmerald else AccentAmber,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Slider(
                            value = curIdx.toFloat(),
                            onValueChange = { controller.setManualShutterNs(steps[it.roundToInt().coerceIn(0, steps.lastIndex)]) },
                            valueRange = 0f..(steps.lastIndex.toFloat()),
                            steps = steps.size - 2,
                            modifier = Modifier.weight(1f),
                            colors = SliderDefaults.colors(thumbColor = AccentAmber, activeTrackColor = AccentAmber)
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (state.isIsoAuto) AccentEmerald.copy(alpha = 0.2f) else AccentCoral.copy(alpha = 0.2f))
                                .clickable { controller.setIsoAuto(!state.isIsoAuto) }
                                .padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (state.isIsoAuto) "ISO Auto ${state.effectiveIso}" else "ISO Fixo ${state.effectiveIso}",
                                color = if (state.isIsoAuto) AccentEmerald else AccentCoral,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
            2 -> { // EV (Compensação de brilho no modo PRO)
                val evMin = lens?.aeCompRange?.lower ?: -6
                val evMax = lens?.aeCompRange?.upper ?: 6
                val evVal = state.evStep * (lens?.aeCompStep ?: 0.33f)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = String.format(Locale.US, "Brilho EV %+.1f", evVal),
                        color = AccentCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { controller.setEvStep(0) }
                    )
                    Slider(
                        value = state.evStep.toFloat(),
                        onValueChange = { controller.setEvStep(it.roundToInt()) },
                        valueRange = evMin.toFloat()..evMax.toFloat(),
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan)
                    )
                }
            }
            3 -> { // WB
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    WhiteBalanceMode.entries.forEach { wb ->
                        val sel = wb == state.whiteBalance
                        Text(
                            text = wb.label,
                            color = if (sel) AccentCyan else Color.LightGray,
                            fontSize = 11.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (sel) AccentCyan.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.08f))
                                .clickable { controller.setWhiteBalance(wb) }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                }
            }
            else -> { // Foco
                val isAuto = state.manualFocusNormalized == null
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isAuto) "AF" else String.format(Locale.US, "MF %.0f%%", (state.manualFocusNormalized ?: 0f) * 100f),
                        color = AccentCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { controller.setManualFocus(if (isAuto) 0.5f else null) }
                    )
                    Slider(
                        value = state.manualFocusNormalized ?: 0f,
                        onValueChange = { controller.setManualFocus(it) },
                        valueRange = 0f..1f,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = AccentCyan, activeTrackColor = AccentCyan)
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewfinderOverlays(
    showGrid: Boolean,
    showHorizon: Boolean,
    horizonDeg: Float,
    focusTap: Offset?
) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        if (showGrid) {
            val gridColor = Color.White.copy(alpha = 0.22f)
            drawLine(gridColor, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), 1.5f)
            drawLine(gridColor, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), 1.5f)
            drawLine(gridColor, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), 1.5f)
            drawLine(gridColor, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), 1.5f)
        }

        if (showHorizon) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val isLevel = abs(horizonDeg) <= 1.5f
            val color = if (isLevel) AccentEmerald else Color.White.copy(alpha = 0.7f)
            val rad = Math.toRadians(-horizonDeg.toDouble())
            val len = 95f
            val dx = (cos(rad) * len).toFloat()
            val dy = (sin(rad) * len).toFloat()
            drawLine(color, Offset(cx - dx, cy - dy), Offset(cx + dx, cy + dy), strokeWidth = if (isLevel) 5f else 3f, cap = StrokeCap.Round)
        }

        focusTap?.let { pt ->
            drawCircle(
                color = AccentAmber,
                radius = 48f,
                center = pt,
                style = Stroke(width = 3.5f)
            )
        }
    }
}

@Composable
private fun HistogramView(bins: FloatArray, clipping: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        if (bins.isEmpty()) return@Canvas
        val barW = size.width / bins.size
        bins.forEachIndexed { idx, norm ->
            val h = (norm * size.height).coerceIn(1f, size.height)
            val color = if (idx >= bins.size - 2 && clipping) AccentCoral else Color.White.copy(alpha = 0.85f)
            drawLine(
                color = color,
                start = Offset(idx * barW + barW / 2f, size.height),
                end = Offset(idx * barW + barW / 2f, size.height - h),
                strokeWidth = (barW * 0.85f).coerceAtLeast(1.5f)
            )
        }
    }
}

private fun formatShutter(ns: Long?): String {
    if (ns == null || ns <= 0L) return "—"
    val sec = ns / 1_000_000_000.0
    return if (sec >= 0.5) {
        String.format(Locale.US, "%.1fs", sec)
    } else {
        "1/${(1.0 / sec).roundToInt()}s"
    }
}
