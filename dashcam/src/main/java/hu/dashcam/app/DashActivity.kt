package hu.dashcam.app

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

private const val REQ_VIDEO = 41

/** A képernyő: előnézet a telefon beállításához, állapot, gombok, beállítások. */
class DashActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var texture: AspectTextureView
    private lateinit var status: TextView
    private lateinit var settingsBox: LinearLayout
    private var resumed = false
    private var previewFor: RecorderService? = null
    private var previewSize: android.util.Size? = null
    private var keepOn = false
    private lateinit var ovTime: TextView
    private lateinit var ovSpeed: TextView
    private lateinit var hud: FrameLayout
    private val presetBtns = mutableListOf<Button>()
    private lateinit var nightBtn: Button
    private lateinit var hudNightBtn: Button

    private fun roundBg(fill: Int, stroke: Int) = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(fill)
        setStroke(dp(2), stroke)
    }

    /** Nagy éjszakai gomb (be/ki). */
    private fun nightButton() = Button(this).apply {
        isAllCaps = false
        textSize = 18f
        setTextColor(Color.WHITE)
        setOnClickListener {
            // A sötét képernyőn átkapcsolás után sötét marad (éjjel ne vakítson).
            if (hud.visibility != View.VISIBLE) lastTouchMs = android.os.SystemClock.elapsedRealtime()
            val s = Dash.service ?: return@setOnClickListener
            s.setNight(!s.nightOn)
            updateModeButtons()
        }
    }

    private fun updateModeButtons() {
        val s = Dash.service
        val on = s?.nightOn == true
        val off = SimpleDateFormat("H:mm", Locale.US).format(Date(prefs.nightOffAt))
        for (b in listOf(nightBtn, hudNightBtn)) {
            b.text = if (on) "🌙 ÉJSZAKAI MÓD: BE\n(kikapcsol $off-kor)" else "☀ Éjszakai mód: ki"
            b.background = if (on) roundBg(Color.rgb(40, 50, 120), Color.rgb(150, 170, 255))
            else roundBg(Color.rgb(40, 40, 40), Color.rgb(120, 120, 120))
        }
        hudNightBtn.setTextColor(if (on) Color.rgb(150, 160, 210) else Color.rgb(110, 110, 110))
        val act = s?.activePreset() ?: -1
        presetBtns.forEachIndexed { i, b ->
            b.background = if (i == act) roundBg(Color.rgb(20, 110, 50), Color.rgb(120, 230, 150))
            else roundBg(Color.rgb(40, 40, 40), Color.rgb(100, 100, 100))
        }
    }
    private lateinit var hudText: TextView
    private var lastTouchMs = android.os.SystemClock.elapsedRealtime()
    private val ovFmt = SimpleDateFormat("yy.MM.dd. HH:mm:ss", Locale.US)
    private val ovTick = object : Runnable {
        override fun run() {
            ovTime.text = ovFmt.format(Date())
            ovSpeed.text = Dash.service?.speedText() ?: "-- km/h"
            if (hud.visibility == View.VISIBLE) hudText.text = "● REC   ${ovTime.text}   ${ovSpeed.text}\n(érintsd meg a képernyőt)"
            main.postDelayed(this, 250)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        // Zárolt képernyő fölött is megjelenik, és bekapcsolja a képernyőt.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        applyOrientation()
        buildUi()
        handleWake(intent)

        val need = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startDash() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWake(intent)
        if (hasCamera()) startDash()
    }

    // ------------------------------------------------------------ állóképek exportja

    private lateinit var exportBtn: Button
    private var exporting = false

    private fun pickVideo() {
        if (exporting) return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        try { startActivityForResult(i, REQ_VIDEO) } catch (_: Throwable) {}
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQ_VIDEO || resultCode != RESULT_OK || uri == null) return
        exporting = true
        val ui = Handler(Looper.getMainLooper())
        Thread({
            val n = try {
                FrameExport.export(this, uri) { done, all -> ui.post { exportBtn.text = "Képek mentése: $done / $all…" } }
            } catch (_: Throwable) { -1 }
            ui.post {
                exporting = false
                exportBtn.text = "Állóképek mentése egy videóból (megosztáshoz)"
                android.widget.Toast.makeText(this,
                    if (n > 0) "$n kép mentve: Galéria → Pictures/DashcamKepek" else "Nem sikerült képet menteni",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }, "kepexport").start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasCamera()) startDash()
    }

    /** Töltésre ébresztés: a sima (elhúzós) zárolást feloldja. */
    private fun handleWake(i: Intent?) {
        if (i?.getBooleanExtra("wake", false) != true) return
        i.removeExtra("wake")
        try {
            getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, null)
        } catch (_: Throwable) {}
    }

    private fun hasCamera() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startDash() {
        startForegroundService(Intent(this, RecorderService::class.java))
        if (intent?.getBooleanExtra("autostart", false) == true) {
            intent?.removeExtra("autostart")
            main.postDelayed({ moveTaskToBack(true) }, 4000)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Dash.service?.refreshStats()
        main.post(tick)
        main.post(ovTick)
    }

    override fun onPause() {
        resumed = false
        main.removeCallbacks(tick)
        main.removeCallbacks(ovTick)
        syncPreview()
        super.onPause()
    }

    private fun applyOrientation() {
        requestedOrientation = if (prefs.flip == 1) ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }

    // ------------------------------------------------------------ felület

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }
        val frame = FrameLayout(this)
        // Az előnézet és fölötte (a kép tetején) ugyanaz a felirat, mint a videón.
        val inner = FrameLayout(this)
        texture = AspectTextureView(this)
        inner.addView(texture, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        fun label(gravity: Int) = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            inner.addView(this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or gravity))
        }
        ovTime = label(Gravity.START)
        ovSpeed = label(Gravity.END)
        frame.addView(inner, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(frame, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.5f))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // Négy minőségi gomb egymás mellett, alattuk a nagy éjszakai gomb.
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val names = listOf("Takarékos\n~12 Mbit", "Normál\n~16 Mbit", "Szép\n4K 40", "Ultra\n4K 55")
        names.forEachIndexed { i, n ->
            val b = Button(this).apply {
                text = n
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(dp(2), dp(4), dp(2), dp(4))
                setOnClickListener { Dash.service?.setPreset(i); updateModeButtons() }
            }
            presetBtns += b
            row.addView(b, LinearLayout.LayoutParams(0, dp(58), 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        col.addView(row)
        nightBtn = nightButton()
        col.addView(nightBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)).apply {
            setMargins(dp(2), dp(8), dp(2), dp(8))
        })
        status = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        col.addView(status)
        fun btn(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
            col.addView(this)
        }
        btn("▶ Felvétel indítása most") { send(RecorderService.ACTION_START) }
        btn("■ Felvétel leállítása") { send(RecorderService.ACTION_STOP) }
        btn("Beállítások ▾") { settingsBox.visibility = if (settingsBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        settingsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        col.addView(settingsBox)
        buildSettings()
        exportBtn = btn("Állóképek mentése egy videóból (megosztáshoz)") { pickVideo() }
        btn("Akkumulátor-optimalizálás kikapcsolása") { askBatteryExemption() }
        btn("Indulás és ébresztés: engedély") { askOverlay() }
        btn("Kilépés (a dashcam leáll)") {
            send(RecorderService.ACTION_QUIT)
            finishAndRemoveTask()
        }
        val scroll = ScrollView(this).apply { addView(col) }
        root.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        // Sötét „HUD” felvétel közben: fekete képernyő, minimális fényerő, kevés szöveg.
        hud = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        hudText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(90, 90, 90))
            gravity = Gravity.CENTER
        }
        hud.addView(hudText, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        // A sötét képernyőn is ott az éjszakai gomb (fent középen); máshol érintve visszajön a kép.
        hudNightBtn = nightButton()
        hud.addView(hudNightBtn, FrameLayout.LayoutParams(dp(260), dp(72), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(24) })
        hud.setOnClickListener {
            lastTouchMs = android.os.SystemClock.elapsedRealtime()
            setHud(false)
        }
        val outer = FrameLayout(this)
        outer.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        outer.addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(outer)

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = syncPreview()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = configureTransform()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                previewFor?.setPreview(null)
                previewFor = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private class Opt(
        val label: String, val values: List<Int>, val fmt: (Int) -> String,
        val get: () -> Int, val set: (Int) -> Unit, val restart: Boolean = false,
    )

    private val settingLabels = mutableListOf<() -> Unit>()

    private fun buildSettings() {
        val opts = listOf(
            Opt("Szegmens", listOf(1, 2, 3), { "$it perc" }, { prefs.segmentMin }, { prefs.segmentMin = it }, true),
            Opt("Tárhelykeret", listOf(10, 20, 30, 40, 50, 60, 80, 100), { "$it GB" }, { prefs.capGb }, { prefs.capGb = it }),
            Opt("Utófelvétel (az 5 mp-en felül)", listOf(0, 30, 60), { "$it mp" }, { prefs.postRecordSec }, { prefs.postRecordSec = it }),
            Opt("Kamera", listOf(0, 1), { if (it == 1) "ultraszéles" else "fő (széles)" }, { prefs.camera }, {
                prefs.camera = it
                Dash.service?.reconfigureCamera()
            }),
            Opt("Felbontás", listOf(0, 1), { if (it == 1) "1080p" else "legnagyobb (4K)" }, { prefs.res }, {
                prefs.res = it
                Dash.service?.reconfigureCamera()
            }),
            Opt("Fókusz", listOf(1, 0), { if (it == 1) "fix (2,5 m – végtelen)" else "automata" }, { prefs.focusFix }, {
                prefs.focusFix = it
                Dash.service?.reconfigureCamera()
            }),
            Opt("Sötét képernyő felvétel közben", listOf(1, 0), { if (it == 1) "igen (15 mp után)" else "nem" }, { prefs.dimHud }, { prefs.dimHud = it }),
            Opt("Melegedésnél 1080p-re vált", listOf(1, 0), { if (it == 1) "igen" else "nem" }, { prefs.thermal }, { prefs.thermal = it }),
            Opt("Bitráta", listOf(0, 12, 15, 16, 20, 24, 30, 40, 50, 55, 60), { if (it == 0) "auto" else "$it Mbps" }, { prefs.bitrateMbps }, { prefs.bitrateMbps = it }, true),
            Opt("Villogásmentes záridő (LED)", listOf(1, 0), { if (it == 1) "be" else "ki" }, { prefs.antiFlicker }, { prefs.antiFlicker = it }),
            Opt("Záridő (1/100 = villogásmentes)", listOf(50, 100, 200, 500), { "1/$it s" }, { prefs.shutterDen }, { prefs.shutterDen = it }),
            Opt("Leghosszabb záridő sötétben", listOf(30, 50, 100), { "1/$it s" }, { prefs.maxShutterDen }, { prefs.maxShutterDen = it }),
            Opt("Legnagyobb ISO", listOf(0, 800, 1200, 1600, 2500, 3200), { if (it == 0) "auto" else "$it" }, { prefs.maxIso }, { prefs.maxIso = it }),
            Opt("Éjszakai fényerő (automatikus sötétítés)", listOf(40, 50, 60, 70, 85, 100, 110), { "$it" }, { prefs.nightTarget }, { prefs.nightTarget = it }),
            Opt("Csúcsfény-védelem", listOf(1, 0), { if (it == 1) "be" else "ki" }, { prefs.highlight }, { prefs.highlight = it }),
            Opt("Fényerő-korrekció (mindig)", listOf(-20, -15, -12, -10, -7, -5, -3, 0, 3, 5, 10), { String.format("%+.1f EV", it / 10.0) }, { prefs.evTenths }, {
                prefs.evTenths = it
                Dash.service?.refreshCamera()
            }),
            Opt("Éjszakai mód: fényerő", listOf(-5, -7, -10, -12, -15, -20), { String.format("%+.1f EV", it / 10.0) }, { prefs.nightEvTenths }, {
                prefs.nightEvTenths = it
                Dash.service?.refreshCamera()
            }),
            Opt("Éjszakai mód: tónusgörbe (rendszám ne égjen ki)", listOf(0, 1, 2), { listOf("ki", "enyhe", "erős")[it] }, { prefs.nightTone }, {
                prefs.nightTone = it
                Dash.service?.refreshCamera()
            }),
            Opt("Éjszakai mód: színek rögzítése szembejövő fénynél", listOf(1, 0), { if (it == 1) "be" else "ki" }, { prefs.nightAwb }, {
                prefs.nightAwb = it
                Dash.service?.refreshCamera()
            }),
            Opt("Szembefény-kompenzáció (nappal, erős napnál)", listOf(1, 0), { if (it == 1) "be" else "ki" }, { prefs.backlight }, { prefs.backlight = it }),
            Opt("Kép elforgatása 180°", listOf(0, 1), { if (it == 1) "igen" else "nem" }, { prefs.flip }, {
                prefs.flip = it
                applyOrientation()
            }, true),
            Opt("Indulás a telefon bekapcsolásakor", listOf(1, 0), { if (it == 1) "igen" else "nem" }, { prefs.autoStart }, { prefs.autoStart = it }),
        )
        for (o in opts) {
            val b = Button(this).apply { isAllCaps = false; textSize = 13f }
            fun label() { b.text = "${o.label}: ${o.fmt(o.get())}" }
            label()
            settingLabels += { label() }
            b.setOnClickListener {
                val i = o.values.indexOf(o.get())
                o.set(o.values[(i + 1) % o.values.size])
                label()
                if (o.restart) Dash.service?.restartRecording()
            }
            settingsBox.addView(b)
        }
    }

    private fun send(action: String) {
        startForegroundService(Intent(this, RecorderService::class.java).setAction(action))
    }

    private fun askBatteryExemption() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun askOverlay() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    private fun setHud(on: Boolean) {
        if ((hud.visibility == View.VISIBLE) == on) return
        hud.visibility = if (on) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (hud.visibility != View.VISIBLE) lastTouchMs = android.os.SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    private fun refresh() {
        val svc = Dash.service
        // Felvétel közben a képernyő ébren marad; utána a rendszer időkorlátja érvényes.
        val rec = svc?.isRecording == true
        if (rec != keepOn) {
            keepOn = rec
            if (rec) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val idle = android.os.SystemClock.elapsedRealtime() - lastTouchMs > 15_000
        setHud(rec && idle && prefs.dimHud == 1)
        updateModeButtons()
        if (settingsBox.visibility == View.VISIBLE) settingLabels.forEach { it() }
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val overlay = Settings.canDrawOverlays(this)
        status.text = buildString {
            if (!hasCamera()) appendLine("Nincs kamera-engedély! Beállítások → Alkalmazások → Dashcam → Engedélyek.")
            append(svc?.statusText() ?: "A dashcam szolgáltatás nem fut.\n")
            if (!battery) appendLine("⚠ Akkumulátor-optimalizálás be van kapcsolva (lent kikapcsolható)")
            if (!overlay) appendLine("⚠ Az automatikus induláshoz és a töltéskori ébresztéshez engedély kell (lent)")
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                appendLine("⚠ Nincs helyengedély: a sebesség nem kerül a videóra")
            }
        }
        syncPreview()
    }

    // ------------------------------------------------------------ előnézet

    private fun syncPreview() {
        val svc = Dash.service
        val ps = svc?.cfg?.previewSize
        val want = resumed && texture.isAvailable && svc != null && ps != null
        if (want && previewFor !== svc) {
            previewFor?.setPreview(null)
            val st = texture.surfaceTexture ?: return
            st.setDefaultBufferSize(ps!!.width, ps.height)
            previewSize = ps
            texture.setAspect(ps.width, ps.height)
            svc!!.setPreview(Surface(st))
            previewFor = svc
            configureTransform()
        } else if (!want && previewFor != null) {
            previewFor?.setPreview(null)
            previewFor = null
        }
    }

    /** Az előnézet elforgatása fekvő képernyőhöz (a Camera2 mintakód alapján). */
    private fun configureTransform() {
        val ps = previewSize ?: return
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val rotation = display?.rotation ?: Surface.ROTATION_90
        val m = Matrix()
        val viewRect = RectF(0f, 0f, vw, vh)
        val bufferRect = RectF(0f, 0f, ps.height.toFloat(), ps.width.toFloat())
        val cx = viewRect.centerX()
        val cy = viewRect.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
            m.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(vh / ps.height, vw / ps.width)
            m.postScale(scale, scale, cx, cy)
            m.postRotate(90f * (rotation - 2), cx, cy)
        } else if (rotation == Surface.ROTATION_180) {
            m.postRotate(180f, cx, cy)
        }
        texture.setTransform(m)
    }
}

/** Képarány-tartó TextureView. */
class AspectTextureView(ctx: Context) : TextureView(ctx) {
    private var rw = 0
    private var rh = 0

    fun setAspect(w: Int, h: Int) {
        if (w == rw && h == rh) return
        rw = w
        rh = h
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (rw == 0 || rh == 0 || w == 0 || h == 0) {
            setMeasuredDimension(w, h)
            return
        }
        if (w.toLong() * rh < h.toLong() * rw) setMeasuredDimension(w, (w.toLong() * rh / rw).toInt())
        else setMeasuredDimension((h.toLong() * rw / rh).toInt(), h)
    }
}

/** A telefon bekapcsolása (vagy app-frissítés) után elindítja a dashcamet. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Prefs(ctx).autoStart != 1) return
        val i = Intent(ctx, DashActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("autostart", true)
        try { ctx.startActivity(i) } catch (_: Throwable) {}
    }
}
