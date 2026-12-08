package hu.dashcam.app

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A kamera kezelése. Minden metódust a [handler] szálán kell hívni.
 *
 * Expozíció: ha a kis elemző képfolyam (YUV) működik, saját „záridő-elsőbbségi”
 * szabályozás: a záridő rögzített (pl. 1/100 s), az ISO-t az app állítja a kép
 * fényereje alapján. Sötétben, ha az ISO elérte a maximumot, a záridő a beállított
 * leghosszabb értékig nőhet. Ha az elemző nem működik, a kamera saját automatikája fut.
 */
class CameraCtl(
    ctx: Context,
    private val cfg: CamConfig,
    private val prefs: Prefs,
    private val handler: Handler,
    private val cb: Callback,
) {
    interface Callback {
        fun onCameraError(msg: String)
        fun onExposure(expNs: Long, iso: Int, luma: Int, manual: Boolean)
    }

    private val cm = ctx.getSystemService(CameraManager::class.java)
    private val executor = Executor { handler.post(it) }
    private var device: CameraDevice? = null
    private var opening = false
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var enc: Surface? = null
    private var prev: Surface? = null
    private var gen = 0
    private var manual = false
    private var expNs = 1_000_000_000L / prefs.shutterDen
    private var iso = 400
    private var luma = 0
    private var smMean = -1.0
    private var smHot = 0.0
    private var frames = 0
    private var images = 0
    private val reader: ImageReader? = cfg.yuvSize?.let {
        ImageReader.newInstance(it.width, it.height, ImageFormat.YUV_420_888, 3)
    }

    init {
        reader?.setOnImageAvailableListener({ r -> onImage(r) }, handler)
    }

    /** Milyen kimenetekre menjen a kép (felvétel, előnézet). Mindkettő null = kamera ki. */
    fun set(encoder: Surface?, preview: Surface?) {
        enc = encoder
        prev = preview
        apply()
    }

    fun close() {
        gen++
        enc = null
        prev = null
        closeSession()
        device?.close()
        device = null
        try { reader?.close() } catch (_: Throwable) {}
    }

    private fun wanted() = enc != null || prev != null

    private fun apply() {
        gen++
        closeSession()
        if (!wanted()) {
            device?.close()
            device = null
            return
        }
        val d = device
        if (d != null) buildSession(d, gen) else open()
    }

    private fun open() {
        if (opening) return
        opening = true
        try {
            cm.openCamera(cfg.id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    opening = false
                    if (!wanted()) {
                        c.close()
                        return
                    }
                    device = c
                    buildSession(c, gen)
                }

                override fun onDisconnected(c: CameraDevice) = lost(c, "a kamerát elvette egy másik alkalmazás")
                override fun onError(c: CameraDevice, error: Int) = lost(c, "kamerahiba (kód: $error)")
            }, handler)
        } catch (e: Throwable) {
            opening = false
            cb.onCameraError("kamera megnyitása: ${e.message}")
            retryLater()
        }
    }

    private fun lost(c: CameraDevice, msg: String) {
        opening = false
        try { c.close() } catch (_: Throwable) {}
        if (device === c || device == null) {
            device = null
            session = null
            builder = null
        }
        cb.onCameraError(msg)
        retryLater()
    }

    private fun retryLater() {
        handler.postDelayed({ if (device == null && !opening && wanted()) apply() }, 3000)
    }

    private fun closeSession() {
        try { session?.close() } catch (_: Throwable) {}
        session = null
        builder = null
    }

    private fun buildSession(d: CameraDevice, g: Int) {
        val base = listOfNotNull(enc, prev)
        val combos = mutableListOf<List<Surface>>()
        reader?.surface?.let { combos += base + it }
        combos += base
        tryCombo(d, g, combos, 0)
    }

    private fun tryCombo(d: CameraDevice, g: Int, combos: List<List<Surface>>, i: Int) {
        if (g != gen) return
        if (i >= combos.size) {
            cb.onCameraError("a kamera nem fogadta el a beállítást")
            return
        }
        val outs = combos[i]
        val sc = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outs.map { OutputConfiguration(it) }, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (g != gen) {
                        s.close()
                        return
                    }
                    session = s
                    manual = reader != null && outs.contains(reader.surface)
                    startRepeating(d, s, outs)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) = tryCombo(d, g, combos, i + 1)
            },
        )
        try {
            d.createCaptureSession(sc)
        } catch (e: Throwable) {
            tryCombo(d, g, combos, i + 1)
        }
    }

    private fun startRepeating(d: CameraDevice, s: CameraCaptureSession, outs: List<Surface>) {
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            outs.forEach { b.addTarget(it) }
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            if (prefs.focusFix == 1 && cfg.minFocusDiopter > 0f && cfg.afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)) {
                // Fix fókusz kb. 8 m-re (hiperfokális): kb. 3,5 m-től a végtelenig éles, és az autofókusz
                // nem „vadászik” éjjel, és nem áll rá a szélvédőn lévő koszra, esőcseppre.
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.12f.coerceAtMost(cfg.minFocusDiopter))
            } else if (cfg.afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            // Gyors zajszűrés és élesítés: a minőségi mód a tesztben nem látszott jobbnak, viszont
            // több hőt termel; az erős élesítés pedig fényudvart rajzol a rendszám betűi köré.
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
            cfg.fpsRange30?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            // Optikai stabilizálás (ha van): éjjel kevesebb rázkódásos elmosódás, nem vág a képből.
            if (cfg.ois) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            // Elektronikus stabilizálás ki: vágna a képből, és a mozgó tárgyakat elkenheti.
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            builder = b
            applyZoom(b)
            applyExposure(b)
            s.setRepeatingRequest(b.build(), captureCb, handler)
        } catch (e: Throwable) {
            cb.onCameraError("képfolyam indítása: ${e.message}")
        }
    }

    /** Digitális nagyítás (1 = nincs). A felvétel közben is kiesés nélkül állítható. */
    var zoom = 1f
        private set

    fun setZoom(z: Float) {
        zoom = z.coerceIn(1f, max(1f, cfg.zoomMax))
        val b = builder ?: return
        val s = session ?: return
        applyZoom(b)
        try { s.setRepeatingRequest(b.build(), captureCb, handler) } catch (_: Throwable) {}
    }

    private fun applyZoom(b: CaptureRequest.Builder) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
        } else {
            val a = cfg.activeArray ?: return
            val w = (a.width() / zoom).toInt()
            val h = (a.height() / zoom).toInt()
            val l = a.left + (a.width() - w) / 2
            val t = a.top + (a.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, android.graphics.Rect(l, t, l + w, t + h))
        }
    }

    private fun applyExposure(b: CaptureRequest.Builder) {
        if (manual) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ)
            cfg.fpsRange30?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            val ev = (prefs.evTenths / 10.0 * cfg.evStepsPerEv).roundToInt()
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, cfg.evRange?.clamp(ev) ?: 0)
        }
    }

    private val captureCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (++frames % 15 != 0) return
            val e = result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val i = result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY) ?: 0
            cb.onExposure(e, i, luma, manual)
        }
    }

    // ------------------------------------------------------------ saját expozíció

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        try {
            if (++images % 4 == 0) measure(img)
        } catch (_: Throwable) {
        } finally {
            img.close()
        }
    }

    /**
     * A kép alsó kétharmadának (út, autók – az ég nélkül) átlagos fényereje,
     * és a beégett (majdnem fehér) képpontok aránya ugyanitt.
     */
    private fun measure(img: Image) {
        val p = img.planes[0]
        val buf = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        val w = img.width
        val h = img.height
        val r0 = if (prefs.flip == 1) 0 else h / 3
        val r1 = if (prefs.flip == 1) h * 2 / 3 else h
        var sum = 0L
        var n = 0
        var hot = 0
        var y = r0
        while (y < r1) {
            val row = y * rs
            var x = 0
            while (x < w) {
                val v = buf.get(row + x * ps).toInt() and 0xFF
                sum += v
                if (v >= 235) hot++
                n++
                x += 4
            }
            y += 4
        }
        if (n == 0) return
        val mean = sum.toDouble() / n
        luma = mean.roundToInt()
        // Simítás (kb. 1 mp): egy-egy elhaladó lámpa vagy szembejövő fényszóró ne rángassa az expozíciót.
        smMean = if (smMean < 0) mean else smMean + 0.25 * (mean - smMean)
        smHot = smHot + 0.25 * (hot.toDouble() / n - smHot)
        if (manual) adjust(smMean, smHot)
    }

    private fun adjust(mean: Double, hotFrac: Double) {
        val tgtExp = 1e9 / prefs.shutterDen
        val prefIso = prefs.maxIso.takeIf { it > 0 } ?: if (cfg.ois) 1600 else 3200
        val maxIso = min(prefIso, cfg.isoMax).toDouble()

        // Célfényerő: nappal 110; ahogy sötétedik (az ISO a maximum felé jár),
        // fokozatosan az éjszakai célértékre csökken – így éjjel kevésbé égnek ki
        // a fényszórók és a rendszámok, és kevesebb a zaj.
        val dayIso = min(400.0, maxIso)
        val dark = ((ln(iso.toDouble() * expNs / tgtExp) - ln(dayIso)) / ln(maxIso / dayIso).coerceAtLeast(0.1))
            .coerceIn(0.0, 1.0)
        var target = (110.0 + (prefs.nightTarget - 110.0) * dark) * 2.0.pow(prefs.evTenths / 10.0)
        // Csúcsfény-védelem: ha a mért részen sok a beégett képpont, sötétebb cél
        // (legfeljebb 1 fényértékkel).
        if (prefs.highlight == 1 && hotFrac > 0.01) {
            target *= (1.0 - 12.0 * (hotFrac - 0.01)).coerceIn(0.5, 1.0)
        }
        var ratio = target / max(mean, 2.0)
        if (abs(ln(ratio)) < 0.08) return
        ratio = sqrt(ratio.coerceIn(0.25, 4.0))
        val total = expNs.toDouble() * iso * ratio

        val maxExp = max(min(1e9 / prefs.maxShutterDen, 33_000_000.0), tgtExp).coerceAtMost(cfg.expMaxNs.toDouble())
        val minIso = cfg.isoMin.toDouble()

        var e = tgtExp
        var i = total / e
        if (i > maxIso) {
            i = maxIso
            e = min(total / i, maxExp)
        }
        if (i < minIso) {
            i = minIso
            e = max(total / i, cfg.expMinNs.toDouble())
        }
        // Villogás ellen: a hálózati (50 Hz) lámpák és LED-ek 100-szor villannak másodpercenként.
        // 1/100 s-nál hosszabb záridő csak 10 ms többszöröse lehet (10, 20, 30 ms), így
        // minden képkockára ugyanannyi fény jut, nincs villogás. A különbséget az ISO pótolja.
        if (prefs.antiFlicker == 1 && e > FLICKER_NS) {
            val q = (e / FLICKER_NS).toInt().coerceAtLeast(1) * FLICKER_NS
            i = (i * e / q).coerceIn(minIso, maxIso)
            e = q
        }
        val newExp = e.toLong()
        val newIso = i.roundToInt()
        if (newExp == expNs && newIso == iso) return
        expNs = newExp
        iso = newIso
        val b = builder ?: return
        val s = session ?: return
        applyExposure(b)
        try { s.setRepeatingRequest(b.build(), captureCb, handler) } catch (_: Throwable) {}
    }

    private companion object {
        /** 100 Hz-es villogás periódusa (50 Hz-es hálózat). */
        const val FLICKER_NS = 10_000_000.0
    }
}
