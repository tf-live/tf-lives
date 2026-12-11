package br.com.tfeventos.tflive

import com.pedro.library.generic.GenericStream

/**
 * Estado compartilhado entre o motor (Engine), o serviço de transmissão e a tela.
 * - "Player": o programa (Abertura → Principal → Encerramento), que toca/pausa com ou sem live.
 * - "Transmissão": o envio RTMP (status).
 */
object StreamState {

    /** Estado da TRANSMISSÃO (o player tem estado próprio: isPlaying / curSlot...). */
    enum class Status { IDLE, CONNECTING, LIVE, RECONNECTING, FINISHED, ERROR }

    @Volatile var status: Status = Status.IDLE
    @Volatile var message: String = ""
    @Volatile var platform: String = ""
    @Volatile var bitrateBps: Long = 0L          // taxa real de envio
    @Volatile var targetBitrateBps: Long = 0L    // vídeo + áudio configurados
    @Volatile var reconnects: Int = 0
    @Volatile var liveSinceMs: Long = 0L         // quando a transmissão entrou no ar
    @Volatile var clock: PlaybackClock? = null   // relógio do programa (existe enquanto há vídeo)

    // Player (atualizado pelo vigia do Engine)
    @Volatile var curSlot: Int = -1              // 0 Abertura, 1 Principal, 2 Encerramento
    @Volatile var curPass: Int = 1               // qual vez o vídeo está tocando (looping)
    @Volatile var curPosMs: Long = 0L            // posição dentro do vídeo atual
    @Volatile var curDurMs: Long = 0L            // duração do vídeo atual
    @Volatile var programRemainingMs: Long = 0L  // quanto falta para o programa acabar (-1 = looping infinito)
    @Volatile var programEnded: Boolean = false

    /** Monitor de áudio no celular (não mexe no áudio da transmissão). */
    @Volatile var monitorOn: Boolean = false

    /** Motor de vídeo (prévia e medidor de internet usam). */
    @Volatile var stream: GenericStream? = null

    /** Ajuste fino de sincronia: quanto o áudio sai depois do vídeo (ms). Vale na hora. */
    @Volatile var audioOffsetMs: Int = 0

    /** Está transmitindo (conectando, no ar ou reconectando)? */
    val isActive: Boolean
        get() = status == Status.CONNECTING || status == Status.LIVE || status == Status.RECONNECTING

    /** Há vídeo carregado no player? */
    val isLoaded: Boolean
        get() = clock != null

    val isPlaying: Boolean
        get() = clock?.isPlaying == true

    /** O programa está parado bem no começo (primeiro vídeo, 1ª vez, 00:00)? */
    fun atProgramStart(): Boolean =
        isLoaded && !isPlaying && !programEnded && curPass == 1 && curPosMs == 0L &&
            curSlot == Program.firstSlotWithMedia()

    /** Há quanto tempo a transmissão está no ar. */
    fun liveForMs(): Long =
        if (liveSinceMs == 0L) 0L else System.currentTimeMillis() - liveSinceMs

    /** Zera só os dados da transmissão (o player continua como está). */
    fun resetTransmission() {
        status = Status.IDLE
        message = ""
        bitrateBps = 0L
        reconnects = 0
        liveSinceMs = 0L
    }

    /** Zera os dados do player (motor solto). */
    fun resetPlayer() {
        curSlot = -1
        curPass = 1
        curPosMs = 0L
        curDurMs = 0L
        programRemainingMs = 0L
        programEnded = false
    }

    fun format(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }
}
