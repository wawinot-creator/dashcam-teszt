package hu.dashcam.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.view.Surface

/**
 * H.265/H.264 kódoló állandó bitrátával; a kimenetet [segmentUs] hosszú MP4-fájlokra
 * vágja, mindig kulcsképkockánál, így a szegmensek között nincs kiesés.
 */
class Encoder(
    private val ctx: Context,
    mime: String, w: Int, h: Int, fps: Int, bitrate: Int,
    private val segmentUs: Long,
    private var rotation: Int,
    private val listener: Listener,
) {
    interface Listener {
        fun onSegmentStarted(name: String)
        fun onSegmentClosed()
        fun onEncoderError(msg: String)
        fun onEncoderStopped(enc: Encoder, unexpected: Boolean)
    }

    private val codec = MediaCodec.createEncoderByType(mime)
    val inputSurface: Surface
    @Volatile private var finishAt = 0L
    private var muxer: MediaMuxer? = null
    private var out: Storage.Out? = null
    private var track = -1
    private var segStart = 0L
    private var format: MediaFormat? = null

    init {
        try {
            val f = MediaFormat.createVideoFormat(mime, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Állandó bitráta, ha a kódoló tudja (pl. a Samsung Exynos csak változót ismer).
            val cbrOk = try {
                codec.codecInfo.getCapabilitiesForType(mime).encoderCapabilities
                    .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            } catch (_: Throwable) { false }
            f.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (cbrOk) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
        } catch (e: Throwable) {
            try { codec.release() } catch (_: Throwable) {}
            throw e
        }
    }

    /** A videó forgatási jelzése (csak indítás előtt). */
    fun setRotation(deg: Int) {
        rotation = deg
    }

    fun start() {
        codec.start()
        Thread({ drain() }, "dashcam-kodolo").start()
    }

    /** Lezárja a felvételt (a folyamatban lévő fájlt rendesen befejezi). */
    fun finish() {
        if (finishAt != 0L) return
        finishAt = SystemClock.elapsedRealtime()
        try { codec.signalEndOfInputStream() } catch (_: Throwable) {}
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var unexpected = false
        try {
            while (true) {
                if (finishAt != 0L && SystemClock.elapsedRealtime() - finishAt > 3000) break
                val idx = codec.dequeueOutputBuffer(info, 100_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    format = codec.outputFormat
                    continue
                }
                if (idx < 0) continue
                val buf = codec.getOutputBuffer(idx)
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                if (info.size > 0 && buf != null && format != null) {
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val pts = info.presentationTimeUs
                    if (muxer == null) {
                        if (key) openSegment(pts)
                    } else if (key && pts - segStart >= segmentUs) {
                        closeSegment()
                        openSegment(pts)
                    }
                    muxer?.let { m ->
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        m.writeSampleData(track, buf, info)
                    }
                }
                codec.releaseOutputBuffer(idx, false)
                if (eos) break
            }
        } catch (e: Throwable) {
            unexpected = finishAt == 0L
            listener.onEncoderError("kódoló/fájlírás: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            closeSegment()
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
            try { inputSurface.release() } catch (_: Throwable) {}
            listener.onEncoderStopped(this, unexpected)
        }
    }

    private fun openSegment(pts: Long) {
        val o = Storage.newSegment(ctx)
        if (o == null) {
            listener.onEncoderError("nem sikerült új videófájlt létrehozni")
            return
        }
        try {
            val m = MediaMuxer(o.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(rotation)
            track = m.addTrack(format!!)
            m.start()
            muxer = m
            out = o
            segStart = pts
            listener.onSegmentStarted(o.name)
        } catch (e: Throwable) {
            try { o.pfd.close() } catch (_: Throwable) {}
            Storage.delete(ctx, o.uri)
            listener.onEncoderError("fájl megnyitása: ${e.message}")
        }
    }

    private fun closeSegment() {
        val m = muxer ?: return
        val o = out
        muxer = null
        out = null
        var ok = true
        try { m.stop() } catch (_: Throwable) { ok = false }
        try { m.release() } catch (_: Throwable) {}
        try { o?.pfd?.close() } catch (_: Throwable) {}
        if (!ok && o != null) Storage.delete(ctx, o.uri)
        listener.onSegmentClosed()
    }
}
