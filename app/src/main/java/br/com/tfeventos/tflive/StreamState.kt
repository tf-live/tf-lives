package br.com.tfeventos.tflive

/**
 * Estado compartilhado entre o serviço de transmissão e a tela.
 * O serviço escreve; a tela lê a cada segundo.
 */
object StreamState {

    enum class Status { IDLE, CONNECTING, LIVE, RECONNECTING, FINISHED, ERROR }

    @Volatile var status: Status = Status.IDLE
    @Volatile var message: String = ""
    @Volatile var platform: String = ""
    @Volatile var startedAtMs: Long = 0L      // quando o vídeo começou a ser lido
    @Volatile var durationMs: Long = 0L       // duração do arquivo
    @Volatile var loop: Boolean = false
    @Volatile var bitrateBps: Long = 0L       // taxa real de envio
    @Volatile var reconnects: Int = 0

    val isActive: Boolean
        get() = status == Status.CONNECTING || status == Status.LIVE || status == Status.RECONNECTING

    fun elapsedMs(): Long =
        if (startedAtMs == 0L) 0L else System.currentTimeMillis() - startedAtMs

    /** Posição atual no vídeo (considera o loop). */
    fun positionMs(): Long {
        val e = elapsedMs()
        return when {
            durationMs <= 0 -> e
            loop -> e % durationMs
            else -> e.coerceAtMost(durationMs)
        }
    }

    fun reset() {
        status = Status.IDLE
        message = ""
        startedAtMs = 0L
        bitrateBps = 0L
        reconnects = 0
    }

    fun format(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return "%02d:%02d:%02d".format(h, m, s)
    }
}
