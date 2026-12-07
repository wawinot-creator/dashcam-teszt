package hu.dashcam.teszt

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** Saját hiba, amelynek a szövege közvetlenül a naplóba kerül. */
class TestError(msg: String) : Exception(msg)

class MainActivity : Activity() {

    // ---------------------------------------------------------------- adatszerkezetek

    private enum class Kind { LISTED, HIDDEN, PHYSICAL }

    /** Egy megtalált kamera. PHYSICAL esetén [parent] a logikai kamera ID-ja. */
    private class Cam(val id: String, val ch: CameraCharacteristics, val kind: Kind, val parent: String?)

    /** Egy rögzítendő videó-stream. */
    private class Spec(
        val physicalId: String?, val size: Size, val fps: Int, val mime: String, val tag: String,
        val useCodec: Boolean = false, val cbr: Boolean = false, val bitrate: Int? = null,
        val hlg10: Boolean = false,
    )

    /** Egy megnyitandó kamera a hozzá tartozó streamekkel. */
    private class DevicePlan(val cameraId: String, val ch: CameraCharacteristics, val specs: List<Spec>)

    /** Egy futó felvétel. */
    private class ActiveStream(val spec: Spec, val uri: Uri, val pfd: ParcelFileDescriptor, val fileName: String) {
        lateinit var rec: Rec
        var bitrate = 0
        var prepared = false
        var started = false
        var stopped = false
        @Volatile var error: String? = null
    }

    private class Attempt(val label: String, val plans: (force1080: Boolean) -> List<DevicePlan>?)

    // ---------------------------------------------------------------- állapot

    private val scope = MainScope()
    private lateinit var camThread: HandlerThread
    private lateinit var camHandler: Handler
    private lateinit var camExecutor: Executor
    private lateinit var cm: CameraManager

    private lateinit var out: TextView
    private lateinit var scroll: ScrollView
    private val lockableButtons = mutableListOf<Button>()
    private val log = StringBuilder()
    private var busy = false

    private val encoders: List<MediaCodecInfo> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
    }

    // ---------------------------------------------------------------- életciklus

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        camThread = HandlerThread("kamera").also { it.start() }
        camHandler = Handler(camThread.looper)
        camExecutor = Executor { camHandler.post(it) }
        cm = getSystemService(CameraManager::class.java)
        buildUi()
        if (hasCamPermission()) runInfo() else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAM)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAM) return
        if (hasCamPermission()) runInfo()
        else say("Kamera-engedély nélkül a teszt nem működik. Beállítások → Alkalmazások → Dashcam teszt → Engedélyek → Kamera → Engedélyezés.")
    }

    override fun onDestroy() {
        scope.cancel()
        camThread.quitSafely()
        super.onDestroy()
    }

    private fun hasCamPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- felület

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        fun row(vararg items: Triple<String, Boolean, () -> Unit>) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, lockable, action) in items) {
                val b = Button(this).apply {
                    text = label
                    isAllCaps = false
                    setOnClickListener { action() }
                }
                if (lockable) lockableButtons += b
                r.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            root.addView(r)
        }
        row(
            Triple("Kamerainfó", true) { runInfo() },
            Triple("Másolás", false) { copyAll() },
        )
        row(
            Triple("Tesztfelvétel (10 mp)", true) { runSingleTest() },
            Triple("Két kamera egyszerre", true) { runDualTest() },
        )
        row(Triple("Expozíció- és minőségteszt (fő kamera)", true) { runExposureTest() })
        row(Triple("Stabilizálás / 4K / 60 fps / HDR teszt", true) { runStabTest() })
        out = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        scroll = ScrollView(this).apply { addView(out) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun say(s: String = "") {
        log.append(s).append('\n')
        out.text = log
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyAll() {
        val cb = getSystemService(ClipboardManager::class.java)
        cb.setPrimaryClip(ClipData.newPlainText("Dashcam teszt", log.toString()))
        Toast.makeText(this, "Vágólapra másolva (${log.length} karakter)", Toast.LENGTH_SHORT).show()
    }

    private fun runTask(block: suspend () -> Unit) {
        if (!hasCamPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAM)
            return
        }
        if (busy) return
        busy = true
        lockableButtons.forEach { it.isEnabled = false }
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                say("VÁRATLAN HIBA: ${errText(e)}")
            } finally {
                busy = false
                lockableButtons.forEach { it.isEnabled = true }
            }
        }
    }

    // ---------------------------------------------------------------- kamerák felderítése

    private fun <T> CameraCharacteristics.g(key: CameraCharacteristics.Key<T>): T? =
        try { get(key) } catch (e: Throwable) { null }

    private fun discover(): List<Cam> {
        val res = mutableListOf<Cam>()
        for (id in cm.cameraIdList) {
            try { res += Cam(id, cm.getCameraCharacteristics(id), Kind.LISTED, null) } catch (_: Throwable) {}
        }
        for (c in res.toList()) {
            for (pid in c.ch.physicalCameraIds) {
                try { res += Cam(pid, cm.getCameraCharacteristics(pid), Kind.PHYSICAL, c.id) } catch (_: Throwable) {}
            }
        }
        // Néhány gyártó (pl. Samsung) nem listázza az összes kamerát, de ID alapján lekérdezhetők.
        for (i in 0..127) {
            val id = i.toString()
            if (res.any { it.id == id }) continue
            try { res += Cam(id, cm.getCameraCharacteristics(id), Kind.HIDDEN, null) } catch (_: Throwable) {}
        }
        return res
    }

    private fun facingOf(c: Cam, all: List<Cam>): Int? =
        c.ch.g(CameraCharacteristics.LENS_FACING)
            ?: c.parent?.let { p -> all.firstOrNull { it.id == p && it.kind == Kind.LISTED }?.ch?.g(CameraCharacteristics.LENS_FACING) }

    private fun isBack(c: Cam, all: List<Cam>) = facingOf(c, all) == CameraCharacteristics.LENS_FACING_BACK

    // ---------------------------------------------------------------- 1–2. Kamerainfó

    private fun runInfo() = runTask {
        say("Kamerák lekérdezése…")
        val text = withContext(Dispatchers.IO) { buildInfo() }
        say(text)
    }

    private fun buildInfo(): String {
        val sb = StringBuilder()
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Throwable) { "?" }
        sb.appendLine("=== DASHCAM KAMERATESZT v$version ===")
        sb.appendLine("Készülék: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Build: ${Build.DISPLAY}")
        sb.appendLine("Idő: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")

        val cams = discover()
        sb.appendLine()
        sb.appendLine("--- KAMERÁK ÁTTEKINTÉS ---")
        sb.appendLine("Listázott ID-k: ${cams.filter { it.kind == Kind.LISTED }.joinToString { "${it.id} (${facingName(facingOf(it, cams))})" }}")
        val hidden = cams.filter { it.kind == Kind.HIDDEN }
        sb.appendLine("Rejtett, de lekérdezhető ID-k: ${if (hidden.isEmpty()) "nincs" else hidden.joinToString { "${it.id} (${facingName(facingOf(it, cams))})" }}")
        for (c in cams.filter { it.kind == Kind.LISTED && it.ch.physicalCameraIds.isNotEmpty() }) {
            sb.appendLine("Logikai kamera ${c.id} fizikai kamerái: ${c.ch.physicalCameraIds.joinToString()}")
        }

        for (c in cams) {
            if (c.kind == Kind.PHYSICAL && cams.any { it.kind != Kind.PHYSICAL && it.id == c.id }) {
                sb.appendLine()
                sb.appendLine("### Kamera ${c.id} – fizikai kamera (logikai: ${c.parent}); részletek fent/lent a ${c.id} ID-nál")
                continue
            }
            describeCamera(c, cams, sb)
        }

        describeEncoders(sb)
        describeConcurrency(cams, sb)
        describeDevice(sb)
        sb.appendLine()
        sb.appendLine("Videók helye a teszt után: Galéria / Movies/DashcamTeszt mappa.")
        return sb.toString()
    }

    private fun describeCamera(c: Cam, all: List<Cam>, sb: StringBuilder) {
        val ch = c.ch
        sb.appendLine()
        val kindText = when (c.kind) {
            Kind.LISTED -> "listázott"
            Kind.HIDDEN -> "REJTETT (nem listázott)"
            Kind.PHYSICAL -> "fizikai kamera (logikai: ${c.parent})"
        }
        sb.appendLine("### Kamera ${c.id} – $kindText")
        sb.appendLine("  Irány: ${facingName(facingOf(c, all))}   Hardverszint: ${hwLevelName(ch.g(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))}   Szenzor-elforgatás: ${ch.g(CameraCharacteristics.SENSOR_ORIENTATION)}°")

        val focal = ch.g(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val phys = ch.g(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val px = ch.g(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val apert = ch.g(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        if (focal != null && focal.isNotEmpty()) {
            val f = focal[0]
            val extra = if (phys != null && f > 0) {
                val eq = f * 43.27 / hypot(phys.width.toDouble(), phys.height.toDouble())
                val hfov = Math.toDegrees(2 * atan(phys.width / (2.0 * f)))
                ", ≈ ${eq.roundToInt()} mm egyenérték, vízszintes látószög ≈ ${hfov.roundToInt()}°"
            } else ""
            sb.appendLine("  Gyújtótáv: ${focal.joinToString { fmt("%.2f", it) }} mm$extra")
        }
        if (apert != null && apert.isNotEmpty()) sb.appendLine("  Rekesz: ${apert.joinToString { "f/" + fmt("%.1f", it) }}")
        if (phys != null || px != null) {
            val mp = if (px != null) fmt("%.1f", px.width * px.height / 1e6) else "?"
            sb.appendLine("  Szenzor: ${if (phys != null) fmt("%.2f x %.2f mm", phys.width, phys.height) else "?"}, ${px?.width ?: "?"} x ${px?.height ?: "?"} px ($mp MP)")
        }

        val caps = ch.g(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        sb.appendLine("  Képességek: ${caps.joinToString { capName(it) }}")
        if (c.ch.physicalCameraIds.isNotEmpty()) sb.appendLine("  LOGIKAI kamera, fizikai részei: ${c.ch.physicalCameraIds.joinToString()}")

        // Kézi expozíció
        val manual = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val exp = ch.g(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = ch.g(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val maxAnalog = ch.g(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
        val maxFrame = ch.g(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
        sb.appendLine("  Kézi expozíció (MANUAL_SENSOR): ${if (manual) "IGEN" else "NEM"}")
        sb.appendLine("    Záridő: ${if (exp != null) "${fmtExp(exp.lower)} – ${fmtExp(exp.upper)}" else "nincs adat"}")
        sb.appendLine("    ISO: ${if (iso != null) "${iso.lower} – ${iso.upper}" else "nincs adat"}${if (maxAnalog != null) " (analóg max: $maxAnalog)" else ""}")
        if (maxFrame != null) sb.appendLine("    Leghosszabb képkocka-idő: ${fmtExp(maxFrame)}")
        val aeComp = ch.g(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val aeStep = ch.g(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        if (aeComp != null && aeStep != null) sb.appendLine("    Expozíció-korrekció: ${aeComp.lower}…${aeComp.upper} lépés × $aeStep EV")

        // Stabilizálás
        val vstab = ch.g(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val ois = ch.g(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        sb.appendLine("  Stabilizálás: elektronikus (EIS) módok: ${vstab.joinToString { vstabName(it) }.ifEmpty { "nincs adat" }}; optikai (OIS): ${if (ois.contains(1)) "VAN" else "NINCS"}")

        // Fókusz
        val af = ch.g(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val minFocus = ch.g(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        sb.appendLine("  Autofókusz módok: ${af.joinToString { afName(it) }.ifEmpty { "nincs" }}${if (minFocus == 0f) " (fix fókusz)" else ""}")

        // Képfeldolgozás (zajszűrés, élesítés, tónus, jelenetek, zoom)
        sb.appendLine("  Zajszűrés módok: ${(ch.g(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)).joinToString { nrName(it) }}")
        sb.appendLine("  Élesítés módok: ${(ch.g(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)).joinToString { edgeName(it) }}")
        sb.appendLine("  Tónusgörbe módok: ${(ch.g(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)).joinToString { tmName(it) }}")
        sb.appendLine("  Jelenet módok: ${(ch.g(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: IntArray(0)).joinToString { sceneName(it) }}")
        sb.appendLine("  Torzításkorrekció: ${(ch.g(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)).joinToString { listOf("KI", "GYORS", "MINŐSÉGI").getOrElse(it) { "#$it" } }.ifEmpty { "nincs" }}")
        if (Build.VERSION.SDK_INT >= 30) {
            ch.g(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { sb.appendLine("  Zoom-arány: ${fmt("%.2f", it.lower)}× – ${fmt("%.1f", it.upper)}× (lencseváltással)") }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val uc = ch.g(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)
            if (uc != null) sb.appendLine("  Stream-felhasználások: ${uc.joinToString { useCaseName(it) }}")
        }
        val sessKeys = try { ch.availableSessionKeys?.map { it.name } } catch (_: Throwable) { null }
        if (!sessKeys.isNullOrEmpty()) sb.appendLine("  Munkamenet-kulcsok: ${sessKeys.joinToString()}")
        val vendor = try { ch.keys.map { it.name }.filter { !it.startsWith("android.") } } catch (_: Throwable) { emptyList() }
        if (vendor.isNotEmpty()) sb.appendLine("  Gyártói kulcsok (${vendor.size} db): ${vendor.filter { k -> listOf("hdr", "stab", "night", "vdis", "super", "fps", "video").any { k.contains(it, true) } }.joinToString().ifEmpty { "(nincs releváns)" }}")

        // FPS tartományok
        val fpsRanges = ch.g(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        if (fpsRanges != null) sb.appendLine("  FPS tartományok (AE): ${fpsRanges.joinToString { "${it.lower}-${it.upper}" }}")

        // 10 bit / HDR
        if (Build.VERSION.SDK_INT >= 33) {
            val dr = ch.g(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            if (dr != null) sb.appendLine("  Dinamikatartomány-profilok (10 bit/HDR): ${dr.supportedProfiles.joinToString { drName(it) }}")
        }

        // Videóméretek
        val map = ch.g(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            sb.appendLine("  Videóméretek: nincs adat (nincs stream-konfiguráció)")
        } else {
            val sizes = videoSizes(map)
            sb.appendLine("  Videóméretek (MediaRecorder) – max fps – kódoló:")
            if (sizes.isEmpty()) sb.appendLine("    nincs")
            for (s in sizes) {
                val mf = maxFps(map, s)
                val hevc = codecSupports(MediaFormat.MIMETYPE_VIDEO_HEVC, s)
                val avc = codecSupports(MediaFormat.MIMETYPE_VIDEO_AVC, s)
                sb.appendLine("    ${"${s.width}x${s.height}".padEnd(10)} ${aspect(s).padEnd(6)} ${"max ${mf ?: "?"} fps".padEnd(11)} H.265:${if (hevc) "igen" else "nem "} H.264:${if (avc) "igen" else "nem"}")
            }
            val extra = privateSizes(map).filter { p -> sizes.none { it == p } }
            if (extra.isNotEmpty()) {
                sb.appendLine("  További méretek csak MediaCodec-kel (nem MediaRecorder-rel):")
                for (s in extra) {
                    val hevc = codecSupports(MediaFormat.MIMETYPE_VIDEO_HEVC, s)
                    sb.appendLine("    ${"${s.width}x${s.height}".padEnd(10)} ${aspect(s).padEnd(6)} ${"max ${privMaxFps(map, s) ?: "?"} fps".padEnd(11)} H.265:${if (hevc) "igen" else "nem"}")
                }
            }
            val hs = try { map.highSpeedVideoSizes } catch (_: Throwable) { emptyArray() }
            if (hs.isNotEmpty()) {
                sb.appendLine("  Lassított (high-speed) videó: " + hs.joinToString { s ->
                    val r = try { map.getHighSpeedVideoFpsRangesFor(s).maxOf { it.upper } } catch (_: Throwable) { 0 }
                    "${s.width}x${s.height}@$r"
                })
            }
        }

        // Gyári videóprofilok (a gyári kamera-app ajánlott beállításai)
        val intId = c.id.toIntOrNull()
        if (c.kind == Kind.LISTED && intId != null) {
            val qs = listOf(
                CamcorderProfile.QUALITY_8KUHD to "8K",
                CamcorderProfile.QUALITY_2160P to "2160p",
                CamcorderProfile.QUALITY_1080P to "1080p",
                CamcorderProfile.QUALITY_720P to "720p",
            )
            val lines = mutableListOf<String>()
            for ((q, n) in qs) {
                try {
                    if (!CamcorderProfile.hasProfile(intId, q)) continue
                    if (Build.VERSION.SDK_INT >= 31) {
                        val ep = CamcorderProfile.getAll(c.id, q) ?: continue
                        for (vp in ep.videoProfiles) {
                            if (vp == null) continue
                            lines += "    $n: ${encName(vp.codec)} ${vp.width}x${vp.height} ${vp.frameRate} fps ${fmt("%.1f", vp.bitrate / 1e6)} Mbps"
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val p = CamcorderProfile.get(intId, q)
                        lines += "    $n: ${encName(p.videoCodec)} ${p.videoFrameWidth}x${p.videoFrameHeight} ${p.videoFrameRate} fps ${fmt("%.1f", p.videoBitRate / 1e6)} Mbps"
                    }
                } catch (_: Throwable) {}
            }
            if (lines.isNotEmpty()) {
                sb.appendLine("  Gyári videóprofilok (CamcorderProfile):")
                lines.forEach { sb.appendLine(it) }
            }
        }
    }

    private fun describeEncoders(sb: StringBuilder) {
        sb.appendLine()
        sb.appendLine("--- VIDEÓKÓDOLÓK ---")
        val checks = listOf(Triple(3840, 2160, 30), Triple(3840, 2160, 60), Triple(1920, 1080, 30), Triple(1920, 1080, 60), Triple(4000, 3000, 30))
        for ((mime, label) in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC to "H.265 / HEVC", MediaFormat.MIMETYPE_VIDEO_AVC to "H.264 / AVC")) {
            val list = encodersFor(mime)
            val hwCount = list.count { isHw(it) }
            sb.appendLine("$label: ${if (list.isEmpty()) "NINCS kódoló" else "${list.size} kódoló, ebből hardveres: $hwCount"}")
            for (ci in list) {
                try {
                    val caps = ci.getCapabilitiesForType(mime)
                    val vc = caps.videoCapabilities
                    sb.appendLine("  ${ci.name} [${if (isHw(ci)) "HW" else "SW"}] max ${vc.supportedWidths.upper}x${vc.supportedHeights.upper}, bitráta max ${fmt("%.0f", vc.bitrateRange.upper / 1e6)} Mbps")
                    val profiles = caps.profileLevels.map { it.profile }.distinct()
                    if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) sb.appendLine("    Profilok: ${profiles.joinToString { hevcProfileName(it) }}")
                    val ec = caps.encoderCapabilities
                    sb.appendLine("    Bitráta-módok: " + listOf(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR to "CBR",
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR to "VBR",
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ to "CQ",
                    ).filter { ec.isBitrateModeSupported(it.first) }.joinToString { it.second })
                    sb.appendLine("    " + checks.joinToString("  ") { (w, h, f) ->
                        "${w}x$h@$f:${if (vc.areSizeAndRateSupported(w, h, f.toDouble())) "igen" else "nem"}"
                    })
                } catch (e: Throwable) {
                    sb.appendLine("  ${ci.name}: hiba a lekérdezéskor (${e.javaClass.simpleName})")
                }
            }
        }
        val hevcHw = encodersFor(MediaFormat.MIMETYPE_VIDEO_HEVC).any { isHw(it) }
        sb.appendLine("=> Hardveres H.265 kódolás: ${if (hevcHw) "VAN" else "NINCS"}")
    }

    private fun describeConcurrency(cams: List<Cam>, sb: StringBuilder) {
        sb.appendLine()
        sb.appendLine("--- KÉT KAMERA EGYSZERRE (elméleti adatok) ---")
        if (Build.VERSION.SDK_INT >= 30) {
            val sets = try { cm.concurrentCameraIds } catch (_: Throwable) { emptySet() }
            if (sets.isEmpty()) {
                sb.appendLine("Hivatalos egyidejű kamera-párok (getConcurrentCameraIds): nincs")
            } else {
                sb.appendLine("Hivatalos egyidejű kamera-párok (getConcurrentCameraIds):")
                for (s in sets) {
                    val desc = s.joinToString { id -> "$id (${facingName(cams.firstOrNull { it.id == id }?.let { facingOf(it, cams) })})" }
                    val backs = s.count { id -> cams.firstOrNull { it.id == id }?.let { isBack(it, cams) } == true }
                    sb.appendLine("  { $desc }${if (backs >= 2) "  <- KÉT HÁTSÓ" else ""}")
                }
            }
        }
        val logical = cams.filter { it.kind == Kind.LISTED && isBack(it, cams) && it.ch.physicalCameraIds.size >= 2 }
        if (logical.isEmpty()) {
            sb.appendLine("Hátsó logikai multi-kamera: nincs (két hátsó stream egy munkameneten belül nem várható)")
        } else {
            for (l in logical) sb.appendLine("Hátsó logikai multi-kamera: ${l.id} → fizikai: ${l.ch.physicalCameraIds.joinToString()} (két fizikai stream egy munkamenetben elvben lehetséges)")
        }
        sb.appendLine("A valós eredményt a „Két kamera egyszerre” gomb adja meg.")
    }

    // ---------------------------------------------------------------- méret/kódoló választás

    private fun videoSizes(map: StreamConfigurationMap): List<Size> =
        (try { map.getOutputSizes(MediaRecorder::class.java) } catch (_: Throwable) { null } ?: emptyArray())
            .sortedByDescending { it.width.toLong() * it.height }

    private fun maxFps(map: StreamConfigurationMap, s: Size): Int? = try {
        val d = map.getOutputMinFrameDuration(MediaRecorder::class.java, s)
        if (d > 0) (1e9 / d).roundToInt() else null
    } catch (_: Throwable) { null }

    private fun privateSizes(map: StreamConfigurationMap): List<Size> =
        (try { map.getOutputSizes(SurfaceTexture::class.java) } catch (_: Throwable) { null } ?: emptyArray())
            .sortedByDescending { it.width.toLong() * it.height }

    private fun privMaxFps(map: StreamConfigurationMap, s: Size): Int? = try {
        val d = map.getOutputMinFrameDuration(SurfaceTexture::class.java, s)
        if (d > 0) (1e9 / d).roundToInt() else null
    } catch (_: Throwable) { null }

    private fun encodersFor(mime: String) =
        encoders.filter { ci -> ci.supportedTypes.any { it.equals(mime, ignoreCase = true) } }

    private fun isHw(ci: MediaCodecInfo) =
        if (Build.VERSION.SDK_INT >= 29) ci.isHardwareAccelerated
        else !ci.name.startsWith("OMX.google.") && !ci.name.startsWith("c2.android.")

    private fun codecSupports(mime: String, s: Size) = encodersFor(mime).any { ci ->
        try { ci.getCapabilitiesForType(mime).videoCapabilities.isSizeSupported(s.width, s.height) } catch (_: Throwable) { false }
    }

    private fun maxBitrate(mime: String): Int =
        encodersFor(mime).maxOfOrNull { ci ->
            try { ci.getCapabilitiesForType(mime).videoCapabilities.bitrateRange.upper } catch (_: Throwable) { 0 }
        } ?: 0

    /** A legnagyobb rögzíthető méret (legalább 24 fps-sel), vagy 1920x1080 ha [force1080]. */
    private fun bestSpec(sizeCh: CameraCharacteristics, physicalId: String?, tag: String, force1080: Boolean): Spec? {
        val map = sizeCh.g(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = videoSizes(map).let { all -> if (force1080) all.filter { it.width == 1920 && it.height == 1080 } else all }
        for (s in sizes) {
            val mf = maxFps(map, s) ?: 30
            if (mf < 24) continue
            val mime = when {
                codecSupports(MediaFormat.MIMETYPE_VIDEO_HEVC, s) -> MediaFormat.MIMETYPE_VIDEO_HEVC
                codecSupports(MediaFormat.MIMETYPE_VIDEO_AVC, s) -> MediaFormat.MIMETYPE_VIDEO_AVC
                else -> continue
            }
            return Spec(physicalId, s, min(30, mf), mime, tag)
        }
        return null
    }

    private fun fpsRange(ch: CameraCharacteristics, fps: Int): Range<Int>? {
        val ranges = ch.g(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges.filter { it.upper == fps }.maxByOrNull { it.lower }
    }

    // ---------------------------------------------------------------- 3. Tesztfelvétel

    private fun runSingleTest() = runTask {
        val cams = withContext(Dispatchers.IO) { discover() }
        say()
        say("=== TESZTFELVÉTEL: minden hátsó kamera, legnagyobb felbontás, 10 mp ===")
        val attempts = mutableListOf<Attempt>()
        for (c in cams.filter { isBack(it, cams) }) {
            when (c.kind) {
                Kind.LISTED, Kind.HIDDEN -> {
                    val label = "Kamera ${c.id}${if (c.kind == Kind.HIDDEN) " (rejtett)" else ""}"
                    attempts += Attempt(label) { f ->
                        bestSpec(c.ch, null, "cam${c.id}", f)?.let { listOf(DevicePlan(c.id, c.ch, listOf(it))) }
                    }
                }
                Kind.PHYSICAL -> {
                    val parent = cams.firstOrNull { it.kind == Kind.LISTED && it.id == c.parent } ?: continue
                    attempts += Attempt("Fizikai kamera ${c.id} (a ${parent.id} logikai kamerán át)") { f ->
                        bestSpec(c.ch, c.id, "cam${parent.id}_fiz${c.id}", f)?.let { listOf(DevicePlan(parent.id, parent.ch, listOf(it))) }
                    }
                }
            }
        }
        runAttempts(attempts)
    }

    // ---------------------------------------------------------------- 4. Két kamera egyszerre

    private fun runDualTest() = runTask {
        val cams = withContext(Dispatchers.IO) { discover() }
        say()
        say("=== KÉT HÁTSÓ KAMERA EGYSZERRE, 10 mp ===")
        val attempts = mutableListOf<Attempt>()

        // A) Logikai multi-kamera: két fizikai stream egy munkamenetben
        for (l in cams.filter { it.kind == Kind.LISTED && isBack(it, cams) }) {
            val phys = cams.filter { it.kind == Kind.PHYSICAL && it.parent == l.id && isBack(it, cams) }
            for ((a, b) in pairs(phys).take(4)) {
                attempts += Attempt("Logikai ${l.id}: fizikai ${a.id} + ${b.id} egy munkamenetben") { f ->
                    val s1 = bestSpec(a.ch, a.id, "dual_cam${l.id}_fiz${a.id}", f)
                    val s2 = bestSpec(b.ch, b.id, "dual_cam${l.id}_fiz${b.id}", f)
                    if (s1 == null || s2 == null) null else listOf(DevicePlan(l.id, l.ch, listOf(s1, s2)))
                }
            }
        }

        // B) Két külön megnyitott kamera
        val openable = cams.filter { (it.kind == Kind.LISTED || it.kind == Kind.HIDDEN) && isBack(it, cams) }
        for ((a, b) in pairs(openable).take(8)) {
            attempts += Attempt("Két külön kamera: ${a.id} + ${b.id}") { f ->
                val s1 = bestSpec(a.ch, null, "dual_cam${a.id}", f)
                val s2 = bestSpec(b.ch, null, "dual_cam${b.id}", f)
                if (s1 == null || s2 == null) null
                else listOf(DevicePlan(a.id, a.ch, listOf(s1)), DevicePlan(b.id, b.ch, listOf(s2)))
            }
        }

        if (attempts.isEmpty()) {
            say("Nincs két hátsó kamera, amit ki lehetne próbálni.")
            return@runTask
        }
        runAttempts(attempts)
    }

    private fun <T> pairs(list: List<T>): List<Pair<T, T>> {
        val res = mutableListOf<Pair<T, T>>()
        for (i in list.indices) for (j in i + 1 until list.size) res += list[i] to list[j]
        return res
    }

    /** Lefuttatja a próbákat: először legnagyobb felbontással, hiba esetén 1920x1080-ban. */
    private suspend fun runAttempts(attempts: List<Attempt>) {
        if (attempts.isEmpty()) {
            say("Nem található hátsó kamera.")
            return
        }
        val summary = mutableListOf<String>()
        for (a in attempts) {
            val p1 = a.plans(false)
            if (p1 == null) {
                say()
                say("— ${a.label}: nincs rögzíthető videóméret / kódoló")
                summary += "✘ ${a.label}: nincs rögzíthető videóméret"
                continue
            }
            val r1 = runPlan(a.label, p1, 10)
            if (r1 != null) {
                summary += "✔ ${a.label}: $r1"
                continue
            }
            val p2 = a.plans(true)
            val sizes1 = p1.flatMap { p -> p.specs.map { it.size } }
            val sizes2 = p2?.flatMap { p -> p.specs.map { it.size } }
            if (p2 != null && sizes1 != sizes2) {
                val r2 = runPlan("${a.label} – újra 1920x1080-ban", p2, 10)
                summary += if (r2 != null) "◐ ${a.label}: legnagyobb méret NEM ment, 1080p igen: $r2"
                else "✘ ${a.label}: nem sikerült (1080p-ben sem)"
            } else {
                summary += "✘ ${a.label}: nem sikerült"
            }
        }
        say()
        say("--- ÖSSZEFOGLALÓ ---")
        summary.forEach { say(it) }
        say("(✔ = sikerült, ◐ = csak kisebb felbontásban, ✘ = nem sikerült; részletek fent)")
    }

    // ---------------------------------------------------------------- 5. Expozíció- és minőségteszt

    private fun runExposureTest() = runTask {
        val cams = withContext(Dispatchers.IO) { discover() }
        val main = cams.firstOrNull { it.kind == Kind.LISTED && isBack(it, cams) }
        if (main == null) {
            say("Nincs hátsó kamera.")
            return@runTask
        }
        val ch = main.ch
        say()
        say("=== EXPOZÍCIÓ- ÉS MINŐSÉGTESZT – kamera ${main.id}, 8 mp / próba ===")
        say("Tipp: félhomályban (este, lámpafénynél) a legbeszédesebb. Tartsd a telefont fekve, ugyanarra a jelenetre.")
        val base = bestSpec(ch, null, "x", false)
        if (base == null) {
            say("Nincs rögzíthető videóméret.")
            return@runTask
        }
        val mime = base.mime
        fun spec(tag: String, size: Size = base.size, codec: Boolean = false, cbr: Boolean = false, br: Int? = null) =
            Spec(null, size, 30, mime, "cam${main.id}_$tag", codec, cbr, br)

        val isoRange = ch.g(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = ch.g(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        fun manual(ns: Long, iso: Int): (CaptureRequest.Builder) -> Unit = { b ->
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expRange?.clamp(ns) ?: ns)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange?.clamp(iso) ?: iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
        }
        val evSteps = ch.g(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { (1.0 / it.toDouble()).roundToInt() } ?: 0
        val evRange = ch.g(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)

        class T(val label: String, val spec: Spec, val tweak: ((CaptureRequest.Builder) -> Unit)?)
        val tests = mutableListOf(
            T("A – automata, fix 30 fps (eddigi beállítás)", spec("A_auto30"), null),
            T("B – automata, 15–30 fps (sötétben hosszabb záridő engedve)", spec("B_auto15-30")) { b ->
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, 30))
            },
            T("C – automata, 30 fps, +1 EV világosítás", spec("C_plus1EV")) { b ->
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evRange?.clamp(evSteps) ?: evSteps)
            },
            T("D – KÉZI: 1/30 s, ISO 1600", spec("D_kezi_1-30s_iso1600"), manual(33_333_333L, 1600)),
            T("E – KÉZI: 1/250 s, ISO 3200 (éjszakai dashcam-jelölt)", spec("E_kezi_1-250s_iso3200"), manual(4_000_000L, 3200)),
            T("F – MediaCodec, ÁLLANDÓ 20 Mbps (CBR), automata", spec("F_cbr20", codec = true, cbr = true, br = 20_000_000), null),
        )
        val map = ch.g(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val bigger = map?.let { m ->
            privateSizes(m).firstOrNull { s ->
                s.width.toLong() * s.height > base.size.width.toLong() * base.size.height &&
                    codecSupports(mime, s) && (privMaxFps(m, s) ?: 0) >= 30
            }
        }
        if (bigger != null) {
            tests += T("G – nagyobb méret MediaCodec-kel: ${bigger.width}x${bigger.height}, CBR 25 Mbps",
                spec("G_${bigger.width}x${bigger.height}_cbr25", size = bigger, codec = true, cbr = true, br = 25_000_000), null)
        } else {
            say("(G – nincs ${base.size.width}x${base.size.height}-nél nagyobb, 30 fps-sel kódolható méret MediaCodec-hez sem)")
        }

        val summary = mutableListOf<String>()
        for (t in tests) {
            val r = runPlan(t.label, listOf(DevicePlan(main.id, ch, listOf(t.spec))), 8, t.tweak)
            summary += if (r != null) "✔ ${t.label}: $r" else "✘ ${t.label}: nem sikerült"
        }
        say()
        say("--- ÖSSZEFOGLALÓ ---")
        summary.forEach { say(it) }
        say("A videók fájlnevében az A…G betű mutatja, melyik beállítás. Nézd meg őket a Galériában (Movies/DashcamTeszt).")
    }

    /** A kamera által ténylegesen használt expozíció mérése (az első 1 mp után). */
    private inner class ExpStats {
        private var n = 0
        private var cnt = 0
        private var expMin = Long.MAX_VALUE
        private var expMax = 0L
        private var expSum = 0.0
        private var isoMin = Int.MAX_VALUE
        private var isoMax = 0
        private var isoSum = 0.0
        private var firstTs = 0L
        private var lastTs = 0L
        private val ae = mutableMapOf<Int, Int>()

        @Synchronized
        fun add(r: CaptureResult) {
            n++
            if (n <= 30) return
            val e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY)
            val ts = r.get(CaptureResult.SENSOR_TIMESTAMP)
            val st = r.get(CaptureResult.CONTROL_AE_STATE)
            cnt++
            if (e != null) { expMin = min(expMin, e); expMax = maxOf(expMax, e); expSum += e }
            if (iso != null) { isoMin = min(isoMin, iso); isoMax = maxOf(isoMax, iso); isoSum += iso }
            if (ts != null) { if (firstTs == 0L) firstTs = ts; lastTs = ts }
            if (st != null) ae[st] = (ae[st] ?: 0) + 1
        }

        @Synchronized
        fun report(id: String): String? {
            if (cnt == 0) return null
            val fps = if (lastTs > firstTs) fmt("%.1f", (cnt - 1) * 1e9 / (lastTs - firstTs)) else "?"
            val exp = if (expMax > 0) "${fmtExp(expMin)} … ${fmtExp(expMax)} (átlag ${fmtExp((expSum / cnt).toLong())})" else "nincs adat"
            val iso = if (isoMax > 0) "$isoMin … $isoMax (átlag ${(isoSum / cnt).roundToInt()})" else "nincs adat"
            val aes = ae.entries.sortedByDescending { it.value }.joinToString { "${aeName(it.key)} ${it.value * 100 / cnt}%" }
            return "  mért (kamera $id, 1. mp után): záridő $exp; ISO $iso; kamera-fps $fps; AE: ${aes.ifEmpty { "nincs adat" }}"
        }
    }

    private fun aeName(s: Int) = when (s) {
        0 -> "INACTIVE"; 1 -> "KERES"; 2 -> "BEÁLLT"; 3 -> "ZÁROLT"; 4 -> "VAKU_KELL"; 5 -> "ELŐMÉRÉS"; else -> "#$s"
    }

    // ---------------------------------------------------------------- felvétel motor

    /**
     * Megnyitja a kamerákat, rögzít [seconds] másodpercig, ellenőrzi a fájlokat.
     * Siker esetén rövid leírást ad vissza, hiba esetén null-t.
     */
    private suspend fun runPlan(
        title: String, plans: List<DevicePlan>, seconds: Int,
        tweak: ((CaptureRequest.Builder) -> Unit)? = null,
    ): String? {
        say()
        say("— $title")
        val devErrors: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val devices = mutableListOf<CameraDevice>()
        val sessions = mutableListOf<CameraCaptureSession>()
        val streams = mutableListOf<ActiveStream>()
        val stats = plans.map { ExpStats() }
        var recordedOk = false
        try {
            for (p in plans) {
                val d = withTimeoutOrNull(10_000) { openCamera(p.cameraId, devErrors) }
                    ?: throw TestError("kamera ${p.cameraId}: megnyitás időtúllépés (10 mp)")
                devices += d
                say("  kamera ${p.cameraId} megnyitva")
            }
            for ((i, p) in plans.withIndex()) {
                val dev = devices[i]
                val mine = p.specs.map { createStream(it, streams) }
                val outputs = mine.map { s ->
                    OutputConfiguration(s.rec.surface).apply {
                        s.spec.physicalId?.let { setPhysicalCameraId(it) }
                        if (s.spec.hlg10 && Build.VERSION.SDK_INT >= 33) {
                            setDynamicRangeProfile(android.hardware.camera2.params.DynamicRangeProfiles.HLG10)
                        }
                    }
                }
                try {
                    val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, camExecutor,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {}
                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                        })
                    val sup = dev.isSessionConfigurationSupported(cfg)
                    say("  kamera ${p.cameraId}: a rendszer szerint ez a stream-kombináció ${if (sup) "TÁMOGATOTT" else "NEM támogatott"}")
                } catch (e: Throwable) {
                    say("  kamera ${p.cameraId}: előzetes ellenőrzés nem elérhető (${e.javaClass.simpleName})")
                }
                val session = withTimeoutOrNull(10_000) { createSession(dev, outputs) }
                    ?: throw TestError("kamera ${p.cameraId}: munkamenet létrehozása időtúllépés (10 mp)")
                sessions += session
                val fps = p.specs.minOf { it.fps }
                val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    mine.forEach { addTarget(it.rec.surface) }
                    set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    fpsRange(p.ch, fps)?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                    tweak?.invoke(this)
                }
                val st = stats[i]
                session.setRepeatingRequest(req.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                        st.add(result)
                    }
                }, camHandler)
            }
            for (s in streams) {
                s.rec.start()
                s.started = true
            }
            // Minden fájl férjen bele a 30 MB-os feltöltési korlátba (28 MB-ra számolva,
            // mert a kódoló kicsit túllőhet): nagy bitrátánál rövidebb felvétel.
            val maxBr = streams.maxOfOrNull { it.bitrate } ?: 1
            val sec = minOf(seconds.toDouble(), maxOf(3.0, MAX_FILE_BYTES * 8.0 / maxBr))
            say("  felvétel fut (${fmt("%.1f", sec)} mp, max. ~28 MB/fájl)…")
            delay((sec * 1000).toLong())
            for (s in streams) {
                try {
                    s.rec.stop()
                    s.stopped = true
                } catch (e: RuntimeException) {
                    if (s.error == null) s.error = "stop() hiba – valószínűleg egy képkocka sem érkezett a kamerától (${e.message})"
                }
            }
            recordedOk = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            say("  HIBA: ${errText(e)}")
        } finally {
            for (s in sessions) try { s.close() } catch (_: Throwable) {}
            for (d in devices) try { d.close() } catch (_: Throwable) {}
            for (s in streams) try { s.rec.release() } catch (_: Throwable) {}
        }

        synchronized(devErrors) { devErrors.forEach { say("  kamera-visszajelzés: $it") } }
        for ((i, p) in plans.withIndex()) stats[i].report(p.cameraId)?.let { say(it) }

        var allOk = recordedOk && streams.isNotEmpty()
        val results = mutableListOf<String>()
        for (s in streams) {
            val r = finishStream(s, recordedOk)
            if (r == null) allOk = false else results += r
        }
        delay(700) // idő a kamera-szolgáltatásnak a felszabadításra
        return if (allOk) results.joinToString(" + ") else null
    }

    private fun createStream(spec: Spec, list: MutableList<ActiveStream>): ActiveStream {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "dashcamteszt_${ts}_${spec.tag}_${spec.size.width}x${spec.size.height}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DashcamTeszt")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw TestError("nem sikerült fájlt létrehozni a Movies mappában")
        val pfd = contentResolver.openFileDescriptor(uri, "rw")
            ?: run {
                contentResolver.delete(uri, null, null)
                throw TestError("nem sikerült megnyitni a fájlt írásra")
            }
        val s = ActiveStream(spec, uri, pfd, name)
        list += s

        val hevc = spec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC
        val pixelsPerSec = spec.size.width.toDouble() * spec.size.height * spec.fps
        var br = spec.bitrate ?: (pixelsPerSec * (if (hevc) 0.11 else 0.17)).toInt().coerceIn(8_000_000, 100_000_000)
        val encMax = maxBitrate(spec.mime)
        if (encMax in 1 until br) br = encMax
        s.bitrate = br

        val what = "${spec.size.width}x${spec.size.height} @${spec.fps} fps, ${if (hevc) "H.265" else "H.264"}, ${fmt("%.0f", br / 1e6)} Mbps"
        if (spec.useCodec) {
            say("  stream: $what, MediaCodec ${if (spec.cbr) "ÁLLANDÓ (CBR)" else "változó (VBR)"} bitrátával${spec.physicalId?.let { ", fizikai kamera $it" } ?: ""}")
            try {
                s.rec = CodecRec(spec.mime, spec.size.width, spec.size.height, spec.fps, br, spec.cbr, pfd.fileDescriptor, { s.error = it }, spec.hlg10)
                s.prepared = true
            } catch (e: Throwable) {
                throw TestError("MediaCodec beállítási hiba ${spec.size.width}x${spec.size.height} mérethez: ${errText(e)}")
            }
            return s
        }

        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        r.setOnErrorListener { _, w, extra -> s.error = "MediaRecorder hiba: what=$w extra=$extra" }
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setOutputFile(pfd.fileDescriptor)
        r.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
        r.setVideoEncodingBitRate(br)
        r.setVideoFrameRate(spec.fps)
        r.setVideoSize(spec.size.width, spec.size.height)
        r.setOrientationHint(0) // fekvő videó (telefon balra elforgatva)
        say("  stream: $what, MediaRecorder${spec.physicalId?.let { ", fizikai kamera $it" } ?: ""}")
        try {
            r.prepare()
            s.rec = MediaRecorderRec(r)
            s.prepared = true
        } catch (e: Throwable) {
            try { r.release() } catch (_: Throwable) {}
            throw TestError("MediaRecorder.prepare() hiba ${spec.size.width}x${spec.size.height} mérethez: ${errText(e)}")
        }
        return s
    }

    /** Lezárja a fájlt és ellenőrzi. Siker esetén rövid leírást ad, különben null-t. */
    private fun finishStream(s: ActiveStream, recordedOk: Boolean): String? {
        try { s.pfd.close() } catch (_: Throwable) {}
        val label = "${s.spec.size.width}x${s.spec.size.height}${s.spec.physicalId?.let { " (fizikai $it)" } ?: ""}"
        if (!recordedOk || !s.stopped || s.error != null) {
            try { contentResolver.delete(s.uri, null, null) } catch (_: Throwable) {}
            say("    ✘ $label: SIKERTELEN${s.error?.let { " – $it" } ?: ""}")
            return null
        }
        try {
            contentResolver.update(s.uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (_: Throwable) {}
        return try {
            val bytes = contentResolver.openFileDescriptor(s.uri, "r")?.use { it.statSize } ?: -1L
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(this, s.uri)
                val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val frames = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
                val realFps = if (frames != null && dur > 0) fmt("%.1f", frames * 1000.0 / dur) else "?"
                val realBr = if (dur > 0 && bytes > 0) fmt("%.1f", bytes * 8.0 / dur / 1000.0) else "?"
                if (w == null || dur < 1000) {
                    say("    ✘ $label: a fájl létrejött, de üres/olvashatatlan (hossz: $dur ms)")
                    null
                } else {
                    val codec = if (s.spec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) "H.265" else "H.264"
                    say("    ✔ $label: OK – ${w}x$h, ${fmt("%.1f", dur / 1000.0)} s, $realFps fps, $codec, mért $realBr Mbps, ${fmt("%.1f", bytes / 1e6)} MB")
                    say("      fájl: Movies/DashcamTeszt/${s.fileName}")
                    val pics = saveStills(mmr, dur, s.fileName.removeSuffix(".mp4"))
                    if (pics > 0) say("      + $pics állókép: Pictures/DashcamTeszt (könnyen elküldhető)")
                    "${w}x$h $codec $realFps fps"
                }
            } finally {
                try { mmr.release() } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            say("    ✘ $label: a fájl ellenőrzése nem sikerült: ${errText(e)}")
            null
        }
    }

    /** Két teljes felbontású JPEG a videóból (40% és 80%-nál), a könnyű megosztáshoz. */
    private fun saveStills(mmr: MediaMetadataRetriever, durMs: Long, base: String): Int {
        var n = 0
        for ((k, f) in listOf(0.4, 0.8).withIndex()) {
            try {
                val bmp = mmr.getFrameAtTime((durMs * 1000 * f).toLong(), MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                try {
                    val v = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "${base}_kep${k + 1}.jpg")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/DashcamTeszt")
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: continue
                    val ok = contentResolver.openOutputStream(uri)?.use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it)
                    } == true
                    if (ok) n++ else contentResolver.delete(uri, null, null)
                } finally {
                    bmp.recycle()
                }
            } catch (_: Throwable) {}
        }
        return n
    }

    private suspend fun openCamera(id: String, errs: MutableList<String>): CameraDevice =
        suspendCancellableCoroutine { cont ->
            try {
                cm.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (cont.isActive) cont.resume(camera) else camera.close()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        errs += "kamera $id: kapcsolat megszakadt (onDisconnected) – egy másik kamera/alkalmazás elvette"
                        if (cont.isActive) cont.resumeWithException(TestError("kamera $id: megnyitáskor azonnal lekapcsolódott (onDisconnected)"))
                        camera.close()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        errs += "kamera $id: onError ${camErrName(error)} ($error)"
                        if (cont.isActive) cont.resumeWithException(TestError("kamera $id megnyitási hiba: ${camErrName(error)} ($error)"))
                        camera.close()
                    }
                }, camHandler)
            } catch (e: Throwable) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }

    private suspend fun createSession(dev: CameraDevice, outputs: List<OutputConfiguration>): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, camExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(session) else session.close()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (cont.isActive) cont.resumeWithException(TestError("a kamera elutasította ezt a stream-kombinációt (onConfigureFailed)"))
                    }
                })
            try {
                dev.createCaptureSession(cfg)
            } catch (e: Throwable) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }

    // ---------------------------------------------------------------- szövegek

    private fun fmt(f: String, vararg a: Any): String = String.format(Locale.US, f, *a)

    private fun fmtExp(ns: Long): String =
        if (ns >= 1_000_000_000L) fmt("%.1f s", ns / 1e9)
        else if (ns >= 100_000_000L) fmt("%.2f s", ns / 1e9)
        else "1/${(1e9 / ns).roundToInt()} s"

    private fun aspect(s: Size): String {
        val r = s.width.toDouble() / s.height
        return when {
            kotlin.math.abs(r - 16.0 / 9) < 0.02 -> "16:9"
            kotlin.math.abs(r - 4.0 / 3) < 0.02 -> "4:3"
            kotlin.math.abs(r - 1.0) < 0.02 -> "1:1"
            kotlin.math.abs(r - 20.0 / 9) < 0.03 -> "20:9"
            kotlin.math.abs(r - 2.0) < 0.02 -> "2:1"
            else -> fmt("%.2f", r)
        }
    }

    private fun errText(e: Throwable): String = when (e) {
        is TestError -> e.message ?: "?"
        is CameraAccessException -> "CameraAccessException ${accessReason(e.reason)} (${e.reason}): ${e.message}"
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }

    private fun facingName(f: Int?) = when (f) {
        CameraCharacteristics.LENS_FACING_BACK -> "hátsó"
        CameraCharacteristics.LENS_FACING_FRONT -> "első"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "külső"
        else -> "ismeretlen"
    }

    private fun hwLevelName(l: Int?) = when (l) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        null -> "nincs adat"
        else -> "ismeretlen ($l)"
    }

    private fun describeDevice(sb: StringBuilder) {
        sb.appendLine()
        sb.appendLine("--- TELEFON (melegedés, tárhely, akku) ---")
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            val st = pm.currentThermalStatus
            val names = listOf("normál", "enyhe", "közepes", "erős", "kritikus", "vészhelyzet", "leállás")
            sb.appendLine("Hőállapot: ${names.getOrElse(st) { "#$st" }}")
            if (Build.VERSION.SDK_INT >= 30) {
                val hr = pm.getThermalHeadroom(10)
                sb.appendLine("Hő-tartalék (10 mp múlva, 1.0 = korlát): ${if (hr.isNaN()) "nem elérhető" else fmt("%.2f", hr)}")
            }
        } catch (e: Throwable) { sb.appendLine("Hőállapot: nem elérhető") }
        try {
            val bi = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            if (bi != null) {
                val t = bi.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
                val lvl = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val plug = bi.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
                sb.appendLine("Akku: $lvl%, ${fmt("%.1f", t)} °C, töltő: ${if (plug != 0) "igen" else "nem"}")
            }
        } catch (_: Throwable) {}
        try {
            val am = getSystemService(android.app.ActivityManager::class.java)
            val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            sb.appendLine("RAM: ${fmt("%.1f", mi.totalMem / 1e9)} GB")
            @Suppress("DEPRECATION")
            val sf = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path)
            sb.appendLine("Tárhely: ${fmt("%.0f", sf.totalBytes / 1e9)} GB, ebből szabad ${fmt("%.0f", sf.availableBytes / 1e9)} GB")
        } catch (_: Throwable) {}
        sb.appendLine("Szenzorok: " + try {
            val sm = getSystemService(android.hardware.SensorManager::class.java)
            listOf(android.hardware.Sensor.TYPE_ACCELEROMETER to "gyorsulásmérő", android.hardware.Sensor.TYPE_GYROSCOPE to "giroszkóp",
                android.hardware.Sensor.TYPE_LIGHT to "fényérzékelő", android.hardware.Sensor.TYPE_PRESSURE to "légnyomás",
                android.hardware.Sensor.TYPE_SIGNIFICANT_MOTION to "mozgásérzékelés")
                .joinToString { (t, n) -> "$n:${if (sm.getDefaultSensor(t) != null) "van" else "nincs"}" }
        } catch (_: Throwable) { "?" })
    }

    private fun nrName(m: Int) = when (m) { 0 -> "KI"; 1 -> "GYORS"; 2 -> "MINŐSÉGI"; 3 -> "MINIMÁLIS"; 4 -> "ZSL"; else -> "#$m" }
    private fun edgeName(m: Int) = when (m) { 0 -> "KI"; 1 -> "GYORS"; 2 -> "MINŐSÉGI"; 3 -> "ZSL"; else -> "#$m" }
    private fun tmName(m: Int) = when (m) { 0 -> "GÖRBE"; 1 -> "GYORS"; 2 -> "MINŐSÉGI"; 3 -> "GAMMA"; 4 -> "PRESET"; else -> "#$m" }
    private fun sceneName(m: Int) = when (m) {
        0 -> "KI"; 1 -> "ARC"; 5 -> "ÉJSZAKA"; 8 -> "SPORT"; 16 -> "VIDEÓ-HDR(NAGYSEB.)"; 18 -> "HDR"; else -> "#$m"
    }
    private fun useCaseName(m: Long) = when (m) {
        0L -> "ALAP"; 1L -> "ELŐNÉZET"; 2L -> "FOTÓ"; 3L -> "VIDEÓ"; 4L -> "ELŐNÉZET+VIDEÓ"; 5L -> "VIDEÓHÍVÁS"; 6L -> "KAMERAPÁLYA"; else -> "#$m"
    }

    // ---------------------------------------------------------------- 6. Stabilizálás / 4K / 60 fps / HDR

    private fun runStabTest() = runTask {
        val cams = withContext(Dispatchers.IO) { discover() }
        val main = cams.firstOrNull { it.kind == Kind.LISTED && isBack(it, cams) }
        if (main == null) { say("Nincs hátsó kamera."); return@runTask }
        val ch = main.ch
        val map = ch.g(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) { say("Nincs stream-adat."); return@runTask }
        say()
        say("=== STABILIZÁLÁS / 4K / 60 FPS / HDR TESZT – kamera ${main.id}, 10 mp / próba ===")
        say("Tipp: autóban, menet közben futtasd (utasként vagy tartóban), fekvő telefonnal – így látszik a stabilizálás hatása.")
        val hevc = MediaFormat.MIMETYPE_VIDEO_HEVC
        val all = (videoSizes(map) + privateSizes(map)).distinct()
        val uhd = all.firstOrNull { it.width == 3840 && it.height == 2160 }
        val base = uhd ?: bestSpec(ch, null, "x", false)?.size
        if (base == null) { say("Nincs rögzíthető videóméret."); return@runTask }
        val fhd = all.firstOrNull { it.width == 1920 && it.height == 1080 }
        val tag = "${base.width}x${base.height}"
        fun sp(t: String, size: Size = base, fps: Int = 30, br: Int = 40_000_000, hlg: Boolean = false) =
            Spec(null, size, fps, hevc, "cam${main.id}_$t", useCodec = true, cbr = true, bitrate = br, hlg10 = hlg)

        val vstab = ch.g(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        val ois = (ch.g(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)).contains(1)
        val nrModes = ch.g(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        fun stab(eis: Int, oisOn: Boolean, nr: Int? = null): (CaptureRequest.Builder) -> Unit = { b ->
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eis)
            if (ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (oisOn) 1 else 0)
            nr?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        }

        class T(val label: String, val spec: Spec, val tweak: (CaptureRequest.Builder) -> Unit)
        val tests = mutableListOf<T>()
        tests += T("S1 – $tag 30 fps, OIS be, EIS ki (alap)", sp("S1_ois"), stab(0, true))
        if (ois) tests += T("S2 – $tag 30 fps, OIS KI, EIS ki", sp("S2_nincs_stab"), stab(0, false))
        else say("(S2 – nincs optikai stabilizátor, kimarad)")
        if (vstab.contains(1)) tests += T("S3 – $tag 30 fps, OIS + EIS (elektronikus) BE", sp("S3_eis"), stab(1, true))
        else say("(S3 – nincs elektronikus stabilizálás (EIS), kimarad)")
        if (Build.VERSION.SDK_INT >= 33 && vstab.contains(2)) tests += T("S4 – $tag 30 fps, ELŐNÉZET-STABILIZÁLÁS", sp("S4_prevstab"), stab(2, true))
        else say("(S4 – nincs előnézet-stabilizálás, kimarad)")
        if (nrModes.contains(2)) tests += T("S5 – $tag 30 fps, MINŐSÉGI zajszűrés", sp("S5_nr_hq"), stab(0, true, 2))
        val f60 = listOfNotNull(uhd, fhd).firstOrNull { s ->
            (privMaxFps(map, s) ?: 0) >= 60 && fpsRange(ch, 60) != null &&
                encodersFor(hevc).any { ci -> try { ci.getCapabilitiesForType(hevc).videoCapabilities.areSizeAndRateSupported(s.width, s.height, 60.0) } catch (_: Throwable) { false } }
        }
        if (f60 != null) tests += T("S6 – ${f60.width}x${f60.height} 60 fps, OIS", sp("S6_60fps", size = f60, fps = 60, br = 60_000_000), stab(0, true))
        else say("(S6 – 60 fps nem támogatott, kimarad)")
        val hlgOk = Build.VERSION.SDK_INT >= 33 &&
            ch.g(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.contains(2L) == true &&
            encodersFor(hevc).any { ci -> try { ci.getCapabilitiesForType(hevc).profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 } } catch (_: Throwable) { false } }
        if (hlgOk) tests += T("S7 – $tag 30 fps, 10 bites HDR (HLG), OIS", sp("S7_hdr_hlg", hlg = true), stab(0, true))
        else say("(S7 – 10 bites HDR (HLG) nem támogatott, kimarad)")

        val summary = mutableListOf<String>()
        for (t in tests) {
            val r = runPlan(t.label, listOf(DevicePlan(main.id, ch, listOf(t.spec))), 10, t.tweak)
            summary += if (r != null) "✔ ${t.label}: $r" else "✘ ${t.label}: nem sikerült"
        }
        say()
        say("--- ÖSSZEFOGLALÓ ---")
        summary.forEach { say(it) }
        try {
            val pm = getSystemService(android.os.PowerManager::class.java)
            say("Hőállapot a teszt végén: ${listOf("normál", "enyhe", "közepes", "erős", "kritikus", "vészhelyzet", "leállás").getOrElse(pm.currentThermalStatus) { "?" }}")
        } catch (_: Throwable) {}
        say("A fájlnévben az S1…S7 jelzi a beállítást (Galéria / Movies/DashcamTeszt).")
    }

    private fun capName(c: Int) = when (c) {
        0 -> "BACKWARD_COMPATIBLE"; 1 -> "MANUAL_SENSOR"; 2 -> "MANUAL_POST_PROCESSING"; 3 -> "RAW"
        4 -> "PRIVATE_REPROCESSING"; 5 -> "READ_SENSOR_SETTINGS"; 6 -> "BURST_CAPTURE"; 7 -> "YUV_REPROCESSING"
        8 -> "DEPTH_OUTPUT"; 9 -> "CONSTRAINED_HIGH_SPEED_VIDEO"; 10 -> "MOTION_TRACKING"; 11 -> "LOGICAL_MULTI_CAMERA"
        12 -> "MONOCHROME"; 13 -> "SECURE_IMAGE_DATA"; 14 -> "SYSTEM_CAMERA"; 15 -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"; 17 -> "REMOSAIC_REPROCESSING"; 18 -> "DYNAMIC_RANGE_TEN_BIT"
        19 -> "STREAM_USE_CASE"; 20 -> "COLOR_SPACE_PROFILES"
        else -> "#$c"
    }

    private fun vstabName(m: Int) = when (m) { 0 -> "KI"; 1 -> "BE (EIS)"; 2 -> "ELŐNÉZET-STAB"; else -> "#$m" }

    private fun afName(m: Int) = when (m) {
        0 -> "OFF"; 1 -> "AUTO"; 2 -> "MACRO"; 3 -> "CONT_VIDEO"; 4 -> "CONT_PICTURE"; 5 -> "EDOF"; else -> "#$m"
    }

    private fun drName(p: Long) = when (p) {
        1L -> "STANDARD"; 2L -> "HLG10"; 4L -> "HDR10"; 8L -> "HDR10_PLUS"; else -> "DOLBY/egyéb($p)"
    }

    private fun encName(c: Int) = when (c) {
        MediaRecorder.VideoEncoder.H264 -> "H.264"
        MediaRecorder.VideoEncoder.HEVC -> "H.265"
        MediaRecorder.VideoEncoder.VP8 -> "VP8"
        MediaRecorder.VideoEncoder.MPEG_4_SP -> "MPEG4"
        6 -> "VP9"; 7 -> "DolbyVision"; 8 -> "AV1"
        else -> "#$c"
    }

    private fun hevcProfileName(p: Int) = when (p) {
        1 -> "Main"; 2 -> "Main10"; 4 -> "MainStill"; 4096 -> "Main10-HDR10"; 8192 -> "Main10-HDR10+"; else -> "#$p"
    }

    private fun camErrName(e: Int) = when (e) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE (foglalt)"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE (túl sok kamera nyitva)"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED (letiltva)"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE (kamera eszközhiba)"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE (kamera-szolgáltatás hiba)"
        else -> "ismeretlen"
    }

    private fun accessReason(r: Int) = when (r) {
        CameraAccessException.CAMERA_DISABLED -> "CAMERA_DISABLED"
        CameraAccessException.CAMERA_DISCONNECTED -> "CAMERA_DISCONNECTED"
        CameraAccessException.CAMERA_ERROR -> "CAMERA_ERROR"
        CameraAccessException.CAMERA_IN_USE -> "CAMERA_IN_USE"
        CameraAccessException.MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE"
        else -> "?"
    }

    companion object {
        private const val REQ_CAM = 1
        /** Egy tesztfájl legnagyobb mérete (a 30 MB-os feltöltési korlát alatt). */
        private const val MAX_FILE_BYTES = 28_000_000L
    }
}

/** Közös felület: MediaRecorder vagy MediaCodec alapú felvevő. */
interface Rec {
    val surface: Surface
    fun start()
    fun stop()
    fun release()
}

class MediaRecorderRec(private val r: MediaRecorder) : Rec {
    override val surface: Surface = r.surface
    override fun start() = r.start()
    override fun stop() = r.stop()
    override fun release() = r.release()
}

/** MediaCodec + MediaMuxer felvevő: itt állítható az állandó bitráta (CBR). */
class CodecRec(
    mime: String, w: Int, h: Int, fps: Int, bitrate: Int, cbr: Boolean,
    fd: java.io.FileDescriptor, private val onError: (String) -> Unit,
    hlg10: Boolean = false,
) : Rec {
    private val codec = android.media.MediaCodec.createEncoderByType(mime)
    private val muxer = android.media.MediaMuxer(fd, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    override val surface: Surface
    private var track = -1
    @Volatile private var muxerStarted = false
    @Volatile private var frames = 0
    private var thread: Thread? = null

    init {
        try {
            val f = MediaFormat.createVideoFormat(mime, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (hlg10) {
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            codec.configure(f, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    override fun start() {
        codec.start()
        thread = Thread({ drain() }, "kodolo").also { it.start() }
    }

    private fun drain() {
        val info = android.media.MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                if (idx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                } else if (idx >= 0) {
                    val buf = codec.getOutputBuffer(idx)
                    if (info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && muxerStarted && buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(track, buf, info)
                        frames++
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } catch (e: Throwable) {
            onError("kódoló hiba: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun stop() {
        codec.signalEndOfInputStream()
        thread?.join(5000)
        codec.stop()
        if (!muxerStarted || frames == 0) throw RuntimeException("egy képkocka sem érkezett a kódolóból")
        muxer.stop()
    }

    override fun release() {
        try { codec.release() } catch (_: Throwable) {}
        try { muxer.release() } catch (_: Throwable) {}
    }
}
