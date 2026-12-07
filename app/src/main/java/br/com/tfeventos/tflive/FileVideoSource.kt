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
 * - Antes do play: mostra o primeiro quadro.
 * - Pausado: o último quadro fica congelado.
 * - Atrasado: descarta quadros para alcançar o relógio (mantém a sincronia).
 * - Cada quadro sai com o horário do sistema, o mesmo relógio usado pelo áudio.
 */
class FileVideoSource(
    private val context: Context,
    private val uri: Uri,
    private val clock: PlaybackClock,
    private val loop: Boolean,
    private val loopDurationUs: Long,
    private val onEnd: () -> Unit
) : VideoSource() {

    companion object {
        private const val MAX_LATE_US = 100_000L   // acima disso o quadro é descartado
    }

    private var extractor: MediaExtractor? = null
    private var trackFormat: MediaFormat? = null
    private var mime = ""
    private var durationUs = 0L

    private var codec: MediaCodec? = null
    private var outSurface: Surface? = null
    private var thread: Thread? = null
    private var startedOnce = false

    @Volatile
    private var running = false

    @Volatile
    private var seekRequestUs = -1L

    /** Pede para o vídeo voltar para a posição informada (usado no "reiniciar"). */
    fun requestSeek(positionUs: Long) {
        seekRequestUs = positionUs.coerceAtLeast(0)
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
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
            if (startedOnce) {
                ex.seekTo(clock.positionUs(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val s = Surface(surfaceTexture)
            val c = MediaCodec.createDecoderByType(mime)
            c.configure(fmt, s, null, 0)
            c.start()
            outSurface = s
            codec = c
            running = true
            startedOnce = true
            thread = Thread({ decodeLoop(c, ex) }, "TFLive-video").apply { start() }
        } catch (e: Exception) {
            running = false
        }
    }

    private fun decodeLoop(c: MediaCodec, ex: MediaExtractor) {
        val info = MediaCodec.BufferInfo()
        val loopLen = if (loopDurationUs > 0) loopDurationUs else durationUs
        var inputDone = false
        var loopOffsetUs = 0L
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
                            if (size < 0 && loop && loopLen > 0) {
                                loopOffsetUs += loopLen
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
                        // Espera um possível "reiniciar" antes de dar o vídeo por encerrado
                        if (seekRequestUs >= 0) continue
                        running = false
                        onEnd()
                        break
                    }
                    val pts = info.presentationTimeUs
                    if (firstFrame) {
                        // Mostra o primeiro quadro já, mesmo antes do play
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
