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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * "Câmera virtual" entre os decoders e o motor de transmissão.
 *
 * - Cada arquivo de vídeo ganha uma entrada própria (newInput). Na troca de vídeo, o relé
 *   continua mostrando o último quadro do vídeo anterior até chegar o primeiro do novo.
 * - Cada quadro é redesenhado na superfície do motor com o horário REAL de agora (como uma
 *   câmera), e o último quadro é repetido a ~30 fps quando o vídeo está parado (pausa, troca).
 * - Vídeo acima de 30 fps é entregue a ~30 fps (deixa a codificação mais leve).
 *   Assim vídeo e áudio usam sempre o mesmo relógio (sincronia), inclusive em pausas e trocas.
 * - Vídeos com proporção diferente da transmissão entram com tarja preta (sem esticar).
 */
class VideoRelay(
    private val target: SurfaceTexture,
    private val width: Int,
    private val height: Int
) : Thread("TFLive-relay") {

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MIN_DRAW_NS = 25_000_000L  // no máximo ~40 desenhos/s (vídeo 60 fps sai a 30: mais leve)
        private const val STALL_NS = 50_000_000L     // sem quadro novo por 50 ms = vídeo parado (pausa / troca)
        private const val REPEAT_NS = 33_000_000L    // parado: repete o último quadro a ~30 fps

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

    /** Uma entrada (um arquivo de vídeo). Só a thread do relé mexe nos objetos de GL. */
    private class Input(val texId: Int, val st: SurfaceTexture, val surface: Surface, val aspect: Float) {
        val pending = AtomicInteger(0)    // quadros novos esperando (um updateTexImage para cada)
        var hasFrame = false
        val matrix = FloatArray(16)
    }

    private class Request(val aspect: Float) {
        val done = CountDownLatch(1)
        @Volatile var surface: Surface? = null
    }

    private val ready = CountDownLatch(1)
    @Volatile private var ok = false
    @Volatile private var quit = false
    private val lock = Object()
    private var wake = false
    private val requests = ConcurrentLinkedQueue<Request>()
    private val inputs = ArrayList<Input>()

    /** Espera o relé ficar pronto. false = não deu para usar (o app cai no modo direto). */
    fun awaitReady(timeoutMs: Long): Boolean {
        return try {
            ready.await(timeoutMs, TimeUnit.MILLISECONDS) && ok
        } catch (_: InterruptedException) {
            false
        }
    }

    /** Cria uma entrada nova para um arquivo com a proporção [aspect]. Devolve a superfície do decoder. */
    fun newInput(aspect: Float): Surface? {
        if (!ok || quit) return null
        val r = Request(aspect)
        requests.add(r)
        poke()
        return try {
            if (r.done.await(1500, TimeUnit.MILLISECONDS)) r.surface else null
        } catch (_: InterruptedException) {
            null
        }
    }

    fun shutdown() {
        quit = true
        poke()
        try { join(1500) } catch (_: InterruptedException) {}
    }

    private fun poke() {
        synchronized(lock) {
            wake = true
            lock.notifyAll()
        }
    }

    override fun run() {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var outSurface: Surface? = null
        var frameThread: HandlerThread? = null
        var program = 0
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

            program = buildProgram()
            if (program == 0) return
            val ft = HandlerThread("TFLive-frames").also { it.start() }
            frameThread = ft
            val frameHandler = Handler(ft.looper)

            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            val uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uTex = GLES20.glGetUniformLocation(program, "sTex")
            val posBuf = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            val texBuf = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

            ok = true
            ready.countDown()

            var lastDrawNs = 0L
            var lastFrameNs = 0L
            var undrawn = false
            while (!quit) {
                // Espera: quadro novo, pedido de entrada, ou hora de desenhar/repetir
                synchronized(lock) {
                    if (!wake && !quit) {
                        val hasAny = inputs.any { it.hasFrame }
                        val t = System.nanoTime()
                        val waitNs = when {
                            !hasAny -> 100_000_000L
                            undrawn -> lastDrawNs + MIN_DRAW_NS - t
                            else -> maxOf(lastFrameNs + STALL_NS, lastDrawNs + REPEAT_NS) - t
                        }
                        if (waitNs > 0) {
                            try {
                                lock.wait(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                            } catch (_: InterruptedException) {
                            }
                        }
                    }
                    wake = false
                }
                if (quit) break

                // Pedidos de entrada nova (troca de arquivo)
                while (true) {
                    val r = requests.poll() ?: break
                    r.surface = createInput(r.aspect, frameHandler)
                    r.done.countDown()
                }

                // Pega os quadros que chegaram
                for (inp in inputs) {
                    var n = inp.pending.getAndSet(0)
                    if (n <= 0) continue
                    try {
                        // Um updateTexImage por quadro que chegou: fica com o mais novo
                        while (n-- > 0) inp.st.updateTexImage()
                        inp.st.getTransformMatrix(inp.matrix)
                        inp.hasFrame = true
                        undrawn = true
                        lastFrameNs = System.nanoTime()
                    } catch (_: Throwable) {
                    }
                }

                // A entrada mais nova que já tem imagem vira a atual; as anteriores são soltas
                val activeIdx = inputs.indexOfLast { it.hasFrame }
                if (activeIdx < 0) continue
                if (activeIdx > 0) {
                    repeat(activeIdx) { releaseInput(inputs.removeAt(0)) }
                }
                val cur = inputs[0]

                val now = System.nanoTime()
                val stalled = now - lastFrameNs >= STALL_NS
                val draw = if (undrawn) now - lastDrawNs >= MIN_DRAW_NS
                else stalled && now - lastDrawNs >= REPEAT_NS
                if (!draw) continue

                // Tarja preta se a proporção do vídeo for diferente da transmissão
                val winA = width.toFloat() / height
                var vw = width
                var vh = height
                if (cur.aspect > winA * 1.01f) vh = (width / cur.aspect).roundToInt().coerceIn(2, height)
                else if (cur.aspect < winA * 0.99f) vw = (height * cur.aspect).roundToInt().coerceIn(2, width)
                val vx = (width - vw) / 2
                val vy = (height - vh) / 2

                GLES20.glViewport(0, 0, width, height)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glViewport(vx, vy, vw, vh)
                GLES20.glUseProgram(program)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cur.texId)
                GLES20.glUniform1i(uTex, 0)
                GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, cur.matrix, 0)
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
                undrawn = false
            }
        } catch (_: Throwable) {
        } finally {
            ready.countDown()
            // Libera pedidos que ficaram esperando
            while (true) {
                val r = requests.poll() ?: break
                r.done.countDown()
            }
            for (inp in inputs) releaseInput(inp)
            inputs.clear()
            try { frameThread?.quitSafely() } catch (_: Throwable) {}
            if (display != EGL14.EGL_NO_DISPLAY) {
                try { if (program != 0) GLES20.glDeleteProgram(program) } catch (_: Throwable) {}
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

    private fun createInput(aspect: Float, handler: Handler): Surface? {
        return try {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            val id = tex[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val st = SurfaceTexture(id)
            val inp = Input(id, st, Surface(st), if (aspect > 0f) aspect else width.toFloat() / height)
            st.setOnFrameAvailableListener({
                inp.pending.incrementAndGet()
                poke()
            }, handler)
            inputs.add(inp)
            inp.surface
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseInput(inp: Input) {
        try { inp.surface.release() } catch (_: Throwable) {}
        try { inp.st.release() } catch (_: Throwable) {}
        try { GLES20.glDeleteTextures(1, intArrayOf(inp.texId), 0) } catch (_: Throwable) {}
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
        val linked = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linked[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src.trimIndent())
        GLES20.glCompileShader(s)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }
}
