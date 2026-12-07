package br.com.tfeventos.tflive

import com.pedro.library.generic.GenericStream

/**
 * Estado compartilhado entre o serviço de transmissão e a tela.
 * O serviço escreve; a tela lê a cada meio segundo.
 */
object StreamState {

    enum class Status { IDLE, CONNECTING, LIVE, RECONNECTING, FINISHED, ERROR }

    @Volatile var status: Status = Status.IDLE
    @Volatile var message: String = ""
    @Volatile var platform: String = ""
    @Volatile var durationMs: Long = 0L          // duração do arquivo
    @Volatile var loop: Boolean = false
    @Volatile var bitrateBps: Long = 0L          // taxa real de envio
    @Volatile var targetBitrateBps: Long = 0L    // vídeo + áudio configurados
    @Volatile var reconnects: Int = 0
    @Volatile var liveSinceMs: Long = 0L         // quando a transmissão entrou no ar
    @Volatile var clock: PlaybackClock? = null
    @Volatile var lastPositionMs: Long = 0L      // posição guardada ao encerrar

    /** Transmissão atual (prévia ao vivo e medidor de internet usam). */
    @Volatile var stream: GenericStream? = null

    /** Ajuste fino de sincronia: quanto o áudio sai depois do vídeo (ms). Vale na hora. */
    @Volatile var audioOffsetMs: Int = 80

    val isActive: Boolean
        get() = status == Status.CONNECTING || status == Status.LIVE || status == Status.RECONNECTING

    val isPlaying: Boolean
        get() = clock?.isPlaying == true

    /** Quanto do vídeo já foi transmitido (considera pausas, reinício e loop). */
    fun positionMs(): Long {
        val c = clock ?: return lastPositionMs
        val p = c.positionUs() / 1000
        return when {
            durationMs <= 0 -> p
            loop -> p % durationMs
            else -> p.coerceAtMost(durationMs)
        }
    }

    /** Quanto falta para o vídeo acabar (-1 se não dá para calcular). */
    fun remainingMs(): Long =
        if (durationMs > 0 && !loop) (durationMs - positionMs()).coerceAtLeast(0) else -1

    /** Há quanto tempo a transmissão está no ar. */
    fun liveForMs(): Long =
        if (liveSinceMs == 0L) 0L else System.currentTimeMillis() - liveSinceMs

    fun reset() {
        status = Status.IDLE
        message = ""
        bitrateBps = 0L
        reconnects = 0
        liveSinceMs = 0L
        clock = null
        lastPositionMs = 0L
        stream = null
    }

    fun format(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }
}
