package hu.dashcam.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.provider.MediaStore
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min

/** Közös pont, amin keresztül a képernyő eléri a futó szolgáltatást. */
object Dash {
    @Volatile var service: RecorderService? = null
}

/**
 * Előtérben futó szolgáltatás: figyeli a töltőt, és felvesz, amíg az csatlakoztatva van
 * (leválasztás után 5 mp + utófelvétel). A kamera és a kódoló itt fut.
 */
class RecorderService : Service(), Encoder.Listener, CameraCtl.Callback {

    companion object {
        const val ACTION_START = "hu.dashcam.app.START"
        const val ACTION_STOP = "hu.dashcam.app.STOP"
        const val ACTION_QUIT = "hu.dashcam.app.QUIT"
        private const val NOTIF_ID = 1
        private const val CHANNEL = "dashcam"
        private const val STOP_DELAY_SEC = 5
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var camThread: HandlerThread
    private lateinit var camHandler: Handler

    var cfg: CamConfig? = null
        private set
    private var cam: CameraCtl? = null
    private var encoder: Encoder? = null
    private var overlay: GlOverlay? = null
    /** Erre a felületre küldi a kamera a felvételt (OpenGL-felirat vagy közvetlenül a kódoló). */
    private var recSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var powerOn = false
    private var powerWant = false
    private var manual: Boolean? = null
    private var stopAtMs = 0L
    private var recStartMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var segName: String? = null
    @Volatile private var segCount = 0
    @Volatile private var lastError: String? = null
    @Volatile private var usage: Storage.Usage? = null
    @Volatile private var expNs = 0L
    @Volatile private var iso = 0
    @Volatile private var luma = 0
    @Volatile private var manualExp = false
    @Volatile private var speedKmh = -1
    @Volatile private var fixAtMs = 0L
    private val overlayFmt = SimpleDateFormat("yy.MM.dd. HH:mm:ss", Locale.US)

    val isRecording get() = encoder != null

    private val gps = LocationListener { loc: Location ->
        speedKmh = if (loc.hasSpeed()) {
            val v = loc.speed * 3.6f
            if (v < 2f) 0 else Math.round(v)
        } else -1
        fixAtMs = SystemClock.elapsedRealtime()
    }

    private val powerOff = Runnable {
        powerWant = false
        stopAtMs = 0
        update()
    }
    private val retry = Runnable { update() }

    /** A Galériában törölt/áthelyezett videók után újraszámolja a tárhelyet. */
    private val statsRunnable = Runnable { io.execute { usage = Storage.usage(this) } }
    private val mediaObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(statsRunnable)
            main.postDelayed(statsRunnable, 1500)
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> {
                    powerOn = true
                    manual = null
                    main.removeCallbacks(powerOff)
                    stopAtMs = 0
                    powerWant = true
                    update()
                    wakeScreen()
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    powerOn = false
                    manual = null
                    val delayMs = (STOP_DELAY_SEC + prefs.postRecordSec) * 1000L
                    stopAtMs = SystemClock.elapsedRealtime() + delayMs
                    main.removeCallbacks(powerOff)
                    main.postDelayed(powerOff, delayMs)
                    updateNotif()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Dash.service = this
        prefs = Prefs(this)
        camThread = HandlerThread("dashcam-kamera").also { it.start() }
        camHandler = Handler(camThread.looper)

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Dashcam", NotificationManager.IMPORTANCE_LOW))
        promote()

        openCameraConfig()
        try {
            getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, thermalListener)
        } catch (_: Throwable) {}

        val f = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(powerReceiver, f)

        try {
            contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        } catch (_: Throwable) {}

        main.post(nightCheck)
        powerOn = isPlugged()
        powerWant = powerOn
        refreshUsage()
        update()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            null -> promote()
            ACTION_START -> {
                manual = true
                update()
            }
            ACTION_STOP -> {
                manual = false
                main.removeCallbacks(powerOff)
                stopAtMs = 0
                update()
            }
            ACTION_QUIT -> {
                quit()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try { getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener) } catch (_: Throwable) {}
        main.removeCallbacks(thermalRecover)
        try { unregisterReceiver(powerReceiver) } catch (_: Throwable) {}
        try { contentResolver.unregisterContentObserver(mediaObserver) } catch (_: Throwable) {}
        main.removeCallbacksAndMessages(null)
        stopRecording()
        val c = cam
        camHandler.post { c?.close() }
        camThread.quitSafely()
        io.shutdown()
        releaseWakeLock()
        if (Dash.service === this) Dash.service = null
        super.onDestroy()
    }

    private fun quit() {
        manual = false
        powerWant = false
        stopRecording()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Előtérbe helyezés; a helyadat-típus csak akkor, ha van helyengedély. */
    private fun promote() {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (hasLocation()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        try {
            startForeground(NOTIF_ID, buildNotif(shortStatus()), type)
        } catch (_: Throwable) {
            startForeground(NOTIF_ID, buildNotif(shortStatus()), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        }
    }

    /** Töltő csatlakoztatásakor: képernyő bekapcsolása és az app előtérbe hozása. */
    private fun wakeScreen() {
        try {
            @Suppress("DEPRECATION")
            getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "dashcam:ebresztes",
            ).acquire(5000)
        } catch (_: Throwable) {}
        try {
            startActivity(
                Intent(this, DashActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("wake", true),
            )
        } catch (e: Throwable) {
            lastError = "app előtérbe hozása: ${e.message}"
        }
    }

    private fun startGps() {
        if (!hasLocation()) return
        try {
            getSystemService(LocationManager::class.java)
                .requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gps, Looper.getMainLooper())
        } catch (e: Throwable) {
            lastError = "GPS: ${e.message}"
        }
    }

    private fun stopGps() {
        try { getSystemService(LocationManager::class.java).removeUpdates(gps) } catch (_: Throwable) {}
        speedKmh = -1
    }

    /** A videóra írt szöveg: (dátum+idő, sebesség). A GL-szálról hívódik. */
    private fun overlayText(): Pair<String, String> =
        (overlayFmt.format(Date()) + if (zoomed) "  ZOOM ${zoomLabel()}" else "") to speedText()

    // ------------------------------------------------------------ zoom

    @Volatile var zoomed = false
        private set

    fun zoomLabel(): String {
        val z = prefs.zoomTenths.coerceAtMost(((cfg?.zoomMax ?: 1f) * 10).toInt())
        return if (z % 10 == 0) "${z / 10}×" else "${z / 10},${z % 10}×"
    }

    /** Zoom be/ki (a felvétel megszakítás nélkül folytatódik). */
    fun toggleZoom(): Boolean {
        zoomed = !zoomed
        applyZoomState()
        return zoomed
    }

    private fun applyZoomState() {
        val c = cam ?: return
        val z = if (zoomed) prefs.zoomTenths / 10f else 1f
        camHandler.post { c.setZoom(z) }
    }

    /** Sebesség szövegként (pl. "87 km/h"); "-- km/h", ha nincs friss GPS-adat. */
    fun speedText(): String {
        val fresh = SystemClock.elapsedRealtime() - fixAtMs < 3000
        val v = speedKmh
        return if (fresh && v >= 0) "$v km/h" else "-- km/h"
    }

    private fun isPlugged(): Boolean {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    // ------------------------------------------------------------ felvétel

    private fun update() {
        main.removeCallbacks(retry)
        val want = manual ?: powerWant
        if (want && encoder == null) startRecording()
        else if (!want && encoder != null) stopRecording()
        updateNotif()
    }

    // ------------------------------------------------------------ kamera-konfiguráció, melegedés

    /** true = melegedés miatt átmenetileg 1080p. */
    @Volatile private var thermalLow = false

    private fun maxWidth() = if (prefs.res == 1 || thermalLow) 1920 else 3840

    /** A tényleges bitráta (Mbps): „auto” esetén a felbontáshoz igazítva. */
    fun bitrate(): Int {
        val w = cfg?.videoSize?.width ?: 1920
        val b = prefs.bitrateMbps.takeIf { it > 0 } ?: when {
            w >= 3000 -> 40
            w > 1920 -> 24
            else -> 20
        }
        // Melegedés miatt 1080p-n a 4K-s bitráta fölösleges (csak a helyet és a hőt növelné).
        return if (thermalLow && w <= 1920) min(b, 20) else b
    }

    // ------------------------------------------------------------ minőségi fokozatok

    class Preset(val name: String, val res: Int, val mbps: Int, val desc: String)

    /**
     * A négy gomb. A bitráta a beállított érték; a telefon kódolója Full HD-n ennél kb. 20%-kal
     * kevesebbet ír (pl. 20 → kb. 16 Mbit/s, ez a mostani, bevált „Normál”).
     */
    val presets = listOf(
        Preset("Takarékos", 1, 15, "Full HD, ~12 Mbit/s"),
        Preset("Normál", 1, 20, "Full HD, ~16 Mbit/s"),
        Preset("Szép", 0, 40, "4K, ~40 Mbit/s"),
        Preset("Ultra", 0, 55, "4K, ~55 Mbit/s"),
    )

    /** Melyik fokozat az aktív (-1 = egyéni beállítás a Beállításokban). */
    fun activePreset(): Int {
        val br = prefs.bitrateMbps.takeIf { it > 0 } ?: if (prefs.res == 1) 20 else 40
        return presets.indexOfFirst { it.res == prefs.res && it.mbps == br }
    }

    /** Fokozat választása; a felvétel kb. 1–2 mp kieséssel az új beállítással folytatódik. */
    fun setPreset(i: Int) {
        val p = presets.getOrNull(i) ?: return
        if (i == activePreset()) return
        val resChanged = prefs.res != p.res
        prefs.res = p.res
        prefs.bitrateMbps = p.mbps
        if (resChanged) reconfigureCamera() else restartRecording()
    }

    // ------------------------------------------------------------ éjszakai mód

    val nightOn get() = prefs.nightMode == 1

    /** Éjszakai mód be/ki (a felvétel kiesés nélkül folytatódik). Bekapcsolva a következő reggel 8-kor kikapcsol. */
    fun setNight(on: Boolean) {
        prefs.nightMode = if (on) 1 else 0
        if (on) {
            val c = java.util.Calendar.getInstance()
            val now = c.timeInMillis
            c.set(java.util.Calendar.HOUR_OF_DAY, 8)
            c.set(java.util.Calendar.MINUTE, 0)
            c.set(java.util.Calendar.SECOND, 0)
            c.set(java.util.Calendar.MILLISECOND, 0)
            if (c.timeInMillis <= now) c.add(java.util.Calendar.DAY_OF_MONTH, 1)
            prefs.nightOffAt = c.timeInMillis
        }
        refreshCamera()
    }

    /** Éjszakai beállítás változott a Beállításokban. */
    fun refreshCamera() {
        val c = cam ?: return
        camHandler.post { c.refresh() }
    }

    private val nightCheck = object : Runnable {
        override fun run() {
            if (prefs.nightMode == 1 && System.currentTimeMillis() >= prefs.nightOffAt) setNight(false)
            main.postDelayed(this, 60_000L)
        }
    }

    private fun openCameraConfig() {
        try {
            val c = CamConfig.pick(this, prefs.camera, maxWidth())
            cfg = c
            cam = CameraCtl(this, c, prefs, camHandler, this)
            applyZoomState()
        } catch (e: Throwable) {
            cfg = null
            cam = null
            lastError = "kamera: ${e.message}"
        }
    }

    /** Kamera vagy felbontás változott: a kamerát újranyitja, a felvételt újraindítja. */
    fun reconfigureCamera() {
        main.post {
            val wasRec = encoder != null
            stopRecording()
            val old = cam
            cam = null
            camHandler.post { old?.close() }
            openCameraConfig()
            val prev = previewSurface
            val cc = cam
            if (!wasRec && prev != null && cc != null) camHandler.post { cc.set(null, prev) }
            main.postDelayed({ update() }, 1500)
        }
    }

    private val thermalRecover = Runnable {
        if (thermalLow) {
            thermalLow = false
            if (prefs.res == 0) reconfigureCamera()
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { st ->
        if (st >= PowerManager.THERMAL_STATUS_SEVERE) {
            main.removeCallbacks(thermalRecover)
            if (!thermalLow && prefs.thermal == 1) {
                thermalLow = true
                lastError = "a telefon melegszik: átváltás 1080p-re"
                if ((cfg?.videoSize?.width ?: 0) > 1920) reconfigureCamera()
            }
        } else if (st <= PowerManager.THERMAL_STATUS_LIGHT) {
            // 10 perc nyugalom után vissza a teljes felbontásra.
            if (thermalLow) {
                main.removeCallbacks(thermalRecover)
                main.postDelayed(thermalRecover, 10 * 60_000L)
            }
        } else {
            main.removeCallbacks(thermalRecover)
        }
    }

    private fun startRecording() {
        val c = cfg ?: run {
            lastError = lastError ?: "nincs használható kamera"
            return
        }
        val camCtl = cam ?: return
        val flip = prefs.flip == 1
        val enc = try {
            Encoder(
                this, c.mime, c.videoSize.width, c.videoSize.height, 30,
                bitrate() * 1_000_000, prefs.segmentMin * 60_000_000L,
                0, this,
            )
        } catch (e: Throwable) {
            lastError = "kódoló indítása: ${e.message}"
            main.postDelayed(retry, 5000)
            return
        }
        // Felirat (dátum, idő, sebesség) OpenGL-lel; ha nem megy, felirat nélkül vesz fel.
        val ov = try {
            GlOverlay(enc.inputSurface, c.videoSize.width, c.videoSize.height, flip) { overlayText() }
        } catch (e: Throwable) {
            lastError = "felirat nem elérhető: ${e.message}"
            null
        }
        if (ov == null && flip) enc.setRotation(180)
        enc.start()
        encoder = enc
        overlay = ov
        val surf = ov?.inputSurface ?: enc.inputSurface
        recSurface = surf
        recStartMs = SystemClock.elapsedRealtime()
        acquireWakeLock()
        startGps()
        refreshUsage()
        val prev = previewSurface
        camHandler.post { camCtl.set(surf, prev) }
    }

    private fun stopRecording() {
        val enc = encoder ?: return
        val ov = overlay
        encoder = null
        overlay = null
        recSurface = null
        segName = null
        val prev = previewSurface
        val camCtl = cam
        camHandler.post {
            camCtl?.set(null, prev)
            ov?.release()
            enc.finish()
        }
        releaseWakeLock()
        if (previewSurface == null) stopGps()
    }

    /** Beállítás-változás után: újraindítja a felvételt az új értékekkel. */
    fun restartRecording() {
        main.post {
            if (encoder != null) {
                stopRecording()
                main.postDelayed({ update() }, 1500)
            }
        }
    }

    /** Tárhely-adatok frissítése (pl. amikor a képernyő megjelenik). */
    fun refreshStats() {
        main.removeCallbacks(statsRunnable)
        main.post(statsRunnable)
    }

    /** Előnézet a képernyőn (null = nincs). Csak a főszálról hívható. */
    fun setPreview(s: Surface?) {
        previewSurface = s
        if (s != null) startGps() else if (encoder == null) stopGps()
        val e = recSurface
        val camCtl = cam ?: return
        camHandler.post { camCtl.set(e, s) }
    }

    private fun refreshUsage() {
        val cap = prefs.capGb * 1_000_000_000L
        val reserve = 2L * bitrate() * 1_000_000L / 8 * prefs.segmentMin * 60
        val current = segName
        io.execute {
            usage = Storage.enforce(this, cap, reserve, 1_000_000_000L, current)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dashcam:felvetel")
            .also { it.acquire(24 * 60 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null
    }

    // ------------------------------------------------------------ visszajelzések

    override fun onSegmentStarted(name: String) {
        segName = name
        segCount++
        main.post { updateNotif() }
    }

    override fun onSegmentClosed() = refreshUsage()

    override fun onEncoderError(msg: String) {
        lastError = msg
    }

    override fun onEncoderStopped(enc: Encoder, unexpected: Boolean) {
        if (!unexpected) return
        main.post {
            if (encoder === enc) {
                encoder = null
                val ov = overlay
                overlay = null
                recSurface = null
                val prev = previewSurface
                val camCtl = cam
                camHandler.post {
                    camCtl?.set(null, prev)
                    ov?.release()
                }
                releaseWakeLock()
                stopGps()
                main.postDelayed(retry, 2000)
            }
        }
    }

    override fun onCameraError(msg: String) {
        lastError = msg
    }

    override fun onExposure(expNs: Long, iso: Int, luma: Int, manual: Boolean) {
        this.expNs = expNs
        this.iso = iso
        this.luma = luma
        this.manualExp = manual
    }

    // ------------------------------------------------------------ állapot

    private fun shortStatus(): String = when {
        encoder != null && stopAtMs > 0 -> "Felvétel – leáll ${remainingSec()} mp múlva"
        encoder != null -> "● Felvétel folyamatban"
        else -> "Készenlét – töltőre vár"
    }

    private fun remainingSec() = ((stopAtMs - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)

    fun statusText(): String = buildString {
        appendLine(shortStatus())
        val m = manual
        appendLine("Töltő: ${if (powerOn) "csatlakoztatva" else "nincs"}" +
            when (m) { true -> " (kézzel indítva)"; false -> " (kézzel leállítva)"; null -> "" })
        cfg?.let { c ->
            appendLine("Kamera ${c.id}${if (c.back == 1) " (ultraszéles)" else ""}: ${c.videoSize.width}x${c.videoSize.height}, 30 fps, ${c.codecName}, ${bitrate()} Mbps" +
                (if (c.ois) ", optikai stabilizálás" else "") + (if (thermalLow) " – MELEGEDÉS MIATT CSÖKKENTVE" else ""))
        }
        val ap = activePreset()
        append("Fokozat: ${presets.getOrNull(ap)?.let { "${it.name} (${it.desc})" } ?: "egyéni"}")
        if (nightOn) {
            val off = SimpleDateFormat("HH:mm", Locale.US).format(Date(prefs.nightOffAt))
            val c = cfg
            val tone = when {
                prefs.nightTone == 0 -> "ki"
                c != null && !c.toneCurve -> "a kamera nem támogatja"
                prefs.nightTone == 2 -> "erős"
                else -> "enyhe"
            }
            append(String.format(Locale.US, " | ÉJSZAKAI MÓD (%+.1f EV, tónusgörbe: %s, kikapcsol: %s)",
                prefs.nightEvTenths / 10.0, tone, off))
            if (cam?.awbHeld == true) append(" – színek rögzítve")
        }
        if (cam?.backlightActive == true) append(" | SZEMBEFÉNY-KOMPENZÁCIÓ")
        appendLine()
        if (encoder != null) {
            val sec = (SystemClock.elapsedRealtime() - recStartMs) / 1000
            appendLine("Felvétel ideje: ${sec / 60} perc ${sec % 60} mp, szegmensek: $segCount")
            segName?.let { appendLine("Fájl: $it") }
        }
        if (expNs > 0) {
            appendLine("Expozíció: ${if (manualExp) "saját szabályozás" else "kamera-automatika"}, " +
                "1/${(1e9 / expNs).toInt()} s, ISO $iso, fényerő $luma")
        }
        usage?.let { u ->
            appendLine(String.format(Locale.US, "Tárhely: %d fájl, %.1f / %d GB, a telefonon szabad: %.1f GB",
                u.files, u.bytes / 1e9, prefs.capGb, u.freeBytes / 1e9))
        }
        lastError?.let { appendLine("Utolsó hiba: $it") }
    }

    private fun buildNotif(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, DashActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Dashcam")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotif() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif(shortStatus()))
        } catch (_: Throwable) {}
    }
}
