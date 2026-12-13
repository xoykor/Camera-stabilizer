package br.com.a50os.procam.camera

import android.util.Range
import android.util.Size

enum class ShootMode(val label: String) {
    AUTO_SMART("AUTO+"),
    PRO_MANUAL("PRO")
}

enum class AspectRatioMode(val label: String, val targetSensorRatio: Float, val portraitBoxRatio: Float?) {
    RATIO_4_3("4:3", 4f / 3f, 3f / 4f),
    RATIO_16_9("16:9", 16f / 9f, 9f / 16f),
    RATIO_1_1("1:1", 1f, 1f),
    RATIO_FULL("Full", 19.5f / 9f, null)
}

enum class FlashMode(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ON("On"),
    TORCH("Tocha")
}

enum class WhiteBalanceMode(val label: String, val awbValue: Int) {
    AUTO("Auto", 1),
    DAYLIGHT("Sol", 5),
    CLOUDY("Nublado", 6),
    INCANDESCENT("Tungst.", 2),
    FLUORESCENT("Fluor.", 3)
}

data class CameraLensInfo(
    val cameraId: String,
    val label: String,
    val isFront: Boolean,
    val focalLengthMm: Float,
    val hardwareLevelName: String,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean,
    val isoRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val aeCompRange: Range<Int>,
    val aeCompStep: Float,
    val minFocusDistance: Float,
    val maxZoomRatio: Float,
    val maxJpegSize: Size,
    val maxRawSize: Size?
)

data class CameraUiState(
    val lenses: List<CameraLensInfo> = emptyList(),
    val activeLens: CameraLensInfo? = null,
    val aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3,
    val previewSize: Size = Size(1440, 1080),
    val zoomRatio: Float = 1.0f,
    val shootMode: ShootMode = ShootMode.AUTO_SMART,
    val flashMode: FlashMode = FlashMode.OFF,
    val rawEnabled: Boolean = false,
    val gridEnabled: Boolean = true,
    val horizonEnabled: Boolean = true,
    val histogramEnabled: Boolean = true,
    val evStep: Int = 0,
    val manualIso: Int = 200,
    val manualShutterNs: Long = 10_000_000L, // 1/100s
    val isIsoAuto: Boolean = true,
    val isShutterAuto: Boolean = false,
    val effectiveIso: Int = 200,
    val digitalGainBoost: Float = 1.0f,
    val meanLuminance: Float = 115f,
    val whiteBalance: WhiteBalanceMode = WhiteBalanceMode.AUTO,
    val manualFocusNormalized: Float? = null, // null = AF continuo
    val liveIso: Int? = null,
    val liveShutterNs: Long? = null,
    val histogramBins: FloatArray = FloatArray(32),
    val highlightClippingPercent: Float = 0f,
    val horizonDegrees: Float = 0f,
    val isCapturing: Boolean = false,
    val statusMessage: String? = null
) {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}
