package br.com.a50os.procam.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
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
import android.view.SurfaceHolder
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
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class Camera2Controller(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null

    private var currentCharacteristics: CameraCharacteristics? = null
    private var pendingRawImage: Image? = null
    private var pendingCaptureResult: TotalCaptureResult? = null
    private var lastHistogramTimeMs = 0L
    @Volatile private var sessionGeneration = 0L
    private var lastSurfaceHolder: SurfaceHolder? = null

    // Produto de exposição de referência (ISO * tempo_ns) medido continuamente pelo AE e refinado pelo fotômetro YUV
    @Volatile private var referenceExposureProduct: Double = 400.0 * 16_666_666.0

    fun startBackground() {
        if (bgThread != null) return
        bgThread = HandlerThread("A50ProCamBg").apply { start() }
        bgHandler = Handler(bgThread!!.looper)
        discoverLenses()
    }

    fun stopBackground() {
        closeCamera()
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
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
                    maxRawSize = maxRaw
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
        holder: SurfaceHolder,
        lens: CameraLensInfo? = _state.value.activeLens,
        forceReopen: Boolean = false
    ) {
        val targetLens = lens ?: _state.value.lenses.firstOrNull() ?: return
        lastSurfaceHolder = holder
        val handler = bgHandler ?: return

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

            val ratioMode = _state.value.aspectRatio
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val allPreviewSizes = map?.getOutputSizes(SurfaceHolder::class.java)?.toList().orEmpty()
            val allJpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()

            val targetRatio = ratioMode.targetSensorRatio
            val previewSize = pickBestSize(allPreviewSizes, targetRatio, maxWidth = 1920)
                ?: Size(1440, 1080)
            val jpegSize = pickBestSize(allJpegSizes, targetRatio, maxWidth = 8000)
                ?: targetLens.maxJpegSize

            previewSurface = holder.surface
            if (previewSurface == null || !previewSurface!!.isValid) return@post

            jpegReader = ImageReader.newInstance(
                jpegSize.width,
                jpegSize.height,
                ImageFormat.JPEG,
                2
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    saveJpegImage(img)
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
        val pSurface = previewSurface ?: return
        val jSurface = jpegReader?.surface ?: return
        val ySurface = yuvReader?.surface ?: return
        val handler = bgHandler ?: return

        val surfaces = mutableListOf(pSurface, jSurface, ySurface)
        rawReader?.surface?.let { surfaces += it }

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
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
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
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val jSurface = jpegReader?.surface ?: return
        val handler = bgHandler ?: return

        _state.update { it.copy(isCapturing = true) }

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

    private fun saveJpegImage(image: Image) {
        try {
            val buffer = image.planes[0].buffer
            var bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            val st = _state.value
            if (st.shootMode == ShootMode.PRO_MANUAL && st.digitalGainBoost > 1.08f) {
                bytes = boostJpegIfUnderexposed(bytes, st.digitalGainBoost)
            }

            val name = "A50_${timestamp()}.jpg"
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
        } finally {
            image.close()
        }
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

            val finalSize = patchSamsungTetraCellDng(
                buf = boundedOut.buffer,
                validLen = boundedOut.size,
                isBinned2x2 = isBinned2x2,
                isFront = isFront,
                extraBaselineEv = extraBaselineEv,
                effectiveIso = if (st.shootMode == ShootMode.PRO_MANUAL) st.effectiveIso else (st.liveIso ?: 0)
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

    /**
     * Corrige o cabeçalho TIFF/DNG gerado pelo DngCreator para o sensor Samsung TetraCell 2x2 binned:
     * - Ajusta ImageWidth/ImageLength (5760x4312 -> 2880x2156 ou 4688x3516 -> 2344x1758)
     * - Consolida StripOffsets/RowsPerStrip/StripByteCounts em 1 strip contíguo de 12.42 MB
     * - Corrige Orientation (6 = 90° CW traseira, 8 = 270° CW frontal)
     * - Corrige BlackLevel óptico real do ADC de 10 bits (64 em vez de 0)
     * - Ajusta DefaultCropOrigin (4, 4), DefaultCropSize (wNew-8, hNew-8), ActiveArea (0, 0, hNew, wNew)
     * - Re-escala a região do GainMap dentro de OpcodeList2 (big-endian) para (hNew, wNew)
     * - Aplica BaselineExposure (+EV) quando o obturador rápido exigiu ganho acima do ISO 1600
     */
    private fun patchSamsungTetraCellDng(
        buf: ByteArray,
        validLen: Int,
        isBinned2x2: Boolean,
        isFront: Boolean,
        extraBaselineEv: Float,
        effectiveIso: Int
    ): Int {
        if (validLen < 64) return validLen
        if (buf[0] != 'I'.code.toByte() || buf[1] != 'I'.code.toByte()) return validLen

        val bb = ByteBuffer.wrap(buf, 0, validLen).order(ByteOrder.LITTLE_ENDIAN)
        if ((bb.getShort(2).toInt() and 0xFFFF) != 42) return validLen

        val ifd0Off = bb.getInt(4)
        if (ifd0Off <= 0 || ifd0Off + 2 >= validLen) return validLen
        val numEntries = bb.getShort(ifd0Off).toInt() and 0xFFFF
        if (ifd0Off + 2 + numEntries * 12 > validLen) return validLen

        var origW = 0
        var origH = 0
        var firstStripOff = 0

        for (i in 0 until numEntries) {
            val eOff = ifd0Off + 2 + i * 12
            val tag = bb.getShort(eOff).toInt() and 0xFFFF
            val count = bb.getInt(eOff + 4)
            val valOff = bb.getInt(eOff + 8)
            when (tag) {
                256 -> origW = valOff
                257 -> origH = valOff
                273 -> {
                    firstStripOff = if (count == 1) {
                        valOff
                    } else if (valOff > 0 && valOff + 4 <= validLen) {
                        bb.getInt(valOff)
                    } else {
                        0
                    }
                }
            }
        }

        if (origW <= 0 || origH <= 0 || firstStripOff <= 0) return validLen

        val wNew = if (isBinned2x2) origW / 2 else origW
        val hNew = if (isBinned2x2) origH / 2 else origH
        val rawByteSize = wNew * hNew * 2
        val orientShort = (if (isFront) 8 else 6).toShort()

        for (i in 0 until numEntries) {
            val eOff = ifd0Off + 2 + i * 12
            val tag = bb.getShort(eOff).toInt() and 0xFFFF
            val type = bb.getShort(eOff + 2).toInt() and 0xFFFF
            val count = bb.getInt(eOff + 4)
            val valOff = bb.getInt(eOff + 8)

            when (tag) {
                256 -> bb.putInt(eOff + 8, wNew) // ImageWidth
                257 -> bb.putInt(eOff + 8, hNew) // ImageLength
                273 -> { // StripOffsets -> 1 único strip contíguo
                    bb.putInt(eOff + 4, 1)
                    bb.putInt(eOff + 8, firstStripOff)
                }
                274 -> { // Orientation
                    bb.putShort(eOff + 8, orientShort)
                }
                278 -> { // RowsPerStrip
                    bb.putInt(eOff + 4, 1)
                    bb.putInt(eOff + 8, hNew)
                }
                279 -> { // StripByteCounts
                    bb.putInt(eOff + 4, 1)
                    bb.putInt(eOff + 8, rawByteSize)
                }
                34855 -> { // ISOSpeedRatings
                    if (effectiveIso > 0 && type == 3 && count == 1) {
                        bb.putShort(eOff + 8, effectiveIso.coerceIn(40, 65535).toShort())
                    }
                }
                50714 -> { // BlackLevel (4 RATIONALs) -> corrige 0 para pedestal óptico 64 do ADC 10-bit
                    if (type == 5 && count >= 4 && valOff > 0 && valOff + 32 <= validLen) {
                        if (bb.getInt(valOff) == 0) {
                            for (k in 0 until 4) {
                                bb.putInt(valOff + k * 8, 64)
                                bb.putInt(valOff + k * 8 + 4, 1)
                            }
                        }
                    }
                }
                50719 -> { // DefaultCropOrigin
                    if (type == 4 && count == 2 && valOff > 0 && valOff + 8 <= validLen) {
                        bb.putInt(valOff, 4)
                        bb.putInt(valOff + 4, 4)
                    }
                }
                50720 -> { // DefaultCropSize
                    if (type == 4 && count == 2 && valOff > 0 && valOff + 8 <= validLen) {
                        bb.putInt(valOff, (wNew - 8).coerceAtLeast(1))
                        bb.putInt(valOff + 4, (hNew - 8).coerceAtLeast(1))
                    }
                }
                50730 -> { // BaselineExposure (SRATIONAL)
                    if (type == 10 && count == 1 && valOff > 0 && valOff + 8 <= validLen && extraBaselineEv > 0.04f) {
                        val curNum = bb.getInt(valOff)
                        val curDen = bb.getInt(valOff + 4).let { if (it == 0) 100 else it }
                        val curEv = curNum.toFloat() / curDen.toFloat()
                        val newEv = (curEv + extraBaselineEv).coerceIn(-4.0f, 6.0f)
                        bb.putInt(valOff, (newEv * 100f).roundToInt())
                        bb.putInt(valOff + 4, 100)
                    }
                }
                50829 -> { // ActiveArea (top, left, bottom, right)
                    if (type == 4 && count == 4 && valOff > 0 && valOff + 16 <= validLen) {
                        bb.putInt(valOff, 0)
                        bb.putInt(valOff + 4, 0)
                        bb.putInt(valOff + 8, hNew)
                        bb.putInt(valOff + 12, wNew)
                    }
                }
                51009 -> { // OpcodeList2 (Big-Endian) -> corrige limites (origH, origW) do GainMap para (hNew, wNew)
                    if (isBinned2x2 && count >= 16 && valOff > 0 && valOff + count <= validLen) {
                        val be = ByteBuffer.wrap(buf, valOff, count).order(ByteOrder.BIG_ENDIAN)
                        for (pos in 0..(count - 8)) {
                            if (be.getInt(pos) == origH && be.getInt(pos + 4) == origW) {
                                be.putInt(pos, hNew)
                                be.putInt(pos + 4, wNew)
                            }
                        }
                    }
                }
            }
        }

        return minOf(validLen, firstStripOff + rawByteSize)
    }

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
        updateRepeatingRequest()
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
        updateRepeatingRequest()
    }

    fun switchFrontBack() {
        val current = _state.value.activeLens ?: return
        val target = _state.value.lenses.firstOrNull { it.isFront != current.isFront } ?: return
        lastSurfaceHolder?.let { holder ->
            openCamera(holder, target, forceReopen = true)
        }
    }

    fun cycleAspectRatio() {
        val next = when (_state.value.aspectRatio) {
            AspectRatioMode.RATIO_4_3 -> AspectRatioMode.RATIO_16_9
            AspectRatioMode.RATIO_16_9 -> AspectRatioMode.RATIO_1_1
            AspectRatioMode.RATIO_1_1 -> AspectRatioMode.RATIO_FULL
            AspectRatioMode.RATIO_FULL -> AspectRatioMode.RATIO_4_3
        }
        _state.update { it.copy(aspectRatio = next) }
        lastSurfaceHolder?.let { holder ->
            openCamera(holder, _state.value.activeLens, forceReopen = true)
        }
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
        previewSurface = null
        pendingRawImage?.close()
        pendingRawImage = null
    }
}
