package hu.dashcam.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Videófájlok a Movies/Dashcam mappában (a Galériában is látszanak). */
object Storage {
    const val DIR = "Movies/Dashcam/"

    class Out(val uri: Uri, val pfd: ParcelFileDescriptor, val name: String)
    class Item(val uri: Uri, val name: String, val size: Long)
    class Usage(val files: Int, val bytes: Long, val freeBytes: Long)

    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun newSegment(ctx: Context): Out? {
        val cr = ctx.contentResolver
        return try {
            val name = "dashcam_${synchronized(fmt) { fmt.format(Date()) }}.mp4"
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, DIR)
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            }
            val uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return null
            val pfd = cr.openFileDescriptor(uri, "rw")
            if (pfd == null) {
                delete(ctx, uri)
                return null
            }
            Out(uri, pfd, name)
        } catch (_: Throwable) {
            null
        }
    }

    fun delete(ctx: Context, uri: Uri): Boolean =
        try { ctx.contentResolver.delete(uri, null, null) > 0 } catch (_: Throwable) { false }

    /** A dashcam-fájlok a legrégebbitől a legújabbig. */
    fun list(ctx: Context): List<Item> {
        val res = mutableListOf<Item>()
        val proj = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE)
        try {
            ctx.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj,
                // Csak a saját mappa (pontos egyezés), csak az app által készített fájlok,
                // és csak a "dashcam_" kezdetű nevek. Más fájlhoz nem nyúl.
                "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND " +
                    "${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND " +
                    "${MediaStore.Video.Media.DISPLAY_NAME} LIKE 'dashcam\\_%' ESCAPE '\\'",
                arrayOf(DIR, ctx.packageName),
                "${MediaStore.Video.Media.DISPLAY_NAME} ASC",
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                while (c.moveToNext()) {
                    val uri = Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, c.getLong(iId).toString())
                    res += Item(uri, c.getString(iName) ?: "", c.getLong(iSize))
                }
            }
        } catch (_: Throwable) {}
        return res
    }

    @Suppress("DEPRECATION")
    fun freeBytes(): Long = try { StatFs(Environment.getExternalStorageDirectory().path).availableBytes } catch (_: Throwable) { Long.MAX_VALUE }

    /** Csak összesít (nem töröl). */
    fun usage(ctx: Context): Usage {
        val items = list(ctx)
        return Usage(items.size, items.sumOf { it.size }, freeBytes())
    }

    /**
     * Törli a legrégebbi fájlokat, amíg (foglalt + tartalék) a kereten belül nincs,
     * és a telefonon marad legalább [minFree] szabad hely. A [current] nevű fájlt nem törli.
     */
    fun enforce(ctx: Context, capBytes: Long, reserveBytes: Long, minFree: Long, current: String?): Usage {
        val items = list(ctx)
        var total = items.sumOf { it.size }
        var free = freeBytes()
        var count = items.size
        for (it in items) {
            if (total + reserveBytes <= capBytes && free >= minFree) break
            if (it.name == current) continue
            if (delete(ctx, it.uri)) {
                total -= it.size
                free += it.size
                count--
            }
        }
        return Usage(count, total, free)
    }
}
