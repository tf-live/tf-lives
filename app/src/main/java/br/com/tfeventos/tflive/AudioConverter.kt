package br.com.tfeventos.tflive

import kotlin.math.floor

/**
 * Converte o PCM decodificado (qualquer taxa / qualquer nº de canais)
 * para a taxa e os canais da transmissão. É isso que evita o áudio
 * "em câmera lenta" quando o arquivo não é 48 kHz estéreo.
 * Interpolação linear, mantendo a continuidade entre um bloco e outro.
 */
class Resampler {
    private var pos = 0.0          // posição (em quadros) dentro do bloco atual
    private var lastL = 0f
    private var lastR = 0f
    private var hasLast = false

    fun process(input: ShortArray, inCh: Int, inRate: Int, outCh: Int, outRate: Int): ShortArray {
        val ch = if (inCh < 1) 1 else inCh
        val n = input.size / ch
        if (n == 0 || inRate <= 0 || outRate <= 0) return ShortArray(0)

        val l = FloatArray(n)
        val r = FloatArray(n)
        for (i in 0 until n) {
            val base = i * ch
            if (ch == 1) {
                l[i] = input[base].toFloat()
                r[i] = l[i]
            } else {
                // 2 canais ou mais: usa frente esquerda / frente direita
                l[i] = input[base].toFloat()
                r[i] = input[base + 1].toFloat()
            }
        }

        val step = inRate.toDouble() / outRate.toDouble()
        var p = pos
        if (!hasLast && p < 0) p = 0.0
        val maxOut = ((n - p) / step).toInt() + 2
        val out = ShortArray(maxOut.coerceAtLeast(0) * outCh)
        var o = 0
        while (p < n - 1) {
            val i0 = floor(p).toInt()
            val frac = (p - i0).toFloat()
            val l0 = if (i0 < 0) lastL else l[i0]
            val r0 = if (i0 < 0) lastR else r[i0]
            val l1 = l[i0 + 1]
            val r1 = r[i0 + 1]
            val lv = l0 + (l1 - l0) * frac
            val rv = r0 + (r1 - r0) * frac
            if (o + outCh > out.size) break
            if (outCh == 2) {
                out[o++] = clamp(lv)
                out[o++] = clamp(rv)
            } else {
                out[o++] = clamp((lv + rv) / 2f)
            }
            p += step
        }
        pos = p - n
        lastL = l[n - 1]
        lastR = r[n - 1]
        hasLast = true
        return out.copyOf(o)
    }

    private fun clamp(v: Float): Short =
        v.coerceIn(-32768f, 32767f).toInt().toShort()
}

/**
 * Fila de áudio com horário: cada pedaço guarda o horário (no programa) da primeira amostra.
 * [fill] monta um bloco com o áudio do horário pedido — copia o áudio contínuo e só corrige
 * (silêncio ou pulo) quando ele sai da janela de tolerância. Não depende de Android (testável).
 */
class AudioTimeline(
    private val rate: Int,
    private val channels: Int,
    private val aheadTolUs: Long = 15_000L,
    private val behindTolUs: Long = 30_000L
) {
    private class Chunk(val startUs: Long, val data: ShortArray) {
        var read = 0   // amostras já usadas (contando todos os canais)
    }

    private val queue = ArrayDeque<Chunk>()

    fun add(startUs: Long, data: ShortArray) {
        if (data.isNotEmpty()) queue.addLast(Chunk(startUs, data))
    }

    fun clear() = queue.clear()

    fun isEmpty() = queue.isEmpty()

    /** Horário do fim do áudio já preparado (ou [fallback] se a fila está vazia). */
    fun endUs(fallback: Long): Long {
        val last = queue.lastOrNull() ?: return fallback
        return last.startUs + (last.data.size / channels) * 1_000_000L / rate
    }

    /** Preenche [block] (já zerado) com o áudio que começa no horário [targetUs]. */
    fun fill(block: ShortArray, targetUs: Long) {
        val frames = block.size / channels
        var pos = 0
        var guard = 0
        var catchingUp = false   // começou a pular: vai até o ponto exato (não só até a tolerância)
        while (pos < frames && guard++ < 256) {
            val c = queue.firstOrNull() ?: break
            val cFrames = c.data.size / channels
            val readF = c.read / channels
            if (readF >= cFrames) {
                queue.removeFirst()
                continue
            }
            val headUs = c.startUs + readF * 1_000_000L / rate
            val wantUs = targetUs + pos * 1_000_000L / rate
            val diff = headUs - wantUs
            if (diff > aheadTolUs) {
                // Áudio ainda no futuro: silêncio até ele
                val n = minOf(frames - pos, (diff * rate / 1_000_000L).toInt())
                if (n <= 0) break
                pos += n
                continue
            }
            if (diff < -behindTolUs || (catchingUp && diff < -1_000L)) {
                // Áudio atrasado: pula até alcançar
                catchingUp = true
                val skip = minOf(cFrames - readF, ((-diff) * rate / 1_000_000L).toInt().coerceAtLeast(1))
                c.read += skip * channels
                if (c.read >= c.data.size) queue.removeFirst()
                continue
            }
            catchingUp = false
            val n = minOf(frames - pos, cFrames - readF)
            System.arraycopy(c.data, c.read, block, pos * channels, n * channels)
            c.read += n * channels
            pos += n
            if (c.read >= c.data.size) queue.removeFirst()
        }
    }
}
