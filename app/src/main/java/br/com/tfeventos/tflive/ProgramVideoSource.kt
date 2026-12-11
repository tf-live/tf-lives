package br.com.tfeventos.tflive

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.view.Surface
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.OrientationForced
import com.pedro.encoder.input.sources.video.VideoSource

/**
 * Lê os vídeos do programa (Abertura → Principal → Encerramento) e entrega os quadros
 * no ritmo do [PlaybackClock] do programa. Funciona igual com ou sem transmissão.
 *
 * - Looping do mesmo arquivo: volta ao começo no mesmo decoder, sem emenda.
 * - Troca de arquivo: o próximo vídeo é aberto e pré-carregado ANTES do atual acabar,
 *   e o primeiro quadro dele entra na hora certa (transição sem buraco).
 * - Parado: mostra o quadro da posição atual. Atrasado: descarta quadros para alcançar.
 * - Salto (reiniciar / próximo / ir para): recomeça na posição nova do relógio.
 */
class ProgramVideoSource(
    private val context: Context,
    private val clock: PlaybackClock
) : VideoSource() {

    companion object {
        private const val MAX_LATE_US = 100_000L   // acima disso o quadro é descartado
    }

    private var relay: VideoRelay? = null
    private var directSurface: Surface? = null     // só se o relé não puder ser usado
    private var thread: Thread? = null

    @Volatile
    private var running = false

    /** Um decoder aberto para um arquivo. */
    private inner class Dec(
        val media: SlotMedia,
        val ex: MediaExtractor,
        val codec: MediaCodec,
        var play: Program.Play          // passada cujas amostras estão entrando
    ) {
        var inputDone = false
        var nextDecided = false
        var next: Program.Play? = null
        var nextOpened = false

        fun release() {
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
            try { ex.release() } catch (_: Throwable) {}
        }
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean = true

    override fun start(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
        if (running) return
        val w = if (width > 0) width else 1280
        val h = if (height > 0) height else 720
        val r = VideoRelay(surfaceTexture, w, h)
        r.start()
        if (r.awaitReady(2000)) {
            relay = r
        } else {
            r.shutdown()
            relay = null
            directSurface = Surface(surfaceTexture)
        }
        running = true
        thread = Thread({ loop() }, "TFLive-video").apply { start() }
    }

    override fun stop() {
        running = false
        try { thread?.join(2500) } catch (_: Exception) {}
        thread = null
        try { relay?.shutdown() } catch (_: Exception) {}
        relay = null
        try { directSurface?.release() } catch (_: Exception) {}
        directSurface = null
    }

    override fun release() {}

    override fun isRunning(): Boolean = running

    override fun getOrientationConfig(): OrientationConfig =
        OrientationConfig(forced = OrientationForced.LANDSCAPE)

    // ------------------------------------------------------------------

    private fun openDec(p: Program.Play, seekUs: Long): Dec? {
        var ex: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            val e = MediaExtractor()
            ex = e
            e.setDataSource(context, p.media.uri, null)
            var fmt: MediaFormat? = null
            var mime = ""
            for (i in 0 until e.trackCount) {
                val f = e.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) {
                    e.selectTrack(i)
                    fmt = f
                    mime = m
                    break
                }
            }
            if (fmt == null) {
                e.release()
                return null
            }
            e.seekTo(seekUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val surface = relay?.newInput(p.media.aspect) ?: directSurface
            if (surface == null) {
                e.release()
                return null
            }
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(fmt, surface, null, 0)
            c.start()
            return Dec(p.media, e, c, p)
        } catch (_: Throwable) {
            try { codec?.release() } catch (_: Throwable) {}
            try { ex?.release() } catch (_: Throwable) {}
            return null
        }
    }

    /** Alimenta o decoder com uma amostra. No fim da passada decide a próxima. */
    private fun feed(d: Dec, timeoutUs: Long) {
        if (d.inputDone) return
        val idx = d.codec.dequeueInputBuffer(timeoutUs)
        if (idx < 0) return
        val buf = d.codec.getInputBuffer(idx) ?: return
        var size = d.ex.readSampleData(buf, 0)
        if (size < 0) {
            val n = Program.next(d.play)
            if (n != null && n.media.uri == d.media.uri) {
                // Looping do mesmo arquivo: volta ao começo sem trocar de decoder
                d.ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                d.play = n
                size = d.ex.readSampleData(buf, 0)
            } else {
                d.next = n
                d.nextDecided = true
            }
        }
        if (size < 0) {
            d.codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            d.inputDone = true
            if (!d.nextDecided) {
                d.next = Program.next(d.play)
                d.nextDecided = true
            }
            return
        }
        // Tempo do quadro = início da passada no programa + tempo dentro do arquivo
        d.codec.queueInputBuffer(idx, 0, size, d.play.startUs + d.ex.sampleTime, 0)
        d.ex.advance()
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        var active: Dec? = null
        var pending: Dec? = null
        var gen = -1
        var firstFrame = true
        var afterSwitch = false
        var maxIndex = -1            // maior passada já aberta nesta geração
        var lastRetryNs = 0L
        while (running) {
            try {
                // 1) Começo ou salto: abre o vídeo da posição atual do relógio
                if (gen != Program.generation) {
                    pending?.release()
                    pending = null
                    active?.release()
                    active = null
                    val (g, pos, p) = Program.locate(clock)
                    gen = g
                    maxIndex = -1
                    if (p != null) {
                        val within = (pos - p.startUs).coerceIn(0L, (p.durUs - 1).coerceAtLeast(0L))
                        active = openDec(p, within)
                        maxIndex = p.index
                    }
                    firstFrame = true
                    afterSwitch = false
                }
                val a = active
                if (a == null) {
                    // Fim do programa, ou um arquivo não abriu: o relé segura o último quadro.
                    // Se o relógio já entrou numa passada seguinte, tenta abrir ela.
                    val now = System.nanoTime()
                    if (now - lastRetryNs > 500_000_000L) {
                        lastRetryNs = now
                        val (g, pos, p) = Program.locate(clock)
                        if (g == gen && p != null && p.index > maxIndex && pos < p.endUs) {
                            maxIndex = p.index
                            active = openDec(p, (pos - p.startUs).coerceAtLeast(0L))
                            firstFrame = true
                        }
                    }
                    if (active == null) Thread.sleep(20)
                    continue
                }
                if (a.play.index > maxIndex) maxIndex = a.play.index

                // 2) Alimenta o atual e pré-carrega o próximo arquivo
                feed(a, 2_000)
                if (a.inputDone && a.nextDecided && !a.nextOpened) {
                    a.nextOpened = true
                    val n = a.next
                    // No modo direto não dá para ter dois decoders na mesma superfície
                    if (n != null && relay != null) pending = openDec(n, 0)
                }
                pending?.let { pd -> repeat(3) { feed(pd, 0) } }

                // 3) Entrega os quadros do atual no tempo certo
                val outIdx = a.codec.dequeueOutputBuffer(info, 5_000)
                if (outIdx < 0) continue
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    a.codec.releaseOutputBuffer(outIdx, false)
                    // Acabou este arquivo: entra o próximo (já pré-carregado, se possível)
                    val n = a.next
                    a.release()
                    active = null
                    active = pending ?: (if (n != null) openDec(n, 0) else null)
                    pending = null
                    afterSwitch = true
                    continue
                }
                val pts = info.presentationTimeUs
                if (firstFrame) {
                    // Depois de começar/saltar: mostra já o quadro da posição atual (mesmo parado)
                    a.codec.releaseOutputBuffer(outIdx, System.nanoTime())
                    firstFrame = false
                    continue
                }
                while (running && gen == Program.generation && clock.positionUs() < pts) {
                    val waitMs = ((pts - clock.positionUs()) / 1000).coerceIn(1, 15)
                    Thread.sleep(waitMs)
                }
                if (!running || gen != Program.generation) {
                    a.codec.releaseOutputBuffer(outIdx, false)
                    continue
                }
                val lateUs = clock.positionUs() - pts
                if (lateUs < MAX_LATE_US || afterSwitch) {
                    a.codec.releaseOutputBuffer(outIdx, System.nanoTime())
                } else {
                    a.codec.releaseOutputBuffer(outIdx, false)
                }
                afterSwitch = false
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                // Erro no decoder: solta tudo e reabre na posição atual (a live não para)
                pending?.release()
                pending = null
                active?.release()
                active = null
                gen = -1
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
            }
        }
        pending?.release()
        active?.release()
    }
}
