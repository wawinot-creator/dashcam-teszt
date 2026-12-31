package hu.dashcam.app

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import kotlin.math.abs
import kotlin.math.roundToInt

/** A választott kamera és a hozzá illő méretek. */
class CamConfig(
    val id: String,
    val videoSize: Size,
    val mime: String,
    val previewSize: Size,
    val yuvSize: Size?,
    val isoMin: Int,
    val isoMax: Int,
    val expMinNs: Long,
    val expMaxNs: Long,
    val afModes: IntArray,
    val fpsRange30: Range<Int>?,
    val evStepsPerEv: Int,
    val evRange: Range<Int>?,
    val ois: Boolean,
    val back: Int,
    /** Legközelebbi élesség dioptriában (0 = fix fókuszú kamera). */
    val minFocusDiopter: Float,
    val nrHq: Boolean,
    /** Digitális zoom: legnagyobb arány, és a teljes képterület (régi Androidhoz). */
    val zoomMax: Float,
    val activeArray: android.graphics.Rect?,
    /** Saját tónusgörbe megadható (TONEMAP_MODE_CONTRAST_CURVE), és legfeljebb hány ponttal. */
    val toneCurve: Boolean = false,
    val toneMaxPts: Int = 0,
) {
    val codecName get() = if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "H.265" else "H.264"

    companion object {
        /** [which]: hányadik hátsó kamera (0 = fő); [maxWidth]: legnagyobb videószélesség. */
        fun pick(ctx: Context, which: Int = 0, maxWidth: Int = 3840): CamConfig {
            val cm = ctx.getSystemService(CameraManager::class.java)
            val backs = cm.cameraIdList.filter {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            val id = backs.getOrNull(which) ?: backs.firstOrNull() ?: throw IllegalStateException("nincs hátsó kamera")
            val ch = cm.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("nincs stream-konfiguráció")

            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
            fun supports(mime: String, s: Size) = encoders.any { ci ->
                ci.supportedTypes.any { it.equals(mime, true) } &&
                    try { ci.getCapabilitiesForType(mime).videoCapabilities.isSizeSupported(s.width, s.height) } catch (_: Throwable) { false }
            }
            fun fps(s: Size): Double = try {
                val d = map.getOutputMinFrameDuration(MediaRecorder::class.java, s)
                if (d > 0) 1e9 / d else 30.0
            } catch (_: Throwable) { 30.0 }

            var video: Size? = null
            var mime = MediaFormat.MIMETYPE_VIDEO_HEVC
            // 16:9 méretek előre (a négyzetes 3024x3024 vagy a 4:3 1920x1440 felülről-alulról levágja az utat),
            // azon belül a legnagyobb. Ha nincs 16:9, bármilyen méret jöhet.
            // Széles (legalább 16:9) méretek előre; a négyzetes/4:3 levágná az út két oldalát.
            fun is169(s: Size) = s.width.toDouble() / s.height > 1.7
            val all = map.getOutputSizes(MediaRecorder::class.java)
                .sortedWith(compareByDescending<Size> { is169(it) }.thenByDescending { it.width.toLong() * it.height })
            for (s in all) {
                if (s.width > maxWidth || fps(s) < 29.5) continue
                if (supports(MediaFormat.MIMETYPE_VIDEO_HEVC, s)) { video = s; mime = MediaFormat.MIMETYPE_VIDEO_HEVC; break }
                if (supports(MediaFormat.MIMETYPE_VIDEO_AVC, s)) { video = s; mime = MediaFormat.MIMETYPE_VIDEO_AVC; break }
            }
            if (video == null) throw IllegalStateException("nincs rögzíthető videóméret")
            val aspect = video.width.toDouble() / video.height

            val prevs = map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val preview = prevs.filter { abs(it.width.toDouble() / it.height - aspect) < 0.03 && it.width <= 1920 }
                .maxByOrNull { it.width.toLong() * it.height }
                ?: prevs.filter { it.width <= 1280 }.maxByOrNull { it.width.toLong() * it.height }
                ?: video

            val yuvs = map.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
            val yuv = yuvs.filter { it.width >= 320 && abs(it.width.toDouble() / it.height - aspect) < 0.1 }
                .minByOrNull { it.width.toLong() * it.height }
                ?: yuvs.filter { it.width >= 320 }.minByOrNull { it.width.toLong() * it.height }

            val iso = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exp = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            val step = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)

            return CamConfig(
                id = id,
                videoSize = video,
                mime = mime,
                previewSize = preview,
                yuvSize = yuv,
                isoMin = iso?.lower ?: 50,
                isoMax = iso?.upper ?: 3200,
                expMinNs = exp?.lower ?: 100_000L,
                expMaxNs = exp?.upper ?: 33_000_000L,
                afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0),
                fpsRange30 = ranges.firstOrNull { it.lower == 30 && it.upper == 30 },
                evStepsPerEv = step?.let { (1.0 / it.toDouble()).roundToInt() } ?: 0,
                evRange = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
                ois = (ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)).contains(1),
                back = backs.indexOf(id),
                minFocusDiopter = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                zoomMax = (if (android.os.Build.VERSION.SDK_INT >= 30) ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper else null)
                    ?: ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f,
                activeArray = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                nrHq = (ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0))
                    .contains(CameraCharacteristics.NOISE_REDUCTION_MODE_HIGH_QUALITY),
                toneCurve = (ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0))
                    .contains(CameraCharacteristics.TONEMAP_MODE_CONTRAST_CURVE),
                toneMaxPts = ch.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0,
            )
        }
    }
}
