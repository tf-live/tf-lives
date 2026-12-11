package br.com.tfeventos.tflive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.pedro.encoder.Frame
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.sources.audio.AudioSource
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lê o áudio dos vídeos do programa, converte para a taxa/canais da transmissão
 * (48 kHz estéreo) e entrega em tempo real, travado no [PlaybackClock] do programa.
 *
 * - Cada pedaço de áudio decodificado guarda o seu horário no programa. Na hora de enviar,
 *   cada bloco é montado com o áudio do horário certo (relógio - ajuste fino): se o áudio
 *   adiantar, entra silêncio; se atrasar, pula. É isso que mantém a sincronia, inclusive nas
 *   trocas de vídeo e nos loopings.
 * - O áudio é preparado ~0,5 s adiantado, então as trocas de arquivo não têm buraco.
 * - Pausado: envia silêncio, para a transmissão seguir estável.
 *
 * O player (Engine) liga/desliga a leitura com activate()/deactivate(); a transmissão só
 * "pluga" e "despluga" (start/stop). O monitor (setMonitor) toca uma CÓPIA no celular e não
 * mexe no áudio da transmissão.
 */
class ProgramAudioSource(
    private val context: Context,
    private val clock: PlaybackClock
) : AudioSource() {

    companion object {
        private const val FRAME_BYTES = 2048            // ~10,7 ms em 48 kHz estéreo
        private const val AHEAD_TOL_US = 15_000L        // áudio adiantado além disso: espera (silêncio)
        private const val BEHIND_TOL_US = 30_000L       // áudio atrasado além disso: pula
        private const val FILL_AHEAD_US = 500_000L      // prepara ~0,5 s à frente
        private const val MON_MIN_MS = 40               // monitor: fila mínima
        private const val MON_MAX_MS = 90               // monitor: fila máxima
    }

    private var outRate = 48000
    private var outChannels = 2
    private var prepared = false
    private var thread: Thread? = null

    /** Transmissão plugada (null = só player/monitor). */
    @Volatile
    private var callback: GetMicrophoneData? = null

    @Volatile
    private var running = false

    @Volatile
    private var monitorOn = false

    /** Decoder de áudio de um arquivo (codec null = arquivo sem áudio: silêncio). */
    private inner class ADec(
        val media: SlotMedia,
        val ex: MediaExtractor?,
        val codec: MediaCodec?,
        var play: Program.Play
    ) {
        var inputDone = false
        var nextDecided = false
        var next: Program.Play? = null
        var srcRate = outRate
        var srcChannels = 2
        var pcmFloat = false
        var resampler = Resampler()

        fun release() {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { ex?.release() } catch (_: Throwable) {}
        }
    }

    /** Liga/desliga o som no celular. Não afeta o áudio da transmissão. */
    fun setMonitor(on: Boolean) {
        monitorOn = on
    }

    override fun create(sampleRate: Int, isStereo: Boolean, echoCanceler: Boolean, noiseSuppressor: Boolean): Boolean {
        outRate = sampleRate
        outChannels = if (isStereo) 2 else 1
        prepared = true
        return true
    }

    /** A transmissão começou: passa a entregar o áudio para o encoder. */
    override fun start(getMicrophoneData: GetMicrophoneData) {
        callback = getMicrophoneData
        activate()
    }

    /** A transmissão parou: desconecta do encoder, mas o player continua. */
    override fun stop() {
        callback = null
    }

    /** O "plugado na transmissão" é o que a biblioteca enxerga como rodando. */
    override fun isRunning(): Boolean = callback != null

    /** Liga a leitura do áudio (player/monitor), com ou sem transmissão. */
    @Synchronized
    fun activate() {
        if (running || !prepared) return
        running = true
        thread = Thread({ audioLoop() }, "TFLive-audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** Desliga a leitura (app fora da tela e sem transmissão). */
    @Synchronized
    fun deactivate() {
        if (callback != null) return   // transmitindo: nunca para
        shutdownThread()
    }

    @Synchronized
    private fun shutdownThread() {
        running = false
        try { thread?.join(1500) } catch (_: Exception) {}
        thread = null
    }

    /** Fim de tudo (app encerrado ou motor recriado). */
    override fun release() {
        callback = null
        shutdownThread()
        prepared = false
    }

    // ------------------------------------------------------------------

    private fun openA(p: Program.Play, seekUs: Long): ADec {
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
                if (m.startsWith("audio/")) {
                    e.selectTrack(i)
                    fmt = f
                    mime = m
                    break
                }
            }
            if (fmt == null) {
                e.release()
                return ADec(p.media, null, null, p)   // vídeo sem áudio: silêncio
            }
            e.seekTo(seekUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            val d = ADec(p.media, e, c, p)
            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) d.srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) d.srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            return d
        } catch (_: Throwable) {
            try { codec?.release() } catch (_: Throwable) {}
            try { ex?.release() } catch (_: Throwable) {}
            return ADec(p.media, null, null, p)
        }
    }

    private fun audioLoop() {
        val queue = AudioTimeline(outRate, outChannels, AHEAD_TOL_US, BEHIND_TOL_US)
        val info = MediaCodec.BufferInfo()
        val samplesPerFrame = FRAME_BYTES / 2 / outChannels  // por canal
        val startNs = System.nanoTime()
        var emitted = 0L           // amostras por canal já enviadas
        var dec: ADec? = null
        var gen = -1

        var retryAtNs = 0L
        while (running) {
            try {
                // 0) Começo ou salto: abre o áudio da posição atual do relógio
                if (gen != Program.generation && System.nanoTime() >= retryAtNs) {
                    dec?.release()
                    dec = null
                    queue.clear()
                    val (g, pos, p) = Program.locate(clock)
                    gen = g
                    if (p != null) dec = openA(p, (pos - p.startUs).coerceAtLeast(0L))
                }

                // 1) Prepara o áudio até ~0,5 s à frente do relógio
                val targetNow = clock.positionUs() - StreamState.audioOffsetMs * 1000L
                var guard = 0
                while (guard < 24 && queue.endUs(targetNow) - targetNow < FILL_AHEAD_US) {
                    val d = dec ?: break
                    guard++
                    val c = d.codec
                    if (c == null || d.ex == null) {
                        // Arquivo sem áudio: silêncio até o fim da passada, depois segue o programa
                        if (targetNow + FILL_AHEAD_US < d.play.endUs) break
                        val n = Program.next(d.play)
                        if (n != null && n.media.uri == d.media.uri) {
                            d.play = n
                        } else {
                            d.release()
                            dec = if (n != null) openA(n, 0) else null
                        }
                        continue
                    }
                    val ex = d.ex
                    // Entrada
                    if (!d.inputDone) {
                        val inIdx = c.dequeueInputBuffer(0)
                        if (inIdx >= 0) {
                            val buf = c.getInputBuffer(inIdx)
                            if (buf != null) {
                                var size = ex.readSampleData(buf, 0)
                                if (size < 0) {
                                    val n = Program.next(d.play)
                                    if (n != null && n.media.uri == d.media.uri) {
                                        // Looping do mesmo arquivo: volta ao começo no mesmo decoder
                                        ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                                        d.play = n
                                        size = ex.readSampleData(buf, 0)
                                    } else {
                                        d.next = n
                                        d.nextDecided = true
                                    }
                                }
                                if (size < 0) {
                                    c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    d.inputDone = true
                                    if (!d.nextDecided) {
                                        d.next = Program.next(d.play)
                                        d.nextDecided = true
                                    }
                                } else {
                                    c.queueInputBuffer(inIdx, 0, size, d.play.startUs + ex.sampleTime, 0)
                                    ex.advance()
                                }
                            }
                        }
                    }
                    // Saída
                    val outIdx = c.dequeueOutputBuffer(info, 2_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Formato REAL que o decoder entrega (pode ser diferente do arquivo)
                        val of = c.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) d.srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) d.srcChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        d.pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    } else if (outIdx >= 0) {
                        if (info.size > 0) {
                            val ob = c.getOutputBuffer(outIdx)
                            if (ob != null) {
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                val samples = readSamples(ob.slice().order(ByteOrder.nativeOrder()), d.pcmFloat)
                                val converted = d.resampler.process(samples, d.srcChannels, d.srcRate, outChannels, outRate)
                                queue.add(info.presentationTimeUs, converted)
                            }
                        }
                        c.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            // Acabou este arquivo: abre o próximo do programa (ou fim)
                            val n = d.next
                            d.release()
                            dec = if (n != null) openA(n, 0) else null
                        }
                    }
                }

                // 2) Envia um bloco quando chega a hora (ritmo de tempo real)
                var dueNs = startNs + emitted * 1_000_000_000L / outRate
                val now = System.nanoTime()
                if (now < dueNs) {
                    val sleepMs = (dueNs - now) / 1_000_000
                    if (sleepMs > 0) Thread.sleep(minOf(sleepMs, 10L))
                    continue
                }
                if (now - dueNs > 500_000_000L) {
                    // Ficou muito para trás (aparelho travou): pula o que perdeu e segue do agora
                    emitted = (now - startNs) * outRate / 1_000_000_000L
                    dueNs = startNs + emitted * 1_000_000_000L / outRate
                }
                val block = ShortArray(samplesPerFrame * outChannels)  // começa em silêncio
                if (clock.isPlaying && gen == Program.generation) {
                    // Áudio do horário deste bloco (relógio - atraso de envio - ajuste fino):
                    // mesmo que a thread atrase um pouco (ex.: abrindo o próximo arquivo),
                    // o conteúdo continua batendo com o carimbo de tempo.
                    val lateUs = ((now - dueNs) / 1000).coerceAtLeast(0L)
                    val targetUs = clock.positionUs() - lateUs - StreamState.audioOffsetMs * 1000L
                    queue.fill(block, targetUs)
                }
                // Transmissão (se estiver plugada)
                val cb = callback
                if (cb != null) {
                    val bytes = ByteArray(block.size * 2)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(block)
                    cb.inputPCMData(Frame(bytes, 0, bytes.size, dueNs / 1000))
                }
                // Monitor no celular: uma cópia do mesmo áudio
                if (monitorOn) {
                    val t = track ?: openTrack().also { track = it }
                    if (t != null) feedMonitor(t, block)
                } else if (track != null) {
                    closeTrack()
                }
                emitted += samplesPerFrame
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                // Erro no decoder: solta e reabre na posição atual daqui a pouco (a live não para)
                dec?.release()
                dec = null
                queue.clear()
                gen = -1
                retryAtNs = System.nanoTime() + 300_000_000L
            }
        }
        closeTrack()
        dec?.release()
    }

    // ------------------------------------------------------------------
    // Monitor (AudioTrack) — só usado pela thread de áudio
    // ------------------------------------------------------------------
    private var track: AudioTrack? = null
    private var monWrittenFrames = 0L

    /** Mantém o atraso do monitor curto e FIXO, para o som do celular não ir se atrasando. */
    private fun feedMonitor(t: AudioTrack, block: ShortArray) {
        val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val queued = monWrittenFrames - played
        val minQ = outRate * MON_MIN_MS / 1000
        val maxQ = outRate * MON_MAX_MS / 1000
        if (queued > maxQ) return   // fila grande demais: descarta este bloco e volta para o alvo
        if (queued < minQ) {
            val pad = ((minQ - maxOf(queued, 0L)).toInt()) * outChannels
            if (pad > 0) {
                val n = t.write(ShortArray(pad), 0, pad, AudioTrack.WRITE_NON_BLOCKING)
                if (n > 0) monWrittenFrames += n / outChannels
            }
        }
        val n = t.write(block, 0, block.size, AudioTrack.WRITE_NON_BLOCKING)
        if (n > 0) monWrittenFrames += n / outChannels
    }

    private fun openTrack(): AudioTrack? {
        return try {
            val mask = if (outChannels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val min = AudioTrack.getMinBufferSize(outRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val size = maxOf(min, outRate * outChannels * 2 * 150 / 1000)   // ~150 ms de espaço
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(outRate)
                        .setChannelMask(mask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(size)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            monWrittenFrames = 0L
            t.play()
            t
        } catch (_: Throwable) {
            null
        }
    }

    private fun closeTrack() {
        val t = track ?: return
        track = null
        try { t.pause(); t.flush() } catch (_: Throwable) {}
        try { t.release() } catch (_: Throwable) {}
    }

    /** Converte a saída do decoder (PCM 16 bits ou float) para ShortArray. */
    private fun readSamples(bb: ByteBuffer, isFloat: Boolean): ShortArray {
        return if (isFloat) {
            val fb = bb.asFloatBuffer()
            ShortArray(fb.remaining()) {
                (fb.get().coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            }
        } else {
            val sb = bb.asShortBuffer()
            ShortArray(sb.remaining()).also { sb.get(it) }
        }
    }
}
