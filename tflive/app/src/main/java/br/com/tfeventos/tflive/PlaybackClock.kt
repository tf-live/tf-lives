package br.com.tfeventos.tflive

/**
 * Relógio de reprodução do vídeo. Vídeo e áudio seguem este relógio,
 * então play/pausa/reinício ficam sempre sincronizados.
 */
class PlaybackClock {

    @Volatile
    var isPlaying: Boolean = false
        private set

    private var basePosUs = 0L
    private var startNanos = 0L

    @Synchronized
    fun play() {
        if (isPlaying) return
        startNanos = System.nanoTime()
        isPlaying = true
    }

    @Synchronized
    fun pause() {
        if (!isPlaying) return
        basePosUs += (System.nanoTime() - startNanos) / 1000
        isPlaying = false
    }

    /** Pula para uma posição (em microssegundos), mantendo o estado de play/pausa. */
    @Synchronized
    fun seekTo(positionUs: Long) {
        basePosUs = positionUs.coerceAtLeast(0)
        startNanos = System.nanoTime()
    }

    /** Posição atual em microssegundos. */
    @Synchronized
    fun positionUs(): Long =
        if (isPlaying) basePosUs + (System.nanoTime() - startNanos) / 1000 else basePosUs
}
