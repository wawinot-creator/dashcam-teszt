package hu.dashcam.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * A kamera képét OpenGL-lel átmásolja a kódoló bemenetére, és a kép tetejére
 * ráírja a dátumot/időt (bal) és a sebességet (jobb).
 *
 * A kamera a [inputSurface]-re küldi a képet. A kép tájolása a nyers szenzorképé
 * (ugyanaz, mint korábban a közvetlen felvételnél); [flip] = 180°-os forgatás.
 */
class GlOverlay(
    private val outSurface: Surface,
    private val w: Int,
    private val h: Int,
    private val flip: Boolean,
    private val text: () -> Pair<String, String>,
) {
    private val thread = HandlerThread("dashcam-gl").also { it.start() }
    private val handler = Handler(thread.looper)

    lateinit var inputSurface: Surface
        private set

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var st: SurfaceTexture? = null
    private var oesTex = 0
    private var ovTex = 0
    private var progOes = 0
    private var prog2d = 0
    private var released = false

    private val bandH = ((h * 0.06).toInt() / 2 * 2).coerceAtLeast(24)
    private val bitmap = Bitmap.createBitmap(w, bandH, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = bandH * 0.68f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val stroke = Paint(fill).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = bandH * 0.09f
    }
    private var lastText: Pair<String, String>? = null

    private val stMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private val fullPos = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val fullTex = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    private val ovBottom = 1f - 2f * bandH / h
    private val ovPos = floats(-1f, ovBottom, 1f, ovBottom, -1f, 1f, 1f, 1f)
    private val ovTexC = floats(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

    init {
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        handler.post {
            try { setup() } catch (e: Throwable) { err = e }
            latch.countDown()
        }
        val ok = latch.await(3, TimeUnit.SECONDS)
        if (!ok || err != null) {
            release()
            throw IllegalStateException("OpenGL indítása: ${err?.message ?: "időtúllépés"}")
        }
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], outSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }

        progOes = program(VERTEX, FRAG_OES)
        prog2d = program(VERTEX, FRAG_2D)
        val t = IntArray(2)
        GLES20.glGenTextures(2, t, 0)
        oesTex = t[0]
        ovTex = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTex)
        texParams(GLES20.GL_TEXTURE_2D)

        val s = SurfaceTexture(oesTex)
        s.setDefaultBufferSize(w, h)
        s.setOnFrameAvailableListener({ draw() }, handler)
        st = s
        inputSurface = Surface(s)
    }

    private fun texParams(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun draw() {
        val s = st ?: return
        if (released) return
        try {
            s.updateTexImage()
            s.getTransformMatrix(stMatrix)
            cameraMatrix()
            updateOverlay()

            GLES20.glViewport(0, 0, w, h)
            GLES20.glDisable(GLES20.GL_BLEND)
            quad(progOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, texMatrix, fullPos, fullTex)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            quad(prog2d, GLES20.GL_TEXTURE_2D, ovTex, identity, ovPos, ovTexC)
            GLES20.glDisable(GLES20.GL_BLEND)

            EGLExt.eglPresentationTimeANDROID(display, eglSurface, s.timestamp)
            EGL14.eglSwapBuffers(display, eglSurface)
        } catch (_: Throwable) {
        }
    }

    /**
     * A SurfaceTexture mátrixa a képet a telefon álló helyzetéhez forgatja.
     * Itt ezt a forgatást kivesszük (a nyers szenzorkép tájolása kell), a
     * kivágást (crop) viszont megtartjuk. A 4 lehetséges forgatás közül azt
     * választjuk, amelyik után a mátrix „sima” (csak függőleges tükrözés).
     */
    private fun cameraMatrix() {
        val tmp = FloatArray(16)
        var found = false
        for (r in ROTATIONS) {
            Matrix.multiplyMM(tmp, 0, stMatrix, 0, r, 0)
            if (tmp[0] > 0 && tmp[5] < 0 && abs(tmp[1]) < 1e-3f && abs(tmp[4]) < 1e-3f) {
                found = true
                break
            }
        }
        if (!found) System.arraycopy(stMatrix, 0, tmp, 0, 16)
        if (flip) Matrix.multiplyMM(texMatrix, 0, tmp, 0, ROTATIONS[2], 0)
        else System.arraycopy(tmp, 0, texMatrix, 0, 16)
    }

    private fun updateOverlay() {
        val t = text()
        if (t == lastText) return
        lastText = t
        bitmap.eraseColor(Color.TRANSPARENT)
        val margin = w * 0.015f
        val base = bandH * 0.78f
        fill.textAlign = Paint.Align.LEFT
        stroke.textAlign = Paint.Align.LEFT
        canvas.drawText(t.first, margin, base, stroke)
        canvas.drawText(t.first, margin, base, fill)
        fill.textAlign = Paint.Align.RIGHT
        stroke.textAlign = Paint.Align.RIGHT
        canvas.drawText(t.second, w - margin, base, stroke)
        canvas.drawText(t.second, w - margin, base, fill)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTex)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
    }

    private fun quad(prog: Int, target: Int, tex: Int, m: FloatArray, pos: FloatBuffer, tc: FloatBuffer) {
        GLES20.glUseProgram(prog)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aTex = GLES20.glGetAttribLocation(prog, "aTex")
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, pos)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, tc)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, m, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "sTex"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    /** Leállítja a rajzolást és felszabadít mindent. Bármely szálról hívható. */
    fun release() {
        if (released) return
        released = true
        val latch = CountDownLatch(1)
        handler.post {
            try {
                st?.setOnFrameAvailableListener(null)
                if (::inputSurface.isInitialized) inputSurface.release()
                st?.release()
                st = null
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(display)
                }
            } catch (_: Throwable) {
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
        bitmap.recycle()
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        /** Textúra-koordináta forgatások (0°, 90°, 180°, 270°), oszlopfolytonosan. */
        private val ROTATIONS = arrayOf(
            floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f),
            floatArrayOf(0f, -1f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f),
            floatArrayOf(-1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
            floatArrayOf(0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f),
        )

        private val VERTEX = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexM;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uTexM * vec4(aTex, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        private val FRAG_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """.trimIndent()
        private val FRAG_2D = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """.trimIndent()

        private fun floats(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(v)
                position(0)
            }
    }
}
