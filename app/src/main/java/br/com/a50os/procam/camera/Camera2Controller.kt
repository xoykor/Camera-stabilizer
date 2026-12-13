package br.com.a50os.procam.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class Camera2Controller(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val imuEngine = ImuStabilizerEngine(context) { horizonDeg, omegaRadS, rateHz ->
        val level = when {
            omegaRadS < 0.14f -> StabilityLevel.STEADY
            omegaRadS < 0.55f -> StabilityLevel.MOVING
            else -> StabilityLevel.SHAKY
        }
        _state.update {
            it.copy(
                horizonDegrees = horizonDeg,
                angularSpeedDegS = Math.toDegrees(omegaRadS.toDouble()).toFloat(),
                imuRateHz = rateHz,
                stabilityLevel = level
            )
        }
    }
    private val glRenderer = StabilizedGlRenderer(imuEngine)
    private var videoRecorder: VideoRecorder? = null
    private var recordingStartMs = 0L
    private val durationTicker = object : Runnable {
        override fun run() {
            if (_state.value.isRecording) {
                _state.update { it.copy(recordingDurationMs = System.currentTimeMillis() - recordingStartMs) }
                bgHandler?.postDelayed(this, 250L)
            }
        }
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null

    private var currentCharacteristics: CameraCharacteristics? = null
    private var pendingRawImage: Image? = null
    private var pendingCaptureResult: TotalCaptureResult? = null
    private var lastHistogramTimeMs = 0L
    @Volatile private var sessionGeneration = 0L
    @Volatile private var hasPreviewSurface = false

    // Lucky Burst para foto estabilizada
    private val burstLock = Any()
    private var burstActive = false
    private var burstTargetCount = 0
    private val burstImages = mutableListOf<Pair<Long, ByteArray>>()
    private val burstScores = mutableMapOf<Long, Float>()

    // Produto de exposição de referência (ISO * tempo_ns) medido continuamente pelo AE e refinado pelo fotômetro YUV
    @Volatile private var referenceExposureProduct: Double = 400.0 * 16_666_666.0

    fun startBackground() {
        if (bgThread != null) return
        bgThread = HandlerThread("A50ProCamBg").apply { start() }
        bgHandler = Handler(bgThread!!.looper)
        imuEngine.start()
        glRenderer.start {
            if (hasPreviewSurface && cameraDevice == null) {
                openCamera(_state.value.activeLens, forceReopen = true)
            }
        }
        discoverLenses()
    }

    fun stopBackground() {
        if (_state.value.isRecording) {
            stopVideoRecordingInternal()
        }
        closeCamera()
        glRenderer.stop()
        imuEngine.stop()
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }

    fun onPreviewSurfaceAvailable(surface: Surface, width: Int, height: Int) {
        hasPreviewSurface = true
        glRenderer.setPreviewSurface(surface, width, height)
        if (cameraDevice == null && glRenderer.cameraInputSurface != null) {
            openCamera(_state.value.activeLens, forceReopen = true)
        }
    }

    fun onPreviewSurfaceDestroyed() {
        hasPreviewSurface = false
        glRenderer.clearPreviewSurface()
        closeCamera()
    }

    private fun discoverLenses() {
        val lenses = mutableListOf<CameraLensInfo>()
        val backCandidates = mutableListOf<CameraLensInfo>()
        val frontCandidates = mutableListOf<CameraLensInfo>()

        runCatching {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: continue
                if (jpegSizes.isEmpty()) continue

                val maxJpeg = jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1920, 1080)
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val supportsManual = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                val rawSizes = if (supportsRaw) map.getOutputSizes(ImageFormat.RAW_SENSOR) else null
                val maxRaw = rawSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }

                val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    else -> "LEGACY"
                }

                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.0f
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val aeRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-6, 6)
                val aeStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.33f
                val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
                val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                val videoSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
                val bestVideoSize = pickBestSize(videoSizes, 16f / 9f, maxWidth = 1920) ?: Size(1920, 1080)

                val info = CameraLensInfo(
                    cameraId = id,
                    label = id,
                    isFront = facing == CameraCharacteristics.LENS_FACING_FRONT,
                    focalLengthMm = focal,
                    hardwareLevelName = hwLevel,
                    supportsRaw = supportsRaw,
                    supportsManualSensor = supportsManual,
                    isoRange = isoRange,
                    exposureTimeRangeNs = expRange,
                    aeCompRange = aeRange,
                    aeCompStep = aeStep,
                    minFocusDistance = minFocus,
                    maxZoomRatio = maxZoom.coerceAtLeast(1.0f),
                    maxJpegSize = maxJpeg,
                    maxRawSize = maxRaw,
                    sensorPhysicalWidthMm = physSize?.width ?: 5.184f,
                    sensorPhysicalHeightMm = physSize?.height ?: 3.888f,
                    sensorOrientationDeg = sensorOrient,
                    videoSize = bestVideoSize
                )

                if (info.isFront) {
                    if (frontCandidates.isEmpty()) frontCandidates += info.copy(label = "Frontal")
                } else {
                    backCandidates += info
                }
            }
        }

        // Seleciona principal + ultrawide (evita cameras duplicadas logicas ou sensor de profundidade)
        val sortedBack = backCandidates
            .filter { it.maxJpegSize.width >= 1600 }
            .distinctBy { "%.1f".format(Locale.US, it.focalLengthMm) }
            .sortedBy { it.focalLengthMm }

        if (sortedBack.size >= 2) {
            lenses += sortedBack.first().copy(label = "0.5x")
            lenses += sortedBack.last().copy(label = "1x")
        } else {
            sortedBack.firstOrNull()?.let { lenses += it.copy(label = "1x") }
        }
        lenses += frontCandidates

        val initialLens = lenses.firstOrNull { it.label == "1x" } ?: lenses.firstOrNull()
        _state.update {
            it.copy(
                lenses = lenses,
                activeLens = it.activeLens ?: initialLens,
                rawEnabled = initialLens?.supportsRaw == true
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        lens: CameraLensInfo? = _state.value.activeLens,
        forceReopen: Boolean = false
    ) {
        val targetLens = lens ?: _state.value.lenses.firstOrNull() ?: return
        val handler = bgHandler ?: return
        if (glRenderer.cameraInputSurface == null) return

        if (!forceReopen && cameraDevice != null && _state.value.activeLens?.cameraId == targetLens.cameraId) {
            return
        }

        val gen = ++sessionGeneration
        handler.post {
            if (gen != sessionGeneration) return@post
            closeCameraInternal()

            val chars = runCatching { cameraManager.getCameraCharacteristics(targetLens.cameraId) }.getOrNull()
                ?: return@post
            currentCharacteristics = chars

            val st = _state.value
            val isVideo = st.shootMode == ShootMode.VIDEO
            val ratioMode = if (isVideo) AspectRatioMode.RATIO_16_9 else st.aspectRatio
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val allPreviewSizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
            val allJpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()

            val targetRatio = ratioMode.targetSensorRatio
            val previewSize = if (isVideo) {
                targetLens.videoSize
            } else {
                pickBestSize(allPreviewSizes, targetRatio, maxWidth = 1920) ?: Size(1440, 1080)
            }
            val jpegSize = pickBestSize(allJpegSizes, targetRatio, maxWidth = 8000)
                ?: targetLens.maxJpegSize

            glRenderer.setCameraBufferSize(previewSize.width, previewSize.height)
            glRenderer.updateLensGeometry(
                focalMm = targetLens.focalLengthMm,
                sensorW = targetLens.sensorPhysicalWidthMm,
                sensorH = targetLens.sensorPhysicalHeightMm,
                orientationDeg = targetLens.sensorOrientationDeg,
                front = targetLens.isFront,
                zoom = st.zoomRatio,
                mode = st.stabilizationMode,
                rollingShutter = st.rollingShutterCompensation
            )

            jpegReader = ImageReader.newInstance(
                jpegSize.width,
                jpegSize.height,
                ImageFormat.JPEG,
                4
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    onJpegImageAvailable(img)
                }, handler)
            }

            if (targetLens.supportsRaw && targetLens.maxRawSize != null) {
                rawReader = ImageReader.newInstance(
                    targetLens.maxRawSize.width,
                    targetLens.maxRawSize.height,
                    ImageFormat.RAW_SENSOR,
                    2
                ).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        pendingRawImage?.close()
                        pendingRawImage = img
                        tryWritePendingDng()
                    }, handler)
                }
            }

            yuvReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        val st = _state.value
                        if ((st.histogramEnabled || st.shootMode == ShootMode.PRO_MANUAL) && now - lastHistogramTimeMs >= 120L) {
                            lastHistogramTimeMs = now
                            computeLuminanceHistogram(img)
                        }
                    } finally {
                        img.close()
                    }
                }, handler)
            }

            _state.update {
                it.copy(
                    activeLens = targetLens,
                    previewSize = previewSize,
                    zoomRatio = 1.0f,
                    evStep = 0,
                    rawEnabled = it.rawEnabled && targetLens.supportsRaw
                )
            }

            runCatching {
                cameraManager.openCamera(targetLens.cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (gen != sessionGeneration) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        createPreviewSession(gen)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        if (cameraDevice == camera) cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        if (cameraDevice == camera) cameraDevice = null
                        showStatus("Erro ao abrir câmera ($error)")
                    }
                }, handler)
            }.onFailure {
                showStatus("Falha ao abrir câmera: ${it.message}")
            }
        }
    }

    private fun pickBestSize(sizes: List<Size>, targetRatio: Float, maxWidth: Int): Size? {
        val candidates = sizes.filter { it.width <= maxWidth && it.width >= 640 }
        if (candidates.isEmpty()) return sizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val matching = candidates.filter { abs((it.width.toFloat() / it.height.toFloat()) - targetRatio) <= 0.12f }
        return if (matching.isNotEmpty()) {
            matching.maxByOrNull { it.width.toLong() * it.height.toLong() }
        } else {
            candidates.minByOrNull { abs((it.width.toFloat() / it.height.toFloat()) - targetRatio) }
        }
    }

    private fun createPreviewSession(gen: Long) {
        if (gen != sessionGeneration) return
        val camera = cameraDevice ?: return
        val pSurface = glRenderer.cameraInputSurface ?: return
        val jSurface = jpegReader?.surface ?: return
        val ySurface = yuvReader?.surface ?: return
        val handler = bgHandler ?: return

        val isVideo = _state.value.shootMode == ShootMode.VIDEO
        val surfaces = if (isVideo) {
            mutableListOf(pSurface, ySurface)
        } else {
            mutableListOf(pSurface, jSurface, ySurface).also { list ->
                rawReader?.surface?.let { list += it }
            }
        }

        runCatching {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (gen != sessionGeneration || cameraDevice != camera) {
                        runCatching { session.close() }
                        return
                    }
                    captureSession = session
                    runCatching {
                        val template = if (isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
                        val builder = camera.createCaptureRequest(template).apply {
                            addTarget(pSurface)
                            addTarget(ySurface)
                        }
                        previewBuilder = builder
                        applyControlsToBuilder(builder, isStillCapture = false)
                        session.setRepeatingRequest(builder.build(), previewCallback, handler)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (gen == sessionGeneration) showStatus("Falha ao configurar sessão Camera2")
                }
            }, handler)
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            if (iso != null || exp != null) {
                val curState = _state.value
                if (curState.shootMode == ShootMode.AUTO_SMART && iso != null && exp != null && iso > 0 && exp > 0L) {
                    // Mantém o fotômetro de referência sincronizado com a cena real do AE
                    referenceExposureProduct = iso.toDouble() * exp.toDouble()
                }
                val displayedIso = if (curState.shootMode == ShootMode.PRO_MANUAL) {
                    curState.effectiveIso
                } else {
                    iso ?: curState.liveIso
                }
                _state.update {
                    it.copy(
                        liveIso = displayedIso,
                        liveShutterNs = exp ?: it.liveShutterNs
                    )
                }
            }
        }
    }

    private fun recomputeProExposure(st: CameraUiState): CameraUiState {
        val lens = st.activeLens
        val minHwIso = lens?.isoRange?.lower ?: 40
        val maxHwIso = lens?.isoRange?.upper ?: 1600
        val maxExtendedIso = 12800 // Permite ganho ISP/Tonemap até ISO 12800 em obturador muito rápido
        val minExp = lens?.exposureTimeRangeNs?.lower ?: 60_000L
        val maxExp = lens?.exposureTimeRangeNs?.upper ?: 100_000_000L

        val evFactor = 2.0.pow((st.evStep * (lens?.aeCompStep ?: 0.33f)).toDouble())
        val targetProduct = (referenceExposureProduct * evFactor).coerceAtLeast(minHwIso.toDouble() * minExp.toDouble())

        return when {
            st.isIsoAuto -> {
                val clampedShutter = st.manualShutterNs.coerceIn(minExp, maxExp)
                val idealIso = (targetProduct / clampedShutter.toDouble()).roundToInt().coerceIn(minHwIso, maxExtendedIso)
                val hwIso = idealIso.coerceIn(minHwIso, maxHwIso)
                val boost = (idealIso.toFloat() / hwIso.toFloat()).coerceIn(1.0f, 8.0f)
                st.copy(
                    manualShutterNs = clampedShutter,
                    manualIso = idealIso,
                    effectiveIso = idealIso,
                    liveIso = idealIso,
                    digitalGainBoost = boost
                )
            }
            st.isShutterAuto -> {
                val effIso = st.manualIso.coerceIn(minHwIso, maxExtendedIso)
                val hwIso = effIso.coerceIn(minHwIso, maxHwIso)
                val idealShutter = (targetProduct / hwIso.toDouble()).toLong().coerceIn(minExp, maxExp)
                val actualProduct = hwIso.toDouble() * idealShutter.toDouble()
                val boost = (targetProduct / actualProduct).toFloat().coerceIn(1.0f, 8.0f)
                val totalIso = (hwIso * boost).roundToInt().coerceIn(minHwIso, maxExtendedIso)
                st.copy(
                    manualShutterNs = idealShutter,
                    effectiveIso = totalIso,
                    liveIso = totalIso,
                    digitalGainBoost = boost
                )
            }
            else -> {
                val clampedShutter = st.manualShutterNs.coerceIn(minExp, maxExp)
                val effIso = st.manualIso.coerceIn(minHwIso, maxExtendedIso)
                val hwIso = effIso.coerceIn(minHwIso, maxHwIso)
                val boost = (effIso.toFloat() / hwIso.toFloat()).coerceIn(1.0f, 8.0f)
                st.copy(
                    manualShutterNs = clampedShutter,
                    effectiveIso = effIso,
                    liveIso = effIso,
                    digitalGainBoost = boost
                )
            }
        }
    }

    private fun buildBoostTonemapCurve(gain: Float): TonemapCurve {
        val numPoints = 33
        val pts = FloatArray(numPoints * 2)
        val g = gain.coerceIn(1.0f, 8.0f).toDouble()
        val invGamma = 1.0 / 2.2
        for (i in 0 until numPoints) {
            val x = i.toDouble() / (numPoints - 1).toDouble()
            // Ganho linear nas sombras/médios tons com rolloff suave nas altas luzes
            val boostedLinear = if (x <= 0.0) {
                0.0
            } else if (x >= 1.0) {
                1.0
            } else {
                ((g * x) / (1.0 + (g - 1.0) * x.pow(1.35))).coerceIn(0.0, 1.0)
            }
            val y = boostedLinear.pow(invGamma).toFloat().coerceIn(0f, 1f)
            pts[i * 2] = x.toFloat()
            pts[i * 2 + 1] = y
        }
        pts[0] = 0f
        pts[1] = 0f
        pts[pts.size - 2] = 1f
        pts[pts.size - 1] = 1f
        return TonemapCurve(pts, pts, pts)
    }

    private fun applyControlsToBuilder(builder: CaptureRequest.Builder, isStillCapture: Boolean) {
        val st = _state.value
        val lens = st.activeLens

        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, st.whiteBalance.awbValue)

        // Mapa de sombreamento de lente ativo para DNGs precisos
        runCatching {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
        }

        // Zoom digital real via CONTROL_ZOOM_RATIO (Android 11+)
        val maxZ = lens?.maxZoomRatio ?: 4.0f
        val clampedZoom = st.zoomRatio.coerceIn(1.0f, maxZ)
        runCatching {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        }

        if (st.shootMode == ShootMode.PRO_MANUAL && lens?.supportsManualSensor == true) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            val hwIso = lens.isoRange?.clamp(st.effectiveIso) ?: st.effectiveIso.coerceIn(40, 1600)
            val shutter = lens.exposureTimeRangeNs?.clamp(st.manualShutterNs) ?: st.manualShutterNs
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, hwIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)

            // Quando o obturador é rápido e o ISO efetivo ultrapassa o limite analógico/digital do sensor (1600/2500),
            // aplica curva de ganho no ISP (TonemapCurve) para manter o visor e o JPEG claros em tempo real!
            runCatching {
                if (st.digitalGainBoost > 1.04f) {
                    builder.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                    builder.set(CaptureRequest.TONEMAP_CURVE, buildBoostTonemapCurve(st.digitalGainBoost))
                } else {
                    builder.set(
                        CaptureRequest.TONEMAP_MODE,
                        if (isStillCapture) CameraMetadata.TONEMAP_MODE_HIGH_QUALITY else CameraMetadata.TONEMAP_MODE_FAST
                    )
                }
            }
        } else {
            val aeMode = when (st.flashMode) {
                FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, st.evStep)
            runCatching {
                builder.set(
                    CaptureRequest.TONEMAP_MODE,
                    if (isStillCapture) CameraMetadata.TONEMAP_MODE_HIGH_QUALITY else CameraMetadata.TONEMAP_MODE_FAST
                )
            }
        }

        if (st.flashMode == FlashMode.TORCH && !isStillCapture) {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        } else if (st.flashMode == FlashMode.OFF) {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        }

        val mf = st.manualFocusNormalized
        if (st.shootMode == ShootMode.PRO_MANUAL && mf != null && (lens?.minFocusDistance ?: 0f) > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf * (lens?.minFocusDistance ?: 0f))
        } else if (st.shootMode == ShootMode.VIDEO) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            val fpsRanges = currentCharacteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val fps30 = fpsRanges?.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: fpsRanges?.firstOrNull { it.upper == 30 }
            if (fps30 != null) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps30)
            }
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        if (isStillCapture) {
            builder.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            builder.set(
                CaptureRequest.JPEG_ORIENTATION,
                if (lens?.isFront == true) 270 else 90
            )
        }
    }

    private fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val handler = bgHandler ?: return
        runCatching {
            applyControlsToBuilder(builder, isStillCapture = false)
            session.setRepeatingRequest(builder.build(), previewCallback, handler)
        }
    }

    fun triggerTapFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val handler = bgHandler ?: return
        val sensorRect = currentCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        // Em retrato (90 graus), mapeia toque para o array do sensor
        val cx = (normY * sensorRect.width()).toInt().coerceIn(0, sensorRect.width())
        val cy = ((1f - normX) * sensorRect.height()).toInt().coerceIn(0, sensorRect.height())
        val half = (minOf(sensorRect.width(), sensorRect.height()) * 0.08f).toInt().coerceAtLeast(80)

        val focusRect = Rect(
            (cx - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (cx + half).coerceAtMost(sensorRect.width()),
            (cy + half).coerceAtMost(sensorRect.height())
        )
        val region = arrayOf(MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1))

        runCatching {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), previewCallback, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), previewCallback, handler)
        }
    }

    fun capturePhoto() {
        val handler = bgHandler ?: return
        if (cameraDevice == null || captureSession == null || jpegReader?.surface == null) return
        val st = _state.value
        if (st.isCapturing || st.shootMode == ShootMode.VIDEO) return

        _state.update { it.copy(isCapturing = true) }

        val trigger = {
            val useBurst = st.stabilizationMode in listOf(StabilizationMode.STRONG, StabilizationMode.HORIZON_LOCK) &&
                !st.rawEnabled && st.shootMode == ShootMode.AUTO_SMART
            if (useBurst) {
                captureLuckyBurst()
            } else {
                captureSinglePhoto()
            }
        }

        if (st.stabilizationMode != StabilizationMode.OFF && st.photoZeroShakeEnabled) {
            imuEngine.waitForLowShake(handler, maxWaitMs = 350L, thresholdRadS = 0.14f) {
                trigger()
            }
        } else {
            handler.post { trigger() }
        }
    }

    private fun captureSinglePhoto() {
        val camera = cameraDevice ?: run { _state.update { it.copy(isCapturing = false) }; return }
        val session = captureSession ?: run { _state.update { it.copy(isCapturing = false) }; return }
        val jSurface = jpegReader?.surface ?: run { _state.update { it.copy(isCapturing = false) }; return }
        val handler = bgHandler ?: return

        runCatching {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jSurface)
                if (_state.value.rawEnabled) {
                    rawReader?.surface?.let { addTarget(it) }
                }
            }
            applyControlsToBuilder(builder, isStillCapture = true)

            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    pendingCaptureResult = result
                    tryWritePendingDng()
                    _state.update { it.copy(isCapturing = false) }
                }
            }, handler)
        }.onFailure {
            _state.update { it.copy(isCapturing = false) }
            showStatus("Falha na captura: ${it.message}")
        }
    }

    private fun captureLuckyBurst() {
        val camera = cameraDevice ?: run { _state.update { it.copy(isCapturing = false) }; return }
        val session = captureSession ?: run { _state.update { it.copy(isCapturing = false) }; return }
        val jSurface = jpegReader?.surface ?: run { _state.update { it.copy(isCapturing = false) }; return }
        val handler = bgHandler ?: return

        synchronized(burstLock) {
            burstActive = true
            burstTargetCount = 3
            burstImages.clear()
            burstScores.clear()
        }

        runCatching {
            val requests = (0 until 3).map {
                camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jSurface)
                    applyControlsToBuilder(this, isStillCapture = true)
                }.build()
            }
            session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
                    val peakOmega = imuEngine.core.getPeakAngularSpeedBetween(ts, ts + exp)
                    synchronized(burstLock) {
                        burstScores[ts] = peakOmega
                        maybeFinalizeBurstLocked()
                    }
                }
            }, handler)
        }.onFailure {
            synchronized(burstLock) { burstActive = false }
            _state.update { it.copy(isCapturing = false) }
            showStatus("Falha no burst: ${it.message}")
        }
    }

    private fun onJpegImageAvailable(image: Image) {
        val isBurst: Boolean
        synchronized(burstLock) {
            isBurst = burstActive
            if (isBurst) {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                burstImages += (image.timestamp to bytes)
                image.close()
                maybeFinalizeBurstLocked()
                return
            }
        }
        saveJpegImage(image)
    }

    private fun maybeFinalizeBurstLocked() {
        if (!burstActive || burstImages.size < burstTargetCount || burstScores.size < burstTargetCount) return
        burstActive = false
        val best = burstImages.minByOrNull { (ts, _) -> burstScores[ts] ?: Float.MAX_VALUE }
        burstImages.clear()
        burstScores.clear()
        _state.update { it.copy(isCapturing = false) }
        if (best != null) {
            saveJpegBytes(best.second, tagPrefix = "A50_BURST")
        }
    }

    private fun saveJpegImage(image: Image) {
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            saveJpegBytes(bytes)
        } finally {
            image.close()
        }
    }

    private fun saveJpegBytes(rawBytes: ByteArray, tagPrefix: String = "A50") {
        try {
            var bytes = rawBytes
            val st = _state.value
            if (st.shootMode == ShootMode.PRO_MANUAL && st.digitalGainBoost > 1.08f) {
                bytes = boostJpegIfUnderexposed(bytes, st.digitalGainBoost)
            }
            if (st.stabilizationMode == StabilizationMode.HORIZON_LOCK) {
                val roll = imuEngine.core.horizonRollDeg
                if (abs(roll) in 0.8f..25f) {
                    bytes = levelJpegHorizon(bytes, -roll)
                }
            }

            val name = "${tagPrefix}_${timestamp()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/A50ProCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                showStatus("Salvo: DCIM/A50ProCam/$name")
            }
        } catch (e: Exception) {
            showStatus("Erro ao salvar JPEG: ${e.message}")
        }
    }

    private fun levelJpegHorizon(jpegBytes: ByteArray, angleDeg: Float): ByteArray {
        return runCatching {
            val src = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
            val w = src.width
            val h = src.height
            val m = Matrix().apply { postRotate(angleDeg, w * 0.5f, h * 0.5f) }
            val rotated = Bitmap.createBitmap(src, 0, 0, w, h, m, true)
            if (rotated !== src) src.recycle()

            val a = Math.toRadians(abs(angleDeg).toDouble())
            val aspect = maxOf(w.toFloat() / h.toFloat(), h.toFloat() / w.toFloat()).toDouble()
            val scale = (1.0 / (cos(a) + sin(a) * aspect)).toFloat().coerceIn(0.45f, 1.0f)
            val cropW = (w * scale).roundToInt().coerceIn(1, rotated.width)
            val cropH = (h * scale).roundToInt().coerceIn(1, rotated.height)
            val cx = ((rotated.width - cropW) / 2).coerceAtLeast(0)
            val cy = ((rotated.height - cropH) / 2).coerceAtLeast(0)

            val cropped = Bitmap.createBitmap(rotated, cx, cy, cropW, cropH)
            if (cropped !== rotated) rotated.recycle()

            val out = ByteArrayOutputStream(jpegBytes.size)
            cropped.compress(Bitmap.CompressFormat.JPEG, 98, out)
            cropped.recycle()
            out.toByteArray()
        }.getOrDefault(jpegBytes)
    }

    /**
     * Caso o codificador JPEG de hardware do Exynos ignore a TonemapCurve durante TEMPLATE_STILL_CAPTURE
     * em velocidades altas de obturador (> ISO 1600), aplica curva LUT sRGB com rolloff suave.
     */
    private fun boostJpegIfUnderexposed(jpegBytes: ByteArray, gain: Float): ByteArray {
        return runCatching {
            val sampleOpts = BitmapFactory.Options().apply { inSampleSize = 16 }
            val thumb = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, sampleOpts) ?: return jpegBytes
            val tw = thumb.width
            val th = thumb.height
            val thumbPixels = IntArray(tw * th)
            thumb.getPixels(thumbPixels, 0, tw, 0, 0, tw, th)
            thumb.recycle()

            var lumaSum = 0L
            for (px in thumbPixels) {
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                lumaSum += (r * 77 + g * 150 + b * 29) ushr 8
            }
            val meanLuma = lumaSum.toFloat() / thumbPixels.size.coerceAtLeast(1)
            // Se o ISP já aplicou a curva de ganho no JPEG (luminância normal), preserva o JPEG original
            if (meanLuma >= 82f) return jpegBytes

            // Preserva a orientação EXIF original
            val origExifOrientation = ByteArray(1) { ExifInterface.ORIENTATION_UNDEFINED.toByte() }
            runCatching {
                val exif = ExifInterface(jpegBytes.inputStream())
                origExifOrientation[0] = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                ).toByte()
            }

            // Constrói LUT de 256 níveis com ganho linear no espaço sRGB linearizado e rolloff suave
            val lut = IntArray(256)
            val gVal = gain.coerceIn(1.0f, 8.0f).toDouble()
            for (v in 0..255) {
                val srgb = v / 255.0
                val lin = srgb.pow(2.2)
                val boosted = ((gVal * lin) / (1.0 + (gVal - 1.0) * lin.pow(1.35))).coerceIn(0.0, 1.0)
                lut[v] = (boosted.pow(1.0 / 2.2) * 255.0).roundToInt().coerceIn(0, 255)
            }

            val fullOpts = BitmapFactory.Options().apply { inMutable = true }
            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, fullOpts) ?: return jpegBytes
            val w = bmp.width
            val h = bmp.height
            val rowBuf = IntArray(w)
            for (y in 0 until h) {
                bmp.getPixels(rowBuf, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val c = rowBuf[x]
                    val a = c and -0x1000000
                    val r = lut[(c ushr 16) and 0xFF]
                    val gr = lut[(c ushr 8) and 0xFF]
                    val bl = lut[c and 0xFF]
                    rowBuf[x] = a or (r shl 16) or (gr shl 8) or bl
                }
                bmp.setPixels(rowBuf, 0, w, 0, y, w, 1)
            }

            val out = ByteArrayOutputStream(jpegBytes.size)
            bmp.compress(Bitmap.CompressFormat.JPEG, 98, out)
            bmp.recycle()
            out.toByteArray()
        }.getOrDefault(jpegBytes)
    }

    /**
     * OutputStream limitado para evitar alocar os 37.25 MB de zeros finais que o DngCreator escreve
     * após os 12.42 MB reais do quadro Bayer 2x2 binned (2880x2156) do sensor TetraCell do A50.
     */
    private class BoundedDngOutputStream(initialCapacity: Int, private val maxBytes: Int) : OutputStream() {
        var buffer = ByteArray(initialCapacity.coerceAtMost(maxBytes))
            private set
        var size = 0
            private set

        private fun ensureCapacity(needed: Int) {
            if (needed <= buffer.size) return
            val newCap = maxOf(buffer.size * 2, needed).coerceAtMost(maxBytes)
            buffer = buffer.copyOf(newCap)
        }

        override fun write(b: Int) {
            if (size >= maxBytes) return
            ensureCapacity(size + 1)
            buffer[size++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (size >= maxBytes || len <= 0) return
            val toCopy = minOf(len, maxBytes - size)
            ensureCapacity(size + toCopy)
            System.arraycopy(b, off, buffer, size, toCopy)
            size += toCopy
        }
    }

    private fun tryWritePendingDng() {
        val img = pendingRawImage ?: return
        val res = pendingCaptureResult ?: return
        val chars = currentCharacteristics ?: return
        pendingRawImage = null
        pendingCaptureResult = null

        try {
            val st = _state.value
            val isFront = st.activeLens?.isFront == true
            val origW = img.width
            val origH = img.height
            val rawPlaneBuf = img.planes[0].buffer

            // Detecta se o HAL libexynoscamera3 entregou um quadro TetraCell 2x2 hardware-binned
            // (2880x2156 = 12,418,560 bytes empacotados no primeiro quarto do buffer de 5760x4312)
            val totalFullBytes = origW * origH * 2
            var isBinned2x2 = (origW % 2 == 0 && origH % 2 == 0 && rawPlaneBuf.remaining() >= totalFullBytes)
            if (isBinned2x2) {
                val halfOffset = origW * origH
                val step = ((totalFullBytes - halfOffset) / 64).coerceAtLeast(2) and -2
                var off = halfOffset
                var count = 0
                while (off + 1 < totalFullBytes && count < 64) {
                    val lo = rawPlaneBuf.get(off).toInt() and 0xFF
                    val hi = rawPlaneBuf.get(off + 1).toInt() and 0xFF
                    if ((lo or hi) != 0) {
                        isBinned2x2 = false
                        break
                    }
                    off += step
                    count++
                }
            }

            val validPixelBytes = if (isBinned2x2) (origW / 2) * (origH / 2) * 2 else totalFullBytes
            val maxStreamBytes = validPixelBytes + 262_144 // ~12.68 MB para 2880x2156 + cabeçalho DNG
            val boundedOut = BoundedDngOutputStream(validPixelBytes + 65_536, maxStreamBytes)

            val exifOrientation = if (isFront) {
                ExifInterface.ORIENTATION_ROTATE_270
            } else {
                ExifInterface.ORIENTATION_ROTATE_90
            }

            DngCreator(chars, res).use { dng ->
                dng.setOrientation(exifOrientation)
                dng.writeImage(boundedOut, img)
            }

            val extraBaselineEv = if (st.shootMode == ShootMode.PRO_MANUAL && st.digitalGainBoost > 1.04f) {
                (ln(st.digitalGainBoost.toDouble()) / ln(2.0)).toFloat()
            } else {
                0f
            }

            // Amostra o plano Bayer real para detectar se o HAL já aplicou AWB nos pixels RAW
            val activeW = if (isBinned2x2) origW / 2 else origW
            val activeH = if (isBinned2x2) origH / 2 else origH
            val rowStride = img.planes[0].rowStride
            var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var samples = 0
            val yStep = (activeH / 32).coerceAtLeast(4) and -2
            val xStep = (activeW / 32).coerceAtLeast(4) and -2
            val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                ?: CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
            var y = activeH / 8
            while (y < (activeH * 7) / 8) {
                var x = activeW / 8
                while (x < (activeW * 7) / 8) {
                    val o00 = y * rowStride + x * 2
                    val o01 = y * rowStride + (x + 1) * 2
                    val o10 = (y + 1) * rowStride + x * 2
                    val o11 = (y + 1) * rowStride + (x + 1) * 2
                    if (o11 + 1 < rawPlaneBuf.limit()) {
                        val p00 = ((rawPlaneBuf.get(o00).toInt() and 0xFF) or ((rawPlaneBuf.get(o00 + 1).toInt() and 0xFF) shl 8)) - 64
                        val p01 = ((rawPlaneBuf.get(o01).toInt() and 0xFF) or ((rawPlaneBuf.get(o01 + 1).toInt() and 0xFF) shl 8)) - 64
                        val p10 = ((rawPlaneBuf.get(o10).toInt() and 0xFF) or ((rawPlaneBuf.get(o10 + 1).toInt() and 0xFF) shl 8)) - 64
                        val p11 = ((rawPlaneBuf.get(o11).toInt() and 0xFF) or ((rawPlaneBuf.get(o11 + 1).toInt() and 0xFF) shl 8)) - 64
                        when (cfa) {
                            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> {
                                sumR += p01; sumG += (p00 + p11) * 0.5; sumB += p10
                            }
                            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> {
                                sumR += p10; sumG += (p00 + p11) * 0.5; sumB += p01
                            }
                            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> {
                                sumR += p11; sumG += (p01 + p10) * 0.5; sumB += p00
                            }
                            else -> { // RGGB
                                sumR += p00; sumG += (p01 + p10) * 0.5; sumB += p11
                            }
                        }
                        samples++
                    }
                    x += xStep
                }
                y += yStep
            }
            val pixelsBalanced = if (samples > 16 && sumG > 1.0) {
                val rRatio = sumR / sumG
                val bRatio = sumB / sumG
                rRatio > 0.72 && bRatio > 0.72
            } else {
                true
            }

            val finalSize = DngPatcher.patchSamsungTetraCellDng(
                buf = boundedOut.buffer,
                validLen = boundedOut.size,
                isBinned2x2 = isBinned2x2,
                isFront = isFront,
                extraBaselineEv = extraBaselineEv,
                effectiveIso = if (st.shootMode == ShootMode.PRO_MANUAL) st.effectiveIso else (st.liveIso ?: 0),
                pixelsAlreadyWhiteBalanced = pixelsBalanced
            )

            val name = "A50_${timestamp()}.dng"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/A50ProCam")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(boundedOut.buffer, 0, finalSize)
                }
                showStatus("RAW DNG salvo: DCIM/A50ProCam/$name")
            }
        } catch (e: Exception) {
            showStatus("Erro ao gravar DNG: ${e.message}")
        } finally {
            img.close()
        }
    }

    // patchSamsungTetraCellDng movido para DngPatcher.kt

    private fun computeLuminanceHistogram(image: Image) {
        val plane = image.planes[0]
        val buf = plane.buffer
        val bins = IntArray(32)
        var total = 0
        var clipped = 0
        var sumY = 0L
        val step = 16 // amostragem rapida sem pesar na CPU
        var i = 0
        val limit = buf.remaining()
        while (i < limit) {
            val y = buf.get(i).toInt() and 0xFF
            bins[y shr 3]++
            if (y >= 248) clipped++
            sumY += y
            total++
            i += step
        }
        val maxBin = (bins.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        val normalized = FloatArray(32) { idx -> bins[idx] / maxBin }
        val clipPct = if (total > 0) (clipped * 100f) / total else 0f
        val meanLuma = if (total > 0) (sumY.toFloat() / total.toFloat()) else 115f

        val cur = _state.value
        if (cur.shootMode == ShootMode.PRO_MANUAL && (cur.isIsoAuto || cur.isShutterAuto)) {
            // Fotômetro em malha fechada: se a cena escurecer ou clarear enquanto em PRO + Auto-ISO / Auto-Shutter,
            // adapta suavemente o referenceExposureProduct para manter a luminosidade natural
            val evOffset = cur.evStep * (cur.activeLens?.aeCompStep ?: 0.33f)
            val targetLuma = (112f * 2.0.pow((evOffset * 0.65).toDouble()).toFloat()).coerceIn(42f, 200f)
            if (abs(meanLuma - targetLuma) > 10f) {
                val ratio = (targetLuma / meanLuma.coerceAtLeast(6f)).coerceIn(0.60f, 1.75f)
                val currentDeliveredProduct = cur.effectiveIso.toDouble() * cur.manualShutterNs.toDouble()
                val desiredBaseProduct = (currentDeliveredProduct * (1.0 + 0.38 * (ratio - 1.0))) /
                    2.0.pow(evOffset.toDouble())
                referenceExposureProduct = desiredBaseProduct.coerceIn(
                    40.0 * 60_000.0,
                    12800.0 * 125_000_000.0
                )
                val updated = recomputeProExposure(
                    cur.copy(
                        histogramBins = normalized,
                        highlightClippingPercent = clipPct,
                        meanLuminance = meanLuma
                    )
                )
                val isoChanged = abs(updated.effectiveIso - cur.effectiveIso) >= maxOf(12, (cur.effectiveIso * 0.05f).toInt())
                val shutterChanged = abs(updated.manualShutterNs - cur.manualShutterNs) > (cur.manualShutterNs / 15).coerceAtLeast(50_000L)
                _state.value = updated
                if (isoChanged || shutterChanged) {
                    updateRepeatingRequest()
                }
                return
            }
        }

        _state.update {
            it.copy(
                histogramBins = normalized,
                highlightClippingPercent = clipPct,
                meanLuminance = meanLuma
            )
        }
    }

    // --- Controles da UI ---

    fun setShootMode(mode: ShootMode) {
        if (_state.value.isRecording) return
        val wasVideo = _state.value.shootMode == ShootMode.VIDEO
        val isVideo = mode == ShootMode.VIDEO
        _state.update { cur ->
            if (mode == ShootMode.PRO_MANUAL && cur.shootMode != ShootMode.PRO_MANUAL) {
                // Ao entrar no modo PRO, herda a exposição real do modo AUTO+ e ativa o Auto-ISO por padrão
                // para que mudar a velocidade do obturador compense automaticamente o brilho!
                val startIso = cur.liveIso ?: cur.manualIso
                val startShutter = cur.liveShutterNs ?: cur.manualShutterNs
                if (startIso > 0 && startShutter > 0L) {
                    referenceExposureProduct = startIso.toDouble() * startShutter.toDouble()
                }
                recomputeProExposure(
                    cur.copy(
                        shootMode = mode,
                        manualIso = startIso,
                        effectiveIso = startIso,
                        manualShutterNs = startShutter,
                        isIsoAuto = true,
                        isShutterAuto = false
                    )
                )
            } else {
                cur.copy(shootMode = mode, digitalGainBoost = 1.0f)
            }
        }
        if (wasVideo != isVideo) {
            openCamera(_state.value.activeLens, forceReopen = true)
        } else {
            updateRepeatingRequest()
        }
    }

    fun toggleVideoRecording(hasAudioPermission: Boolean) {
        if (_state.value.isRecording) {
            stopVideoRecordingInternal()
        } else {
            startVideoRecordingInternal(hasAudioPermission)
        }
    }

    private fun startVideoRecordingInternal(hasAudioPermission: Boolean) {
        if (_state.value.isRecording || cameraDevice == null) return
        val rec = VideoRecorder(context, 1080, 1920, hasAudioPermission)
        if (!rec.start()) {
            showStatus("Falha ao iniciar gravador de vídeo")
            return
        }
        val encSurface = rec.inputSurface ?: run {
            rec.stop()
            return
        }
        videoRecorder = rec
        recordingStartMs = System.currentTimeMillis()
        _state.update { it.copy(isRecording = true, recordingDurationMs = 0L) }
        glRenderer.setEncoderSurface(encSurface, rec.width, rec.height, rec.startBootNs) {
            rec.drainVideoEncoder(false)
        }
        bgHandler?.post(durationTicker)
    }

    private fun stopVideoRecordingInternal() {
        glRenderer.clearEncoderSurface()
        val savedName = videoRecorder?.stop()
        videoRecorder = null
        bgHandler?.removeCallbacks(durationTicker)
        _state.update { it.copy(isRecording = false, recordingDurationMs = 0L) }
        if (!savedName.isNullOrEmpty()) {
            showStatus("Vídeo estabilizado: DCIM/A50ProCam/$savedName")
        }
    }

    fun cycleStabilizationMode() {
        val next = when (_state.value.stabilizationMode) {
            StabilizationMode.OFF -> StabilizationMode.STANDARD
            StabilizationMode.STANDARD -> StabilizationMode.STRONG
            StabilizationMode.STRONG -> StabilizationMode.HORIZON_LOCK
            StabilizationMode.HORIZON_LOCK -> StabilizationMode.OFF
        }
        setStabilizationMode(next)
    }

    fun setStabilizationMode(mode: StabilizationMode) {
        val cropPct = ((1f - mode.cropScale) * 100f).roundToInt()
        _state.update { it.copy(stabilizationMode = mode, activeCropPercent = cropPct) }
        syncGlGeometry()
        showStatus("${mode.label} (${if (cropPct == 0) "sem crop" else "-$cropPct% margem"})")
    }

    fun toggleRollingShutter() {
        _state.update { it.copy(rollingShutterCompensation = !it.rollingShutterCompensation) }
        syncGlGeometry()
    }

    fun togglePhotoZeroShake() {
        _state.update { it.copy(photoZeroShakeEnabled = !it.photoZeroShakeEnabled) }
    }

    private fun syncGlGeometry() {
        val st = _state.value
        val lens = st.activeLens ?: return
        glRenderer.updateLensGeometry(
            focalMm = lens.focalLengthMm,
            sensorW = lens.sensorPhysicalWidthMm,
            sensorH = lens.sensorPhysicalHeightMm,
            orientationDeg = lens.sensorOrientationDeg,
            front = lens.isFront,
            zoom = st.zoomRatio,
            mode = st.stabilizationMode,
            rollingShutter = st.rollingShutterCompensation
        )
    }

    fun cycleFlashMode() {
        val next = when (_state.value.flashMode) {
            FlashMode.OFF -> FlashMode.AUTO
            FlashMode.AUTO -> FlashMode.ON
            FlashMode.ON -> FlashMode.TORCH
            FlashMode.TORCH -> FlashMode.OFF
        }
        _state.update { it.copy(flashMode = next) }
        updateRepeatingRequest()
    }

    fun toggleRaw() {
        val lens = _state.value.activeLens
        if (lens?.supportsRaw != true) {
            showStatus("RAW bloqueado no HAL stock (será liberado com o patch libexynoscamera3.so)")
            return
        }
        _state.update { it.copy(rawEnabled = !it.rawEnabled) }
    }

    fun toggleGrid() = _state.update { it.copy(gridEnabled = !it.gridEnabled) }
    fun toggleHorizon() = _state.update { it.copy(horizonEnabled = !it.horizonEnabled) }
    fun toggleHistogram() = _state.update { it.copy(histogramEnabled = !it.histogramEnabled) }

    fun setEvStep(step: Int) {
        _state.update { cur ->
            val next = cur.copy(evStep = step)
            if (next.shootMode == ShootMode.PRO_MANUAL) recomputeProExposure(next) else next
        }
        updateRepeatingRequest()
    }

    fun setManualIso(iso: Int) {
        _state.update { cur ->
            recomputeProExposure(cur.copy(manualIso = iso, isIsoAuto = false))
        }
        updateRepeatingRequest()
    }

    fun setIsoAuto(auto: Boolean) {
        _state.update { cur ->
            recomputeProExposure(
                cur.copy(
                    isIsoAuto = auto,
                    isShutterAuto = if (auto) false else cur.isShutterAuto
                )
            )
        }
        updateRepeatingRequest()
    }

    fun setManualShutterNs(shutterNs: Long) {
        _state.update { cur ->
            recomputeProExposure(cur.copy(manualShutterNs = shutterNs, isShutterAuto = false))
        }
        updateRepeatingRequest()
    }

    fun setShutterAuto(auto: Boolean) {
        _state.update { cur ->
            recomputeProExposure(
                cur.copy(
                    isShutterAuto = auto,
                    isIsoAuto = if (auto) false else cur.isIsoAuto
                )
            )
        }
        updateRepeatingRequest()
    }

    fun setWhiteBalance(wb: WhiteBalanceMode) {
        _state.update { it.copy(whiteBalance = wb) }
        updateRepeatingRequest()
    }

    fun setManualFocus(norm: Float?) {
        _state.update { it.copy(manualFocusNormalized = norm) }
        updateRepeatingRequest()
    }

    fun updateHorizonDegrees(deg: Float) {
        _state.update { it.copy(horizonDegrees = deg) }
    }

    fun clearStatus() = _state.update { it.copy(statusMessage = null) }

    private fun showStatus(msg: String) = _state.update { it.copy(statusMessage = msg) }

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun setZoomRatio(zoom: Float) {
        val maxZ = _state.value.activeLens?.maxZoomRatio ?: 4.0f
        _state.update { it.copy(zoomRatio = zoom.coerceIn(1.0f, maxZ)) }
        syncGlGeometry()
        updateRepeatingRequest()
    }

    fun switchFrontBack() {
        if (_state.value.isRecording) return
        val current = _state.value.activeLens ?: return
        val target = _state.value.lenses.firstOrNull { it.isFront != current.isFront } ?: return
        openCamera(target, forceReopen = true)
    }

    fun cycleAspectRatio() {
        if (_state.value.isRecording || _state.value.shootMode == ShootMode.VIDEO) return
        val next = when (_state.value.aspectRatio) {
            AspectRatioMode.RATIO_4_3 -> AspectRatioMode.RATIO_16_9
            AspectRatioMode.RATIO_16_9 -> AspectRatioMode.RATIO_1_1
            AspectRatioMode.RATIO_1_1 -> AspectRatioMode.RATIO_FULL
            AspectRatioMode.RATIO_FULL -> AspectRatioMode.RATIO_4_3
        }
        _state.update { it.copy(aspectRatio = next) }
        openCamera(_state.value.activeLens, forceReopen = true)
    }

    fun closeCamera() {
        ++sessionGeneration
        val handler = bgHandler
        if (handler != null && Thread.currentThread() != bgThread) {
            handler.post { closeCameraInternal() }
        } else {
            closeCameraInternal()
        }
    }

    private fun closeCameraInternal() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { jpegReader?.close() }
        jpegReader = null
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { yuvReader?.close() }
        yuvReader = null
        pendingRawImage?.close()
        pendingRawImage = null
    }
}
