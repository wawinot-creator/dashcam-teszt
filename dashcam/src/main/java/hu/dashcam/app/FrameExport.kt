package hu.dashcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Teljes felbontású állóképek egy videóból (Pictures/DashcamKepek), hogy kis
 * fájlokban is meg lehessen osztani a képminőséget (rendszám, élesség).
 */
object FrameExport {
    const val DIR = "Pictures/DashcamKepek/"

    /** @return a mentett képek száma. [progress]: (kész, összes). */
    fun export(ctx: Context, video: Uri, progress: (Int, Int) -> Unit): Int {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, video)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0) return 0
            // Rövid videónál másodpercenként egy kép, hosszabbnál 20 kép egyenletesen.
            val n = (durMs / 1000).toInt().coerceIn(1, 20)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            var saved = 0
            for (k in 0 until n) {
                progress(k, n)
                val tUs = (durMs * 1000L) * (2 * k + 1) / (2 * n)
                val bmp = mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                try {
                    if (save(ctx, bmp, "kep_${stamp}_${"%02d".format(k + 1)}_${tUs / 1_000_000}s.jpg")) saved++
                } finally {
                    bmp.recycle()
                }
            }
            progress(n, n)
            return saved
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
        }
    }

    private fun save(ctx: Context, bmp: Bitmap, name: String): Boolean {
        val cr = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, DIR)
        }
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return false
        return try {
            cr.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) } == true
        } catch (_: Throwable) {
            try { cr.delete(uri, null, null) } catch (_: Throwable) {}
            false
        }
    }
}
