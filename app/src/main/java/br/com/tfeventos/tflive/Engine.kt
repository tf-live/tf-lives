package br.com.tfeventos.tflive

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.pedro.common.ConnectChecker
import com.pedro.library.generic.GenericStream

/**
 * Motor do app: um "player" do vídeo que funciona SEMPRE, com ou sem transmissão.
 * - Play / pausa / reiniciar a qualquer momento.
 * - Prévia na tela e monitor de áudio no celular (não mexe no áudio da live).
 * - Transmitir = ligar o envio RTMP em cima do que o player está mostrando.
 * Tudo roda na thread principal (as chamadas vêm da tela e do serviço).
 */
object Engine : ConnectChecker {

    private const val AUDIO_RATE = 48000
    const val AUDIO_BITRATE = 160 * 1000
    private const val FPS = 30
    private const val MAX_RETRIES = 30          // ~2,5 min tentando reconectar
    private const val RETRY_DELAY_MS = 5000L

    private val main = Handler(Looper.getMainLooper())

    private var stream: GenericStream? = null
    private var clock: PlaybackClock? = null
    private var video: FileVideoSource? = null
    private var audio: FileAudioSource? = null

    var loadedUri: Uri? = null
        private set
    private var prepW = 0
    private var prepH = 0
    private var preparedKbps = 0

    // Prévia (superfície da tela)
    private var previewSurface: Surface? = null
    private var previewW = 0
    private var previewH = 0
    private var uiVisible = true

    // Transmissão
    private var autoPlay = false
    private var autoPlayDone = false
    private var stopping = false
    private var endHandled = false

    /** O serviço é avisado quando a transmissão termina (para sair do primeiro plano). */
    var onTransmissionEnded: (() -> Unit)? = null

    val isStreaming: Boolean
        get() = stream?.isStreaming == true

    // ------------------------------------------------------------------
    // Carregar / liberar o vídeo
    // ------------------------------------------------------------------

    /** Carrega o vídeo no player. Retorna null se deu certo, ou a mensagem de erro. */
    fun load(
        context: Context, uri: Uri, durationMs: Long, srcW: Int, srcH: Int, bitrateKbps: Int, loop: Boolean
    ): String? {
        StreamState.loop = loop
        if (uri == loadedUri && stream != null) return null
        if (isStreaming) return "Encerre a transmissão antes de trocar o vídeo."
        release()

        val (w, h) = streamSize(srcW, srcH)
        val clk = PlaybackClock()
        StreamState.durationMs = durationMs
        val v = FileVideoSource(context.applicationContext, uri, clk)
        val a = FileAudioSource(context.applicationContext, uri, clk)
        val s = try {
            GenericStream(context.applicationContext, this, v, a)
        } catch (e: Throwable) {
            return "Erro ao iniciar o motor de vídeo: ${e.message}"
        }
        val videoOk = try { s.prepareVideo(w, h, bitrateKbps * 1000, FPS, 2, 0) } catch (_: Throwable) { false }
        if (!videoOk) {
            try { s.release() } catch (_: Throwable) {}
            return "Não consegui abrir esse vídeo. O formato pode não ser suportado pelo aparelho. Tente um MP4 H.264."
        }
        val audioOk = try { s.prepareAudio(AUDIO_RATE, true, AUDIO_BITRATE) } catch (_: Throwable) { false }
        if (!audioOk) {
            try { s.release() } catch (_: Throwable) {}
            return "Não consegui preparar o áudio desse vídeo."
        }
        // Continua desenhando o quadro parado durante a pausa
        try { s.getGlInterface().setForceRender(true, FPS) } catch (_: Throwable) {}
        try { s.getStreamClient().setReTries(MAX_RETRIES) } catch (_: Throwable) {}

        stream = s
        clock = clk
        video = v
        audio = a
        loadedUri = uri
        prepW = w
        prepH = h
        preparedKbps = bitrateKbps
        endHandled = false
        StreamState.clock = clk
        StreamState.stream = s
        StreamState.lastPositionMs = 0L
        a.setMonitor(StreamState.monitorOn)
        if (uiVisible) a.activate()
        applyPreview()
        main.removeCallbacks(ticker)
        main.post(ticker)
        return null
    }

    /** Solta tudo (vídeo trocado ou app fechado sem transmissão). */
    fun release() {
        main.removeCallbacks(ticker)
        val s = stream
        stream = null
        StreamState.stream = null
        StreamState.lastPositionMs = StreamState.positionMs()
        clock?.pause()
        if (s != null) {
            try { if (s.isStreaming) s.stopStream() } catch (_: Throwable) {}
            try { if (s.isOnPreview) s.stopPreview() } catch (_: Throwable) {}
            try { s.release() } catch (_: Throwable) {}
        }
        try { audio?.release() } catch (_: Throwable) {}
        clock = null
        video = null
        audio = null
        loadedUri = null
        StreamState.clock = null
    }

    /** Resolução da transmissão: a do vídeo, limitada a 1080p e com números pares. */
    private fun streamSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 1280 to 720
        val landscape = srcW >= srcH
        val maxW = if (landscape) 1920 else 1080
        val maxH = if (landscape) 1080 else 1920
        val scale = minOf(1.0, minOf(maxW.toDouble() / srcW, maxH.toDouble() / srcH))
        var w = (srcW * scale).toInt()
        var h = (srcH * scale).toInt()
        w -= w % 2
        h -= h % 2
        return w.coerceAtLeast(2) to h.coerceAtLeast(2)
    }

    // ------------------------------------------------------------------
    // Tela: prévia e visibilidade
    // ------------------------------------------------------------------

    /** A tela entrega (ou tira) a superfície da prévia. */
    fun setPreview(surface: Surface?, width: Int, height: Int) {
        previewSurface = surface
        previewW = width
        previewH = height
        applyPreview()
    }

    private fun applyPreview() {
        val s = stream ?: return
        val surf = previewSurface
        if (surf == null || !surf.isValid || previewW <= 0 || previewH <= 0) {
            try { if (s.isOnPreview) s.stopPreview() } catch (_: Throwable) {}
            return
        }
        if (!s.isOnPreview) {
            try { s.startPreview(surf, previewW, previewH) } catch (_: Throwable) {}
        }
    }

    /**
     * App visível ou não. Fora da tela e SEM transmissão, o player pausa e a leitura
     * do áudio desliga (não fica tocando escondido). Transmitindo, nada muda.
     */
    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        if (visible) {
            audio?.activate()
        } else if (!isStreaming) {
            clock?.pause()
            audio?.deactivate()
        }
    }

    // ------------------------------------------------------------------
    // Player
    // ------------------------------------------------------------------

    fun play() {
        val c = clock ?: return
        if (StreamState.atEnd()) {
            restart(true)
            return
        }
        audio?.activate()
        c.play()
        StreamState.message = if (isStreaming) "Vídeo rodando na transmissão." else "Vídeo rodando (fora do ar)."
    }

    fun pause() {
        val c = clock ?: return
        c.pause()
        StreamState.message = if (isStreaming)
            "Vídeo pausado. A transmissão continua no ar com a imagem parada."
        else "Vídeo pausado."
    }

    /** Volta o vídeo para o começo (com ou sem play logo em seguida). */
    fun restart(playAfter: Boolean) {
        val c = clock ?: return
        c.pause()
        c.seekTo(0)
        video?.requestSeek(0)
        audio?.requestSeek(0)
        endHandled = false
        if (playAfter) {
            StreamState.message = "Vídeo reiniciado do começo."
            // Espera o leitor voltar ao começo antes de soltar o play
            main.postDelayed({ clock?.play() }, 400)
        } else {
            StreamState.message = "Vídeo voltou para o começo e está parado."
        }
    }

    fun setMonitor(on: Boolean) {
        StreamState.monitorOn = on
        audio?.setMonitor(on)
        if (on) audio?.activate()
    }

    fun setLoop(loop: Boolean) {
        StreamState.loop = loop
    }

    /** Vigia o fim do vídeo (sem loop): para no último quadro; se estiver no ar, encerra a live. */
    private val ticker = object : Runnable {
        override fun run() {
            val c = clock ?: return
            val dur = StreamState.durationMs
            if (!StreamState.loop && dur > 0 && c.positionUs() / 1000 >= dur) {
                c.pause()
                c.seekTo(dur * 1000)
                if (!endHandled) {
                    endHandled = true
                    if (isStreaming) {
                        StreamState.message = "Vídeo terminou. Encerrando a transmissão…"
                        // Dá 2 s para os últimos quadros saírem antes de encerrar
                        main.postDelayed({
                            if (isStreaming && StreamState.atEnd()) {
                                stopTransmission(StreamState.Status.FINISHED, "Vídeo terminou. Transmissão finalizada.")
                            }
                        }, 2000)
                    } else {
                        StreamState.message = "Vídeo chegou ao fim."
                    }
                }
            } else if (endHandled && !StreamState.atEnd()) {
                endHandled = false
            }
            main.postDelayed(this, 250)
        }
    }

    // ------------------------------------------------------------------
    // Transmissão
    // ------------------------------------------------------------------

    /** Liga o envio RTMP em cima do player. Retorna null se começou, ou a mensagem de erro. */
    fun startTransmission(url: String, bitrateKbps: Int, platform: String, autoPlayOnConnect: Boolean): String? {
        val s = stream ?: return "Escolha um vídeo primeiro."
        if (s.isStreaming) return null
        stopping = false

        // Vídeo já no fim: volta para o começo parado (fluxo: entra no ar e dá o play)
        if (StreamState.atEnd()) restart(false)

        // Qualidade diferente da preparada: prepara de novo (precisa parar a prévia um instante)
        if (bitrateKbps != preparedKbps) {
            val hadPreview = s.isOnPreview
            try { if (hadPreview) s.stopPreview() } catch (_: Throwable) {}
            val ok = try { s.prepareVideo(prepW, prepH, bitrateKbps * 1000, FPS, 2, 0) } catch (_: Throwable) { false }
            if (ok) preparedKbps = bitrateKbps
            applyPreview()
            if (!ok) return "Não consegui preparar o vídeo nessa qualidade. Tente outra opção de Mbps."
        }

        StreamState.resetTransmission()
        StreamState.platform = platform
        StreamState.targetBitrateBps = bitrateKbps * 1000L + AUDIO_BITRATE
        StreamState.status = StreamState.Status.CONNECTING
        StreamState.message = "Conectando ao servidor…"
        autoPlay = autoPlayOnConnect
        autoPlayDone = false
        audio?.activate()
        try {
            s.startStream(url)
        } catch (e: Throwable) {
            StreamState.status = StreamState.Status.ERROR
            StreamState.message = "Erro ao iniciar a transmissão: ${e.message}"
            return StreamState.message
        }
        applyPreview()
        return null
    }

    /** Desliga o envio. O player continua como está (exceto em erro: pausa para não perder o ponto). */
    fun stopTransmission(status: StreamState.Status, msg: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { stopTransmission(status, msg) }
            return
        }
        if (stopping) return
        stopping = true
        val s = stream
        try { if (s?.isStreaming == true) s.stopStream() } catch (_: Throwable) {}
        if (status == StreamState.Status.ERROR) clock?.pause()
        StreamState.status = status
        StreamState.message = msg
        StreamState.bitrateBps = 0L
        // A biblioteca pode ter parado a prévia junto: religa
        applyPreview()
        if (!uiVisible) {
            clock?.pause()
            audio?.deactivate()
        }
        stopping = false
        onTransmissionEnded?.invoke()
    }

    // ------------------------------------------------------------------
    // Callbacks da conexão RTMP
    // ------------------------------------------------------------------
    override fun onConnectionStarted(url: String) {
        if (StreamState.status != StreamState.Status.RECONNECTING) {
            StreamState.status = StreamState.Status.CONNECTING
            StreamState.message = "Conectando ao servidor…"
        }
    }

    override fun onConnectionSuccess() {
        main.post {
            if (!isStreaming) return@post
            StreamState.status = StreamState.Status.LIVE
            if (StreamState.liveSinceMs == 0L) StreamState.liveSinceMs = System.currentTimeMillis()
            if (autoPlay && !autoPlayDone) {
                autoPlayDone = true
                if (!StreamState.isPlaying) play()
            } else {
                StreamState.message = when {
                    StreamState.reconnects > 0 -> "Reconectado (${StreamState.reconnects}x)."
                    StreamState.isPlaying -> "No ar • vídeo rodando."
                    StreamState.positionMs() == 0L -> "No ar, mostrando o primeiro quadro. Toque em DAR PLAY quando quiser começar."
                    else -> "No ar • vídeo pausado. Toque em CONTINUAR quando quiser."
                }
            }
        }
    }

    override fun onConnectionFailed(reason: String) {
        main.post {
            if (stopping || !isStreaming) return@post
            val client = stream?.getStreamClient()
            if (client != null && client.reTry(RETRY_DELAY_MS, reason)) {
                StreamState.reconnects++
                StreamState.status = StreamState.Status.RECONNECTING
                StreamState.message = "Conexão caiu ($reason). Tentando reconectar…"
            } else {
                stopTransmission(
                    StreamState.Status.ERROR,
                    "Falha na conexão: $reason. Confira a URL, a key e se a live está aberta na plataforma. O vídeo foi pausado."
                )
            }
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        StreamState.bitrateBps = bitrate
    }

    override fun onDisconnect() {
        if (!stopping && StreamState.status == StreamState.Status.LIVE) {
            StreamState.message = "Desconectado do servidor."
        }
    }

    override fun onAuthError() {
        stopTransmission(StreamState.Status.ERROR, "Erro de autenticação: a stream key foi recusada.")
    }

    override fun onAuthSuccess() {}
}
