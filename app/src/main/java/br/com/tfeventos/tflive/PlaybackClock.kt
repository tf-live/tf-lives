package br.com.tfeventos.tflive

/**
 * Relógio de reprodução do vídeo. Vídeo e áudio seguem este relógio,
 * então play/pausa ficam sempre sincronizados.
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

    /** Posição atual em microssegundos. */
    @Synchronized
    fun positionUs(): Long =
        if (isPlaying) basePosUs + (System.nanoTime() - startNanos) / 1000 else basePosUs
}
