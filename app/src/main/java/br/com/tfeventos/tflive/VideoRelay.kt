package br.com.tfeventos.tflive

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Câmera virtual" entre o decoder e o motor de transmissão.
 *
 * O decoder desenha aqui; este relé redesenha o quadro na superfície do motor
 * com o horário REAL de agora em cada quadro (como uma câmera faz), e repete o
 * último quadro a cada ~33 ms quando não chega quadro novo (pausa / vídeo parado).
 *
 * Por quê: o motor carimba o vídeo com o horário do quadro. Se o vídeo ficou
 * parado antes de entrar no ar, o carimbo era antigo e o vídeo saía deslocado
 * em relação ao áudio. Com o relé, vídeo e áudio usam sempre o mesmo relógio.
 */
class VideoRelay(
    private val target: SurfaceTexture,
    private val width: Int,
    private val height: Int
) : Thread("TFLive-relay") {

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val REPEAT_NS = 33_000_000L   // repete o último quadro (~30 fps)

        private const val VERTEX = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uTexMatrix * aTex).xy;
            }
        """
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """
    }

    /** Superfície onde o decoder deve desenhar (null se o relé não conseguiu iniciar). */
    @Volatile
    var decoderSurface: Surface? = null
        private set

    private val ready = CountDownLatch(1)
    private val lock = Object()
    private var frameAvailable = false

    @Volatile
    private var quit = false

    /** Espera o relé ficar pronto. Retorna a superfície do decoder ou null. */
    fun awaitSurface(timeoutMs: Long): Surface? {
        return try {
            if (ready.await(timeoutMs, TimeUnit.MILLISECONDS)) decoderSurface else null
        } catch (_: InterruptedException) {
            null
        }
    }

    fun shutdown() {
        quit = true
        synchronized(lock) { lock.notifyAll() }
        try { join(1500) } catch (_: InterruptedException) {}
    }

    override fun run() {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var outSurface: Surface? = null
        var inputTexture: SurfaceTexture? = null
        var frameThread: HandlerThread? = null
        var program = 0
        var texId = 0
        try {
            // --- EGL (contexto próprio; NÃO encerra o display, o motor usa o mesmo) ---
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] < 1) return
            val config = configs[0] ?: return
            context = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            if (context == EGL14.EGL_NO_CONTEXT) return

            target.setDefaultBufferSize(width, height)
            val out = Surface(target)
            outSurface = out
            eglSurface = EGL14.eglCreateWindowSurface(display, config, out, intArrayOf(EGL14.EGL_NONE), 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) return
            if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) return

            // --- GL: programa + textura externa que recebe o decoder ---
            program = buildProgram()
            if (program == 0) return
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            texId = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val ft = HandlerThread("TFLive-frames").also { it.start() }
            frameThread = ft
            val st = SurfaceTexture(texId)
            inputTexture = st
            st.setOnFrameAvailableListener({
                synchronized(lock) {
                    frameAvailable = true
                    lock.notifyAll()
                }
            }, Handler(ft.looper))
            decoderSurface = Surface(st)
            ready.countDown()

            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            val uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uTex = GLES20.glGetUniformLocation(program, "sTex")
            val posBuf = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            val texBuf = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            val matrix = FloatArray(16)
            var hasFrame = false
            var lastDrawNs = 0L

            while (!quit) {
                var newFrame: Boolean
                synchronized(lock) {
                    if (!frameAvailable && !quit) {
                        // Sem quadro ainda: só espera. Com quadro: repete a cada ~33 ms.
                        val waitNs = if (!hasFrame) 100_000_000L
                        else REPEAT_NS - (System.nanoTime() - lastDrawNs)
                        if (waitNs > 0) {
                            try {
                                lock.wait(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                            } catch (_: InterruptedException) {
                            }
                        }
                    }
                    newFrame = frameAvailable
                    frameAvailable = false
                }
                if (quit) break
                if (newFrame) {
                    st.updateTexImage()
                    st.getTransformMatrix(matrix)
                    hasFrame = true
                }
                val now = System.nanoTime()
                if (!hasFrame || (!newFrame && now - lastDrawNs < REPEAT_NS)) continue

                GLES20.glViewport(0, 0, width, height)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniform1i(uTex, 0)
                GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, matrix, 0)
                GLES20.glEnableVertexAttribArray(aPos)
                GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
                GLES20.glEnableVertexAttribArray(aTex)
                GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(aPos)
                GLES20.glDisableVertexAttribArray(aTex)

                // Carimbo = agora (mesmo relógio do áudio)
                EGLExt.eglPresentationTimeANDROID(display, eglSurface, now)
                EGL14.eglSwapBuffers(display, eglSurface)
                lastDrawNs = now
            }
        } catch (_: Throwable) {
        } finally {
            ready.countDown()
            try { decoderSurface?.release() } catch (_: Throwable) {}
            decoderSurface = null
            try { inputTexture?.release() } catch (_: Throwable) {}
            try { frameThread?.quitSafely() } catch (_: Throwable) {}
            if (display != EGL14.EGL_NO_DISPLAY) {
                try {
                    if (program != 0) GLES20.glDeleteProgram(program)
                    if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                } catch (_: Throwable) {}
                try {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                } catch (_: Throwable) {}
                try { if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface) } catch (_: Throwable) {}
                try { if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context) } catch (_: Throwable) {}
                try { EGL14.eglReleaseThread() } catch (_: Throwable) {}
            }
            try { outSurface?.release() } catch (_: Throwable) {}
        }
    }

    private fun floatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(data)
            position(0)
        }

    private fun buildProgram(): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        if (vs == 0 || fs == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (ok[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src.trimIndent())
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }
}
