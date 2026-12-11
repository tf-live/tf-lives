package br.com.tfeventos.tflive

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.OrientationForced
import com.pedro.encoder.input.sources.video.VideoSource

/**
 * Lê o vídeo do arquivo e entrega os quadros no ritmo do [PlaybackClock].
 * Funciona igual com ou sem transmissão (a prévia usa os mesmos quadros).
 * - Parado: mostra o quadro da posição atual (congelado).
 * - Atrasado: descarta quadros para alcançar o relógio (mantém a sincronia).
 * - No fim do arquivo: fica no último quadro esperando um "reiniciar".
 * - Ao (re)começar, entra direto na posição do relógio (inclusive em loop).
 */
class FileVideoSource(
    private val context: Context,
    private val uri: Uri,
    private val clock: PlaybackClock
) : VideoSource() {

    companion object {
        private const val MAX_LATE_US = 100_000L   // acima disso o quadro é descartado
    }

    private var extractor: MediaExtractor? = null
    private var trackFormat: MediaFormat? = null
    private var mime = ""
    private var durationUs = 0L

    private var codec: MediaCodec? = null
    private var outSurface: Surface? = null   // só no modo direto (se o relé falhar)
    private var relay: VideoRelay? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var seekRequestUs = -1L

    /** Pede para o vídeo ir para a posição informada (usado no "reiniciar"). */
    fun requestSeek(positionUs: Long) {
        seekRequestUs = positionUs.coerceAtLeast(0)
    }

    private fun loopLenUs(): Long {
        val d = StreamState.durationMs * 1000L
        return if (d > 0) d else durationUs
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        // Pode ser chamado de novo (troca de qualidade antes de transmitir)
        try { extractor?.release() } catch (_: Exception) {}
        extractor = null
        return try {
            val ex = MediaExtractor()
            ex.setDataSource(context, uri, null)
            var found = -1
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) {
                    found = i
                    trackFormat = f
                    mime = m
                    break
                }
            }
            if (found < 0) {
                ex.release()
                return false
            }
            ex.selectTrack(found)
            val f = trackFormat!!
            durationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
            extractor = ex
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun start(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
        if (running) return
        val ex = extractor ?: return
        val fmt = trackFormat ?: return
        try {
            // Começa onde o relógio está (em loop, calcula a volta atual)
            val pos = clock.positionUs()
            val len = loopLenUs()
            var offset = 0L
            var seekPos = pos
            if (StreamState.loop && len > 0 && pos >= len) {
                offset = (pos / len) * len
                seekPos = pos - offset
            } else if (len > 0 && seekPos >= len) {
                seekPos = len - 1   // no fim: mostra o último trecho em vez de tela preta
            }
            seekRequestUs = -1L
            ex.seekTo(seekPos, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            // Relé com carimbo de horário real (mantém vídeo e áudio no mesmo relógio).
            // Se não der para usar, cai no modo direto (como antes).
            val w = if (width > 0) width else 1280
            val h = if (height > 0) height else 720
            val r = VideoRelay(surfaceTexture, w, h)
            r.start()
            var target = r.awaitSurface(2000)
            if (target != null) {
                relay = r
            } else {
                r.shutdown()
                target = Surface(surfaceTexture)
                outSurface = target
            }
            val c = MediaCodec.createDecoderByType(mime)
            c.configure(fmt, target, null, 0)
            c.start()
            codec = c
            running = true
            thread = Thread({ decodeLoop(c, ex, offset) }, "TFLive-video").apply { start() }
        } catch (e: Exception) {
            running = false
            try { relay?.shutdown() } catch (_: Exception) {}
            relay = null
        }
    }

    private fun decodeLoop(c: MediaCodec, ex: MediaExtractor, startOffsetUs: Long) {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var loopOffsetUs = startOffsetUs
        var firstFrame = true
        try {
            while (running) {
                // Reinício / salto pedido pela tela
                val seekTo = seekRequestUs
                if (seekTo >= 0) {
                    seekRequestUs = -1L
                    c.flush()
                    ex.seekTo(seekTo, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    inputDone = false
                    loopOffsetUs = 0L
                    firstFrame = true
                    continue
                }

                // Alimenta o decoder
                if (!inputDone) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)
                        if (buf != null) {
                            var size = ex.readSampleData(buf, 0)
                            val len = loopLenUs()
                            if (size < 0 && StreamState.loop && len > 0) {
                                loopOffsetUs += len
                                ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                                size = ex.readSampleData(buf, 0)
                            }
                            if (size < 0) {
                                c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                c.queueInputBuffer(inIdx, 0, size, ex.sampleTime + loopOffsetUs, 0)
                                ex.advance()
                            }
                        }
                    }
                }

                // Entrega os quadros no tempo certo
                val outIdx = c.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        c.releaseOutputBuffer(outIdx, false)
                        // Fim do arquivo: fica no último quadro até pedirem para reiniciar
                        while (running && seekRequestUs < 0) Thread.sleep(20)
                        continue
                    }
                    val pts = info.presentationTimeUs
                    if (firstFrame) {
                        // Mostra já o quadro da posição atual, mesmo parado
                        c.releaseOutputBuffer(outIdx, System.nanoTime())
                        firstFrame = false
                        continue
                    }
                    while (running && seekRequestUs < 0 && clock.positionUs() < pts) {
                        val waitMs = ((pts - clock.positionUs()) / 1000).coerceIn(1, 15)
                        Thread.sleep(waitMs)
                    }
                    if (!running || seekRequestUs >= 0) {
                        c.releaseOutputBuffer(outIdx, false)
                        continue
                    }
                    val lateUs = clock.positionUs() - pts
                    if (lateUs < MAX_LATE_US) {
                        c.releaseOutputBuffer(outIdx, System.nanoTime())
                    } else {
                        c.releaseOutputBuffer(outIdx, false)
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        }
    }

    override fun stop() {
        running = false
        try { thread?.join(1500) } catch (_: Exception) {}
        thread = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { relay?.shutdown() } catch (_: Exception) {}
        relay = null
        try { outSurface?.release() } catch (_: Exception) {}
        outSurface = null
    }

    override fun release() {
        try { extractor?.release() } catch (_: Exception) {}
        extractor = null
    }

    override fun isRunning(): Boolean = running

    override fun getOrientationConfig(): OrientationConfig =
        OrientationConfig(forced = OrientationForced.LANDSCAPE)
}
