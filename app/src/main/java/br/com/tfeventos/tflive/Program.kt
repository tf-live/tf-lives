package br.com.tfeventos.tflive

import android.net.Uri

/** Um vídeo escolhido para um espaço (slot) do programa. */
data class SlotMedia(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val width: Int,        // largura de exibição (rotação já considerada)
    val height: Int,
    val hasAudio: Boolean
) {
    /** Proporção da imagem (largura / altura). */
    val aspect: Float
        get() = if (width > 0 && height > 0) width.toFloat() / height else 16f / 9f

    val shortSide: Int
        get() = minOf(width, height)
}

/**
 * O programa: 3 espaços de vídeo tocados em sequência — Abertura → Principal → Encerramento.
 * Espaços vazios são pulados. Cada espaço pode ter LOOPING:
 *  - desligado: toca 1 vez e passa para o próximo;
 *  - N vezes: toca N vezes no total e depois passa;
 *  - infinito: repete até o looping ser desligado (aí termina a passada atual e passa).
 *
 * Linha do tempo: cada passada (Play) tem um início no relógio do programa ([PlaybackClock]).
 * A decisão "repetir ou passar para o próximo" é tomada UMA vez, pela primeira parte do app
 * que chega ao fim da passada (leitor de vídeo, leitor de áudio ou o vigia do Engine), e vale
 * para todas — é isso que mantém imagem e som juntos nas trocas.
 */
object Program {

    const val COUNT = 3
    val titles = arrayOf("Abertura", "Principal", "Encerramento")
    const val MAIN = 1

    class Slot {
        @Volatile var media: SlotMedia? = null
        @Volatile var loopOn: Boolean = false
        @Volatile var loopTimes: Int = 2          // total de vezes que o vídeo toca (looping com número)
        @Volatile var loopInfinite: Boolean = false
    }

    val slots = Array(COUNT) { Slot() }

    /** Uma passada de um vídeo na linha do tempo do programa. */
    class Play(
        val index: Int,
        val gen: Int,
        val slot: Int,
        val pass: Int,
        val startUs: Long,
        val media: SlotMedia
    ) {
        val durUs: Long get() = media.durationMs * 1000L
        val endUs: Long get() = startUs + durUs
    }

    /** Muda a cada salto (reiniciar, próximo, ir para um espaço). Os leitores recomeçam ao ver a mudança. */
    @Volatile
    var generation = 0
        private set

    private val plays = ArrayList<Play>()
    private var base = 0              // índice (Play.index) da primeira passada guardada na lista
    private var endDecided = false    // já foi decidido que depois da última passada o programa acaba

    fun hasAnyMedia(): Boolean = slots.any { it.media != null }

    fun firstSlotWithMedia(): Int = slots.indexOfFirst { it.media != null }

    /** Próximo espaço com vídeo depois de [slot] (-1 se não há). */
    fun nextSlotWithMedia(slot: Int): Int {
        for (j in slot + 1 until COUNT) if (slots[j].media != null) return j
        return -1
    }

    /** Vídeo de referência para a resolução da transmissão: o Principal, ou o primeiro que houver. */
    fun referenceMedia(): SlotMedia? = slots[MAIN].media ?: slots.firstOrNull { it.media != null }?.media

    /**
     * Salta para o começo do espaço [slot]: o relógio vai para 0 (pausado) e a linha do tempo
     * recomeça ali. Feito junto, sob a mesma trava, para os leitores nunca verem um sem o outro.
     */
    @Synchronized
    fun jump(slot: Int, clock: PlaybackClock): Play? {
        val m = slots.getOrNull(slot)?.media ?: return null
        clock.pause()
        clock.seekTo(0)
        generation++
        plays.clear()
        base = 0
        endDecided = false
        val p = Play(0, generation, slot, 1, 0L, m)
        plays.add(p)
        return p
    }

    /** Esvazia a linha do tempo (sem vídeos). */
    @Synchronized
    fun clearTimeline() {
        generation++
        plays.clear()
        base = 0
        endDecided = false
    }

    /** Para os leitores: geração atual, posição do relógio e a passada que cobre essa posição. */
    @Synchronized
    fun locate(clock: PlaybackClock): Triple<Int, Long, Play?> {
        val pos = clock.positionUs()
        return Triple(generation, pos, playAtLocked(pos))
    }

    /** Passada que cobre [posUs] (decide as próximas se o relógio já passou do fim). */
    @Synchronized
    fun playAt(posUs: Long): Play? = playAtLocked(posUs)

    /** Próxima passada depois de [p]: decide na primeira vez e depois devolve sempre a mesma. null = fim. */
    @Synchronized
    fun next(p: Play): Play? = nextLocked(p)

    /** [p] é a última passada do programa (já decidido que não vem nada depois)? */
    @Synchronized
    fun isLast(p: Play): Boolean = isLastLocked(p)

    /** Quanto falta para o programa acabar a partir de [posUs] (µs), ou -1 se há looping infinito pela frente. */
    @Synchronized
    fun remainingUs(posUs: Long): Long {
        val cur = playAtLocked(posUs) ?: return 0L
        var rem = (cur.endUs - posUs).coerceAtLeast(0L)
        // Passadas já decididas depois da atual
        var last = cur
        var k = cur.index + 1
        while (true) {
            val p = get(k) ?: break
            rem += p.durUs
            last = p
            k++
        }
        if (isLastLocked(last)) return rem
        // O resto ainda não foi decidido: estima pela configuração atual
        val s = slots[last.slot]
        if (s.loopOn) {
            if (s.loopInfinite) return -1L
            rem += (s.loopTimes - last.pass).coerceAtLeast(0) * last.durUs
        }
        for (j in last.slot + 1 until COUNT) {
            val sl = slots[j]
            val m = sl.media ?: continue
            if (sl.loopOn && sl.loopInfinite) return -1L
            val times = if (sl.loopOn) sl.loopTimes.coerceAtLeast(1) else 1
            rem += times * m.durationMs * 1000L
        }
        return rem
    }

    // ------------------------------------------------------------------

    private fun get(index: Int): Play? = plays.getOrNull(index - base)

    private fun playAtLocked(posUs: Long): Play? {
        if (plays.isEmpty()) return null
        var i = plays.size - 1
        while (i > 0 && plays[i].startUs > posUs) i--
        var p = plays[i]
        while (posUs >= p.endUs) {
            val n = nextLocked(p) ?: return p
            p = n
        }
        return p
    }

    private fun isLastLocked(p: Play): Boolean =
        p.gen == generation && endDecided && p.index == base + plays.size - 1

    private fun nextLocked(p: Play): Play? {
        if (p.gen != generation) return null
        get(p.index + 1)?.let { return it }
        if (p.index + 1 < base) return null                       // muito antiga (não deve acontecer)
        if (p.index != base + plays.size - 1) return null         // buraco (não deve acontecer)
        if (endDecided) return null

        val s = slots[p.slot]
        val again = s.loopOn && p.durUs > 0 && (s.loopInfinite || p.pass < s.loopTimes)
        var n: Play? = null
        if (again) {
            n = Play(p.index + 1, p.gen, p.slot, p.pass + 1, p.endUs, p.media)
        } else {
            for (j in p.slot + 1 until COUNT) {
                val m = slots[j].media ?: continue
                n = Play(p.index + 1, p.gen, j, 1, p.endUs, m)
                break
            }
        }
        if (n == null) {
            endDecided = true
        } else {
            plays.add(n)
            // Looping infinito de vídeo curto por horas: guarda só as passadas recentes
            if (plays.size > 256) {
                val drop = 128
                plays.subList(0, drop).clear()
                base += drop
            }
        }
        return n
    }
}
