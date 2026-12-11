package br.com.tfeventos.tflive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.pedro.common.ConnectChecker
import com.pedro.library.generic.GenericStream

/**
 * Motor do app: um "player" do PROGRAMA (Abertura → Principal → Encerramento) que funciona
 * sempre, com ou sem transmissão.
 * - Play / pausa / reiniciar / próximo / ir para um vídeo a qualquer momento.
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
    private var video: ProgramVideoSource? = null
    private var audio: ProgramAudioSource? = null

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
    private var playToken = 0

    /** O serviço é avisado quando a transmissão termina (para sair do primeiro plano). */
    var onTransmissionEnded: (() -> Unit)? = null

    val isStreaming: Boolean
        get() = stream?.isStreaming == true

    // ------------------------------------------------------------------
    // Montar / soltar o motor
    // ------------------------------------------------------------------

    /**
     * Deixa o motor pronto para os vídeos escolhidos. Cria na primeira vez; fora do ar,
     * ajusta a resolução se o vídeo de referência (o Principal) mudou.
     * Retorna null se deu certo, ou a mensagem de erro.
     */
    fun refresh(context: Context, bitrateKbps: Int): String? {
        val ref = Program.referenceMedia()
        if (ref == null) {
            if (!isStreaming) release()
            return null
        }
        val (w, h) = streamSize(ref.width, ref.height)
        val s = stream
        if (s == null) return create(context, w, h, bitrateKbps)
        if (!isStreaming && (w != prepW || h != prepH)) {
            val hadPreview = s.isOnPreview
            try { if (hadPreview) s.stopPreview() } catch (_: Throwable) {}
            val ok = try { s.prepareVideo(w, h, preparedKbps * 1000, FPS, 2, 0) } catch (_: Throwable) { false }
            if (ok) {
                prepW = w
                prepH = h
            }
            applyPreview()
            if (!ok) return "Não consegui preparar o vídeo nessa resolução (${w}×$h)."
        }
        return null
    }

    private fun create(context: Context, w: Int, h: Int, bitrateKbps: Int): String? {
        val app = context.applicationContext
        val clk = PlaybackClock()
        val v = ProgramVideoSource(app, clk)
        val a = ProgramAudioSource(app, clk)
        val s = try {
            GenericStream(app, this, v, a)
        } catch (e: Throwable) {
            return "Erro ao iniciar o motor de vídeo: ${e.message}"
        }
        val videoOk = try { s.prepareVideo(w, h, bitrateKbps * 1000, FPS, 2, 0) } catch (_: Throwable) { false }
        if (!videoOk) {
            try { s.release() } catch (_: Throwable) {}
            return "Não consegui preparar o vídeo (${w}×$h). Tente um MP4 H.264 de até 1080p."
        }
        val audioOk = try { s.prepareAudio(AUDIO_RATE, true, AUDIO_BITRATE) } catch (_: Throwable) { false }
        if (!audioOk) {
            try { s.release() } catch (_: Throwable) {}
            return "Não consegui preparar o áudio."
        }
        // Continua desenhando o quadro parado durante a pausa
        try { s.getGlInterface().setForceRender(true, FPS) } catch (_: Throwable) {}
        try { s.getStreamClient().setReTries(MAX_RETRIES) } catch (_: Throwable) {}

        stream = s
        clock = clk
        video = v
        audio = a
        prepW = w
        prepH = h
        preparedKbps = bitrateKbps
        endHandled = false
        StreamState.clock = clk
        StreamState.stream = s
        Program.jump(Program.firstSlotWithMedia(), clk)
        a.setMonitor(StreamState.monitorOn)
        if (uiVisible) a.activate()
        applyPreview()
        main.removeCallbacks(ticker)
        main.post(ticker)
        return null
    }

    /** Solta tudo (sem vídeos, ou app fechado sem transmissão). */
    fun release() {
        main.removeCallbacks(ticker)
        playToken++
        val s = stream
        stream = null
        StreamState.stream = null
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
        StreamState.clock = null
        StreamState.resetPlayer()
        Program.clearTimeline()
    }

    /** Resolução da transmissão: a do vídeo de referência, limitada a 1080p e com números pares. */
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
    // Vídeos do programa
    // ------------------------------------------------------------------

    /**
     * Um espaço ganhou/perdeu/trocou de vídeo. Fora do ar: se o programa ainda está no
     * começo, ou se mexeram no vídeo que está tocando, volta para o começo do programa.
     * No ar: só vale para quando o programa chegar nesse espaço.
     */
    fun onSlotChanged(slot: Int) {
        val c = clock ?: return
        if (isStreaming) return
        val first = Program.firstSlotWithMedia()
        if (first < 0) return
        val cur = Program.playAt(c.positionUs())
        val atStart = !c.isPlaying && cur != null && cur.index == 0 && cur.pass == 1 && c.positionUs() == 0L
        if (cur == null || atStart || StreamState.programEnded || cur.slot == slot ||
            Program.slots[cur.slot].media == null
        ) {
            jumpTo(first, false)
        }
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
            playToken++
            clock?.pause()
            audio?.deactivate()
        }
    }

    // ------------------------------------------------------------------
    // Player
    // ------------------------------------------------------------------

    fun play() {
        val c = clock ?: return
        if (StreamState.programEnded) {
            restartProgram(true)
            return
        }
        audio?.activate()
        c.play()
        StreamState.message = if (isStreaming) "Vídeo rodando na transmissão." else "Vídeo rodando (fora do ar)."
    }

    fun pause() {
        val c = clock ?: return
        playToken++
        c.pause()
        StreamState.message = if (isStreaming)
            "Vídeo pausado. A transmissão continua no ar com a imagem parada."
        else "Vídeo pausado."
    }

    /** Vai para o começo do espaço [slot] (com ou sem play logo em seguida). */
    fun jumpTo(slot: Int, playAfter: Boolean) {
        val c = clock ?: return
        if (Program.jump(slot, c) == null) return
        endHandled = false
        StreamState.programEnded = false
        updateNow()
        val token = ++playToken
        if (playAfter) {
            // Espera os leitores abrirem o vídeo antes de soltar o play
            main.postDelayed({
                if (token == playToken && clock === c) {
                    audio?.activate()
                    c.play()
                }
            }, 400)
        }
    }

    /** Volta para o começo do vídeo que está tocando. */
    fun restartCurrent(playAfter: Boolean) {
        val slot = StreamState.curSlot.takeIf { it >= 0 } ?: Program.firstSlotWithMedia()
        jumpTo(slot, playAfter)
        StreamState.message = if (playAfter) "Reiniciado do começo: ${title(slot)}." else "Voltou para o começo (parado): ${title(slot)}."
    }

    /** Volta para o começo do programa (primeiro vídeo). */
    fun restartProgram(playAfter: Boolean) {
        val first = Program.firstSlotWithMedia()
        jumpTo(first, playAfter)
        StreamState.message = if (playAfter) "Programa reiniciado do começo." else "Programa voltou para o começo e está parado."
    }

    /** Pula para o próximo vídeo do programa (mantém tocando se estava tocando). */
    fun skipToNext(): Boolean {
        val n = Program.nextSlotWithMedia(StreamState.curSlot)
        if (n < 0) return false
        val wasPlaying = StreamState.isPlaying
        jumpTo(n, wasPlaying)
        StreamState.message = "Pulou para: ${title(n)}."
        return true
    }

    fun setMonitor(on: Boolean) {
        StreamState.monitorOn = on
        audio?.setMonitor(on)
        if (on) audio?.activate()
    }

    private fun title(slot: Int) = Program.titles.getOrElse(slot) { "Vídeo" }

    /** Atualiza o estado na hora (sem esperar o vigia). */
    private fun updateNow() {
        val c = clock ?: return
        val pos = c.positionUs()
        val p = Program.playAt(pos)
        if (p != null) {
            StreamState.curSlot = p.slot
            StreamState.curPass = p.pass
            StreamState.curPosMs = ((pos - p.startUs) / 1000).coerceIn(0L, p.media.durationMs)
            StreamState.curDurMs = p.media.durationMs
        } else {
            StreamState.curSlot = -1
            StreamState.curPass = 1
            StreamState.curPosMs = 0L
            StreamState.curDurMs = 0L
        }
        val rem = Program.remainingUs(pos)
        StreamState.programRemainingMs = if (rem < 0) -1L else rem / 1000
    }

    /** Vigia: qual vídeo está tocando, quanto falta e o fim do programa. */
    private val ticker = object : Runnable {
        override fun run() {
            val c = clock ?: return
            val pos = c.positionUs()
            val p = Program.playAt(pos)
            if (p != null && Program.isLast(p) && pos >= p.endUs) {
                // Fim do programa: para no último quadro
                c.pause()
                c.seekTo(p.endUs)
                StreamState.programEnded = true
                if (!endHandled) {
                    endHandled = true
                    if (isStreaming) {
                        StreamState.message = "O programa terminou. Encerrando a transmissão…"
                        // Dá 2 s para os últimos quadros saírem antes de encerrar
                        main.postDelayed({
                            if (isStreaming && StreamState.programEnded) {
                                stopTransmission(StreamState.Status.FINISHED, "O programa terminou. Transmissão finalizada.")
                            }
                        }, 2000)
                    } else {
                        StreamState.message = "O programa chegou ao fim."
                    }
                }
            } else {
                StreamState.programEnded = false
                endHandled = false
            }
            updateNow()
            main.postDelayed(this, 100)
        }
    }

    // ------------------------------------------------------------------
    // Transmissão
    // ------------------------------------------------------------------

    /** Liga o envio RTMP em cima do player. Retorna null se começou, ou a mensagem de erro. */
    fun startTransmission(url: String, bitrateKbps: Int, platform: String, autoPlayOnConnect: Boolean): String? {
        val s = stream ?: return "Escolha pelo menos um vídeo primeiro."
        if (s.isStreaming) return null
        stopping = false

        // Programa já no fim: volta para o começo parado (fluxo: entra no ar e dá o play)
        if (StreamState.programEnded) restartProgram(false)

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
        if (status == StreamState.Status.ERROR) {
            playToken++
            clock?.pause()
        }
        StreamState.status = status
        StreamState.message = msg
        StreamState.bitrateBps = 0L
        // A biblioteca pode ter parado a prévia junto: religa
        applyPreview()
        if (!uiVisible) {
            playToken++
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
                    StreamState.atProgramStart() -> "No ar, mostrando o primeiro quadro. Toque em DAR PLAY quando quiser começar."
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
