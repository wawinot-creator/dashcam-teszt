package hu.dashcam.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import java.util.Locale
import java.util.concurrent.Executors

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

    private val powerOff = Runnable {
        powerWant = false
        stopAtMs = 0
        update()
    }
    private val retry = Runnable { update() }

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
        startForeground(NOTIF_ID, buildNotif("Indul…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)

        try {
            val c = CamConfig.pick(this)
            cfg = c
            cam = CameraCtl(this, c, prefs, camHandler, this)
        } catch (e: Throwable) {
            lastError = "kamera: ${e.message}"
        }

        val f = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(powerReceiver, f)

        powerOn = isPlugged()
        powerWant = powerOn
        refreshUsage()
        update()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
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
        try { unregisterReceiver(powerReceiver) } catch (_: Throwable) {}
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

    private fun startRecording() {
        val c = cfg ?: run {
            lastError = lastError ?: "nincs használható kamera"
            return
        }
        val camCtl = cam ?: return
        val enc = try {
            Encoder(
                this, c.mime, c.videoSize.width, c.videoSize.height, 30,
                prefs.bitrateMbps * 1_000_000, prefs.segmentMin * 60_000_000L,
                if (prefs.flip == 1) 180 else 0, this,
            ).also { it.start() }
        } catch (e: Throwable) {
            lastError = "kódoló indítása: ${e.message}"
            main.postDelayed(retry, 5000)
            return
        }
        encoder = enc
        recStartMs = SystemClock.elapsedRealtime()
        acquireWakeLock()
        refreshUsage()
        val surf = enc.inputSurface
        val prev = previewSurface
        camHandler.post { camCtl.set(surf, prev) }
    }

    private fun stopRecording() {
        val enc = encoder ?: return
        encoder = null
        segName = null
        val prev = previewSurface
        val camCtl = cam
        camHandler.post {
            camCtl?.set(null, prev)
            enc.finish()
        }
        releaseWakeLock()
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

    /** Előnézet a képernyőn (null = nincs). Csak a főszálról hívható. */
    fun setPreview(s: Surface?) {
        previewSurface = s
        val e = encoder?.inputSurface
        val camCtl = cam ?: return
        camHandler.post { camCtl.set(e, s) }
    }

    private fun refreshUsage() {
        val cap = prefs.capGb * 1_000_000_000L
        val reserve = 2L * prefs.bitrateMbps * 1_000_000L / 8 * prefs.segmentMin * 60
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
                val prev = previewSurface
                val camCtl = cam
                camHandler.post { camCtl?.set(null, prev) }
                releaseWakeLock()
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
            appendLine("Kamera ${c.id}: ${c.videoSize.width}x${c.videoSize.height}, 30 fps, ${c.codecName}, ${prefs.bitrateMbps} Mbps")
        }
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
