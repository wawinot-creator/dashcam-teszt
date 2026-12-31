package hu.dashcam.app

import android.content.Context

/** A felhasználói beállítások (a telefonon tárolva). */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("dashcam", Context.MODE_PRIVATE)

    private fun int(key: String, def: Int) = p.getInt(key, def)
    private fun put(key: String, v: Int) = p.edit().putInt(key, v).apply()
    private fun long(key: String, def: Long) = p.getLong(key, def)
    private fun putLong(key: String, v: Long) = p.edit().putLong(key, v).apply()

    /** Szegmens hossza percben. */
    var segmentMin: Int get() = int("seg", 2); set(v) = put("seg", v)
    /** Tárhelykeret GB-ban. */
    var capGb: Int get() = int("cap", 40); set(v) = put("cap", v)
    /** Utófelvétel a töltő leválasztása után (a fix 5 mp-en felül), másodperc. */
    var postRecordSec: Int get() = int("post", 30); set(v) = put("post", v)
    /** Videó bitráta, Mbps. */
    var bitrateMbps: Int get() = int("br2", 0); set(v) = put("br2", v)
    /** Kamera: 0 = fő (széles), 1 = ultraszéles. */
    var camera: Int get() = int("cam", 0); set(v) = put("cam", v)
    /** Felbontás: 0 = legnagyobb (4K), 1 = 1080p. */
    var res: Int get() = int("res", 1); set(v) = put("res", v)
    /** 1 = melegedéskor magától 1080p-re vált. */
    var thermal: Int get() = int("therm", 1); set(v) = put("therm", v)
    /** Cél záridő: 1/x s. */
    var shutterDen: Int get() = int("sh", 100); set(v) = put("sh", v)
    /** Leghosszabb engedett záridő sötétben: 1/x s. */
    var maxShutterDen: Int get() = int("shmax2", 100); set(v) = put("shmax2", v)
    /** Éjszakai célfényerő (0–255 átlag); nappal 110. Kisebb = sötétebb, de kevésbé beégő kép. */
    var nightTarget: Int get() = int("night", 85); set(v) = put("night", v)
    /** 1 = fix fókusz (kb. 5 m), 0 = folyamatos autofókusz. */
    var focusFix: Int get() = int("ffix", 1); set(v) = put("ffix", v)
    /** 1 = felvétel közben 15 mp után sötét képernyő (kevesebb hő); érintésre visszajön. */
    var dimHud: Int get() = int("hud", 1); set(v) = put("hud", v)
    /** 1 = villogásmentes záridő (10 ms többszörösei) LED/lámpafénynél. */
    var antiFlicker: Int get() = int("flick", 1); set(v) = put("flick", v)
    /** 1 = csúcsfény-védelem (fényszórók, rendszám ne égjen ki). */
    var highlight: Int get() = int("hl", 1); set(v) = put("hl", v)
    /** Legnagyobb ISO. */
    /** Legnagyobb ISO; 0 = automatikus (optikai stabilizátoros, jobb kamerán 1600, egyébként 3200). */
    var maxIso: Int get() = int("iso3", 0); set(v) = put("iso3", v)
    /** A zoom gomb nagyítása tizedekben (20 = 2×). */
    var zoomTenths: Int get() = int("zoom", 20); set(v) = put("zoom", v)
    /** Fényerő-korrekció tized EV-ben. */
    var evTenths: Int get() = int("ev", 0); set(v) = put("ev", v)
    /** 1 = kép elforgatása 180°-kal (fejjel lefelé rögzített telefon). */
    var flip: Int get() = int("flip", 0); set(v) = put("flip", v)
    /** Éjszakai mód (kézi gomb): 1 = be. */
    var nightMode: Int get() = int("nm", 0); set(v) = put("nm", v)
    /** Mikor kapcsoljon ki magától az éjszakai mód (epoch ms; a bekapcsolás utáni első reggel 8 óra). */
    var nightOffAt: Long get() = long("nmoff", 0L); set(v) = putLong("nmoff", v)
    /** Éjszakai módban a fényerő-korrekció, tized EV (alap: -1,0 EV). */
    var nightEvTenths: Int get() = int("nev", -10); set(v) = put("nev", v)
    /** Éjszakai tónusgörbe: 0 = ki, 1 = enyhe, 2 = erős (a csúcsfényeket lágyan összenyomja). */
    var nightTone: Int get() = int("tone", 1); set(v) = put("tone", v)
    /** 1 = éjszakai módban a fehéregyensúly nem ugrik el a szembejövő fényszórótól. */
    var nightAwb: Int get() = int("nawb", 1); set(v) = put("nawb", v)
    /** 1 = szembefény-kompenzáció nappal (ha a nap kiégeti a képet és az út sötét). */
    var backlight: Int get() = int("bl", 1); set(v) = put("bl", v)
    /** 1 = indulás a telefon bekapcsolása után. */
    var autoStart: Int get() = int("auto", 1); set(v) = put("auto", v)
}
