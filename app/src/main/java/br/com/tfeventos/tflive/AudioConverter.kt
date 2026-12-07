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

/** Fila circular de amostras PCM 16 bits. */
class ShortFifo(initialCapacity: Int) {
    private var buf = ShortArray(initialCapacity.coerceAtLeast(1024))
    private var readPos = 0
    private var writePos = 0
    var size = 0
        private set

    fun write(data: ShortArray) {
        if (data.isEmpty()) return
        if (size + data.size > buf.size) grow(size + data.size)
        for (v in data) {
            buf[writePos] = v
            writePos = (writePos + 1) % buf.size
        }
        size += data.size
    }

    /** Lê até dst.size amostras; o que faltar fica em silêncio (zero). Retorna quantas leu. */
    fun read(dst: ShortArray): Int {
        val n = minOf(size, dst.size)
        for (i in 0 until n) {
            dst[i] = buf[readPos]
            readPos = (readPos + 1) % buf.size
        }
        for (i in n until dst.size) dst[i] = 0
        size -= n
        return n
    }

    /** Descarta até n amostras do começo da fila. Retorna quantas descartou. */
    fun skip(n: Int): Int {
        val k = minOf(size, n.coerceAtLeast(0))
        readPos = (readPos + k) % buf.size
        size -= k
        return k
    }

    fun clear() {
        readPos = 0
        writePos = 0
        size = 0
    }

    private fun grow(min: Int) {
        var cap = buf.size * 2
        while (cap < min) cap *= 2
        val nb = ShortArray(cap)
        for (i in 0 until size) nb[i] = buf[(readPos + i) % buf.size]
        buf = nb
        readPos = 0
        writePos = size
    }
}
