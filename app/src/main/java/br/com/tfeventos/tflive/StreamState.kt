package br.com.tfeventos.tflive

import com.pedro.library.generic.GenericStream

/**
 * Estado compartilhado entre o motor (Engine), o serviço de transmissão e a tela.
 * - "Player": o vídeo carregado, que toca/pausa com ou sem transmissão (clock).
 * - "Transmissão": o envio RTMP (status).
 */
object StreamState {

    /** Estado da TRANSMISSÃO (o player tem estado próprio: isPlaying / positionMs). */
    enum class Status { IDLE, CONNECTING, LIVE, RECONNECTING, FINISHED, ERROR }

    @Volatile var status: Status = Status.IDLE
    @Volatile var message: String = ""
    @Volatile var platform: String = ""
    @Volatile var durationMs: Long = 0L          // duração do arquivo
    @Volatile var loop: Boolean = false          // vale na hora, para o player e para a transmissão
    @Volatile var bitrateBps: Long = 0L          // taxa real de envio
    @Volatile var targetBitrateBps: Long = 0L    // vídeo + áudio configurados
    @Volatile var reconnects: Int = 0
    @Volatile var liveSinceMs: Long = 0L         // quando a transmissão entrou no ar
    @Volatile var clock: PlaybackClock? = null   // relógio do player (existe enquanto há vídeo carregado)
    @Volatile var lastPositionMs: Long = 0L

    /** Monitor de áudio no celular (não mexe no áudio da transmissão). */
    @Volatile var monitorOn: Boolean = false

    /** Motor de vídeo (prévia e medidor de internet usam). */
    @Volatile var stream: GenericStream? = null

    /** Ajuste fino de sincronia: quanto o áudio sai depois do vídeo (ms). Vale na hora. */
    @Volatile var audioOffsetMs: Int = 80

    /** Está transmitindo (conectando, no ar ou reconectando)? */
    val isActive: Boolean
        get() = status == Status.CONNECTING || status == Status.LIVE || status == Status.RECONNECTING

    /** Há um vídeo carregado no player? */
    val isLoaded: Boolean
        get() = clock != null

    val isPlaying: Boolean
        get() = clock?.isPlaying == true

    /** Posição do vídeo (considera pausas, reinício e loop). */
    fun positionMs(): Long {
        val c = clock ?: return lastPositionMs
        val p = c.positionUs() / 1000
        return when {
            durationMs <= 0 -> p
            loop -> p % durationMs
            else -> p.coerceAtMost(durationMs)
        }
    }

    /** O vídeo chegou ao fim (sem loop)? */
    fun atEnd(): Boolean = !loop && durationMs > 0 && positionMs() >= durationMs - 50

    /** Quanto falta para o vídeo acabar (-1 se não dá para calcular). */
    fun remainingMs(): Long =
        if (durationMs > 0 && !loop) (durationMs - positionMs()).coerceAtLeast(0) else -1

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

    fun format(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }
}
