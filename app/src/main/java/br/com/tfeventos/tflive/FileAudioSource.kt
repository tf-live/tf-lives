package br.com.tfeventos.tflive

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.pedro.encoder.Frame
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.sources.audio.AudioSource
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lê o áudio do arquivo, converte para a taxa/canais da transmissão
 * (48 kHz estéreo) e entrega em tempo real, travado no [PlaybackClock]:
 * - sabe o tempo (PTS) de cada amostra e compara com o relógio do vídeo;
 * - se o áudio adiantar, espera (silêncio); se atrasar, pula amostras;
 * - aplica o ajuste fino de sincronia definido na tela (StreamState.audioOffsetMs);
 * - pausado ou antes do play, envia silêncio para a transmissão seguir estável.
 *
 * Funciona com ou sem transmissão: o player (Engine) liga/desliga a leitura com
 * activate()/deactivate(); a transmissão só "pluga" e "despluga" (start/stop).
 * O monitor (setMonitor) toca uma CÓPIA do áudio no celular: ligar ou desligar
 * não muda nada no áudio que vai para a transmissão.
 */
class FileAudioSource(
    private val context: Context,
    private val uri: Uri,
    private val clock: PlaybackClock
) : AudioSource() {

    companion object {
        private const val FRAME_BYTES = 2048          // ~10,7 ms em 48 kHz estéreo
        private const val MON_MIN_MS = 40             // monitor: fila mínima
        private const val MON_MAX_MS = 90             // monitor: fila máxima
        private const val AHEAD_TOLERANCE_US = 25_000L  // áudio adiantado: espera
        private const val BEHIND_TOLERANCE_US = 50_000L // áudio atrasado: pula amostras
    }

    private var extractor: MediaExtractor? = null
    private var trackFormat: MediaFormat? = null
    private var mime = ""
    private var trackDurationUs = 0L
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

    @Volatile
    private var seekRequestUs = -1L

    /** Pede para o áudio ir para a posição informada (usado no "reiniciar"). */
    fun requestSeek(positionUs: Long) {
        seekRequestUs = positionUs.coerceAtLeast(0)
    }

    /** Liga/desliga o som no celular. Não afeta o áudio da transmissão. */
    fun setMonitor(on: Boolean) {
        monitorOn = on
    }

    private fun loopLenUs(): Long {
        val d = StreamState.durationMs * 1000L
        return if (d > 0) d else trackDurationUs
    }

    override fun create(
        sampleRate: Int, isStereo: Boolean, echoCanceler: Boolean, noiseSuppressor: Boolean
    ): Boolean {
        outRate = sampleRate
        outChannels = if (isStereo) 2 else 1
        prepared = true
        if (extractor != null) return true   // já preparado
        try {
            val ex = MediaExtractor()
            ex.setDataSource(context, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) {
                    ex.selectTrack(i)
                    extractor = ex
                    trackFormat = f
                    mime = m
                    trackDurationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
                    return true
                }
            }
            ex.release()
        } catch (_: Exception) {
        }
        // Vídeo sem áudio: a transmissão segue com silêncio
        extractor = null
        trackFormat = null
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

    private fun audioLoop() {
        val ex = extractor
        val fmt = trackFormat
        var codec: MediaCodec? = null
        // Começa onde o relógio está (em loop, calcula a volta atual)
        val loopLen = loopLenUs()
        var loopOffsetUs = 0L
        run {
            val pos = clock.positionUs()
            var seekPos = pos
            if (StreamState.loop && loopLen > 0 && pos >= loopLen) {
                loopOffsetUs = (pos / loopLen) * loopLen
                seekPos = pos - loopOffsetUs
            }
            seekRequestUs = -1L
            try { ex?.seekTo(seekPos, MediaExtractor.SEEK_TO_CLOSEST_SYNC) } catch (_: Exception) {}
        }
        if (ex != null && fmt != null) {
            try {
                val c = MediaCodec.createDecoderByType(mime)
                c.configure(fmt, null, null, 0)
                c.start()
                codec = c
            } catch (_: Exception) {
                codec = null
            }
        }

        var srcRate = if (fmt != null && fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
            fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else outRate
        var srcChannels = if (fmt != null && fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
            fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        var pcmFloat = false

        var resampler = Resampler()
        val fifo = ShortFifo(outRate * outChannels * 2)
        val fillTarget = outRate * outChannels / 2           // mantém ~0,5 s pronto
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var headUs = 0L            // tempo (PTS) da primeira amostra da fila
        var anchored = false       // headUs já foi definido pelo decoder?
        val samplesPerFrame = FRAME_BYTES / 2 / outChannels  // por canal
        val startNs = System.nanoTime()
        var emitted = 0L           // amostras por canal já enviadas

        try {
            while (running) {
                // 0) Reinício pedido pela tela
                val seekTo = seekRequestUs
                if (seekTo >= 0) {
                    seekRequestUs = -1L
                    if (codec != null && ex != null) {
                        codec.flush()
                        ex.seekTo(seekTo, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        inputDone = false
                        outputDone = false
                    }
                    loopOffsetUs = 0L
                    fifo.clear()
                    resampler = Resampler()
                    anchored = false
                }

                // 1) Decodifica e converte até ter ~0,5 s na fila
                var guard = 0
                while (codec != null && !outputDone && fifo.size < fillTarget && guard < 16) {
                    guard++
                    if (!inputDone && ex != null) {
                        val inIdx = codec.dequeueInputBuffer(0)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)
                            if (buf != null) {
                                var size = ex.readSampleData(buf, 0)
                                if (size < 0 && StreamState.loop && loopLen > 0) {
                                    loopOffsetUs += loopLen
                                    ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                                    size = ex.readSampleData(buf, 0)
                                }
                                if (size < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, size, ex.sampleTime + loopOffsetUs, 0)
                                    ex.advance()
                                }
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 2_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Formato REAL que o decoder entrega (pode ser diferente do arquivo)
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    } else if (outIdx >= 0) {
                        if (info.size > 0) {
                            val ob = codec.getOutputBuffer(outIdx)
                            if (ob != null) {
                                ob.position(info.offset)
                                ob.limit(info.offset + info.size)
                                val samples = readSamples(ob.slice().order(ByteOrder.nativeOrder()), pcmFloat)
                                val converted = resampler.process(samples, srcChannels, srcRate, outChannels, outRate)
                                if (fifo.size == 0) {
                                    headUs = info.presentationTimeUs
                                    anchored = true
                                }
                                fifo.write(converted)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }

                // 2) Envia um bloco quando chega a hora (ritmo de tempo real)
                val dueNs = startNs + emitted * 1_000_000_000L / outRate
                val now = System.nanoTime()
                if (now < dueNs) {
                    val sleepMs = (dueNs - now) / 1_000_000
                    if (sleepMs > 0) Thread.sleep(minOf(sleepMs, 10L))
                    continue
                }
                val block = ShortArray(samplesPerFrame * outChannels)  // começa em silêncio
                if (clock.isPlaying && anchored && fifo.size > 0) {
                    // Onde o áudio deveria estar agora (relógio do vídeo - ajuste fino)
                    val targetUs = clock.positionUs() - StreamState.audioOffsetMs * 1000L
                    val diffUs = headUs - targetUs
                    if (diffUs < -BEHIND_TOLERANCE_US) {
                        // Áudio atrasado: pula amostras até alcançar
                        val skipFrames = ((-diffUs) * outRate / 1_000_000L).toInt()
                        val skipped = fifo.skip(skipFrames * outChannels)
                        headUs += skipped.toLong() / outChannels * 1_000_000L / outRate
                    }
                    if (headUs - targetUs <= AHEAD_TOLERANCE_US) {
                        val got = fifo.read(block)
                        headUs += got.toLong() / outChannels * 1_000_000L / outRate
                    }
                    // Se ainda está adiantado, este bloco vai em silêncio (o áudio espera)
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
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        } finally {
            closeTrack()
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------
    // Monitor (AudioTrack) — só usado pela thread de áudio
    // ------------------------------------------------------------------
    private var track: AudioTrack? = null
    private var monWrittenFrames = 0L

    /**
     * Mantém o atraso do monitor curto e FIXO (~40–90 ms na fila), para o som do
     * celular não ir se atrasando aos poucos em relação à imagem.
     */
    private fun feedMonitor(t: AudioTrack, block: ShortArray) {
        val played = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val queued = monWrittenFrames - played
        val minQ = outRate * MON_MIN_MS / 1000
        val maxQ = outRate * MON_MAX_MS / 1000
        if (queued > maxQ) return   // fila grande demais: descarta este bloco e volta para o alvo
        if (queued < minQ) {
            // Fila quase vazia: completa com silêncio para não picotar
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

    private fun readSamples(bb: ByteBuffer, isFloat: Boolean): ShortArray {
        return if (isFloat) {
            val fb = bb.asFloatBuffer()
            val out = ShortArray(fb.remaining())
            for (i in out.indices) {
                out[i] = (fb.get(i) * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
            }
            out
        } else {
            val sb = bb.asShortBuffer()
            val out = ShortArray(sb.remaining())
            sb.get(out)
            out
        }
    }

    /** Fim de tudo (vídeo trocado ou app encerrado). */
    override fun release() {
        callback = null
        shutdownThread()
        try { extractor?.release() } catch (_: Exception) {}
        extractor = null
        prepared = false
    }
}
