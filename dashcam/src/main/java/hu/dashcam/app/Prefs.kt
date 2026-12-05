package hu.dashcam.app

import android.content.Context

/** A felhasználói beállítások (a telefonon tárolva). */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("dashcam", Context.MODE_PRIVATE)

    private fun int(key: String, def: Int) = p.getInt(key, def)
    private fun put(key: String, v: Int) = p.edit().putInt(key, v).apply()

    /** Szegmens hossza percben. */
    var segmentMin: Int get() = int("seg", 2); set(v) = put("seg", v)
    /** Tárhelykeret GB-ban. */
    var capGb: Int get() = int("cap", 40); set(v) = put("cap", v)
    /** Utófelvétel a töltő leválasztása után (a fix 5 mp-en felül), másodperc. */
    var postRecordSec: Int get() = int("post", 30); set(v) = put("post", v)
    /** Videó bitráta, Mbps. */
    var bitrateMbps: Int get() = int("br", 20); set(v) = put("br", v)
    /** Cél záridő: 1/x s. */
    var shutterDen: Int get() = int("sh", 100); set(v) = put("sh", v)
    /** Leghosszabb engedett záridő sötétben: 1/x s. */
    var maxShutterDen: Int get() = int("shmax", 50); set(v) = put("shmax", v)
    /** Legnagyobb ISO. */
    var maxIso: Int get() = int("iso", 3200); set(v) = put("iso", v)
    /** Fényerő-korrekció tized EV-ben. */
    var evTenths: Int get() = int("ev", 0); set(v) = put("ev", v)
    /** 1 = kép elforgatása 180°-kal (fejjel lefelé rögzített telefon). */
    var flip: Int get() = int("flip", 0); set(v) = put("flip", v)
    /** 1 = indulás a telefon bekapcsolása után. */
    var autoStart: Int get() = int("auto", 1); set(v) = put("auto", v)
}
