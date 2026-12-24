package com.tvespejo

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Ordena la voz del karaoke y la entrega pareja aunque la red no lo sea.
 *
 * - Con datos móviles los paquetes llegan a tirones: el colchón mide ese vaivén
 *   y crece solo lo necesario (en una red pareja queda en ~20 ms).
 * - Si un pedacito no llega, se continúa el tono que venía sonando y se une
 *   suavemente con lo siguiente, en vez de dejar un salto seco.
 * - Si se junta de más, se recorta un período de la voz: no se nota y el
 *   retraso vuelve a bajar.
 *
 * Trabaja en unidades de 10 ms (240 muestras a 24 kHz). No usa nada de Android
 * para poder probarse en la PC. [put] y [pull] se llaman desde hilos distintos.
 */
class KaraBuffer {
    companion object {
        const val UNIT = 240
        const val UNIT_MS = 10
        private const val MIN_UNITS = 2
        private const val MAX_UNITS = 30
        private const val FADE = 96

        const val V2_MAGIC = 0x4B
        const val V2_PCM = 480
        const val V2_BACKUP = 244

        /** Un byte por muestra (ley µ): calidad de voz limpia con la mitad de datos. */
        fun ulaw(b: Byte): Short {
            val u = b.toInt().inv() and 0xff
            val t = (((u and 0x0f) shl 3) + 0x84) shl ((u and 0x70) shr 4)
            return (if (u and 0x80 != 0) 0x84 - t else t - 0x84).toShort()
        }

        private val STEP = intArrayOf(7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
            73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
            724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428,
            4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
            27086, 29794, 32767)
        private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

        /** Copia de respaldo (ADPCM de 4 bits): predictor, índice y 480 muestras. */
        fun adpcm(b: ByteArray, off: Int): ShortArray {
            var p = ((b[off].toInt() and 0xff) or (b[off + 1].toInt() shl 8))
            var i = (b[off + 2].toInt() and 0xff).coerceIn(0, 88)
            val out = ShortArray(V2_PCM)
            for (n in 0 until V2_PCM) {
                val c = (b[off + 4 + n / 2].toInt() shr (if (n and 1 == 0) 0 else 4)) and 0x0f
                val s = STEP[i]
                var d = s shr 3
                if (c and 4 != 0) d += s
                if (c and 2 != 0) d += s shr 1
                if (c and 1 != 0) d += s shr 2
                p = (if (c and 8 != 0) p - d else p + d).coerceIn(-32768, 32767)
                i = (i + INDEX[c and 7]).coerceIn(0, 88)
                out[n] = p.toShort()
            }
            return out
        }
    }

    private val units = HashMap<Long, ShortArray>()
    private var next = -1L
    private var newest = -1L
    private var buffering = true
    private var target = 6

    // Vaivén de la red: llegada real menos la hora que le tocaba a cada paquete.
    private val late = LongArray(400)
    private var lateN = 0
    private var calmSince = 0L

    private val hist = ShortArray(960)
    private val fifo = ShortArray(4 * UNIT)
    private var fifoN = 0
    private var hidden = 0          // muestras inventadas seguidas
    private var period = 0
    private var phase = 0
    private var excess = 0

    var lost = 0; private set
    var stalls = 0; private set
    val delayMs: Int get() = synchronized(this) { target * UNIT_MS }

    @Synchronized
    fun reset() {
        units.clear(); next = -1; newest = -1; buffering = true; target = 6
        lateN = 0; calmSince = 0; fifoN = 0; hidden = 0; excess = 0; lost = 0; stalls = 0
        hist.fill(0)
    }

    /** Paquete nuevo: número (4 bytes), 20 ms de voz y copia de los dos anteriores. */
    fun putV2(b: ByteArray, nowMs: Long): Boolean {
        if (b.size < 6 + V2_PCM || b[0].toInt() != V2_MAGIC) return false
        val copies = b[1].toInt()
        if (copies !in 0..2 || b.size != 6 + V2_PCM + copies * V2_BACKUP) return false
        var seq = 0L
        for (i in 0..3) seq = seq or ((b[2 + i].toLong() and 0xff) shl (8 * i))
        val main = ShortArray(V2_PCM) { ulaw(b[6 + it]) }
        synchronized(this) {
            // Primero las copias, por si el que falta es justo el que toca sonar.
            for (c in copies downTo 1) {
                val s = seq - c
                if (s < 0 || (s * 2 + 1 < next) || units.containsKey(s * 2)) continue
                split(s, adpcm(b, 6 + V2_PCM + (c - 1) * V2_BACKUP))
            }
            split(seq, main)
            arrived(seq * 2 + 1, nowMs)
        }
        return true
    }

    /** Formato anterior: un trozo de 10 ms por mensaje. */
    @Synchronized
    fun putUnit(seq: Long, s: ShortArray, nowMs: Long) {
        if (s.size != UNIT) return
        store(seq, s)
        arrived(seq, nowMs)
    }

    private fun split(seq: Long, s: ShortArray) {
        store(seq * 2, s.copyOfRange(0, UNIT))
        store(seq * 2 + 1, s.copyOfRange(UNIT, 2 * UNIT))
    }

    private fun store(seq: Long, s: ShortArray) {
        if (newest >= 0 && abs(seq - newest) > 500) { units.clear(); next = -1; newest = -1; buffering = true; lateN = 0 }
        if (next >= 0 && seq < next) return
        units[seq] = s
        if (seq > newest) newest = seq
    }

    private fun arrived(seq: Long, now: Long) {
        late[lateN++ % late.size] = now - seq * UNIT_MS
        if (lateN % 8 != 0) return
        val v = late.copyOf(min(lateN, late.size)); v.sort()
        // Lo que tardan casi todos (97 de cada 100) frente al más rápido.
        val spread = v[((v.size - 1) * 97) / 100] - v[0]
        val want = ((spread + UNIT_MS - 1) / UNIT_MS + 1).toInt().coerceIn(MIN_UNITS, MAX_UNITS)
        if (want >= target) { target = want; calmSince = now }
        else if (lateN > 100 && now - calmSince > 1000) { target--; calmSince = now }
    }

    /** Siguientes 10 ms para el parlante. Devuelve false si es silencio. */
    @Synchronized
    fun pull(out: ShortArray): Boolean {
        while (fifoN < UNIT) if (!fill()) break
        if (fifoN < UNIT) {
            // No hay nada que sonar: se alarga el tono unos milisegundos y se apaga.
            hide(out, fifoN)
            System.arraycopy(fifo, 0, out, 0, fifoN)
            fifoN = 0
        } else {
            System.arraycopy(fifo, 0, out, 0, UNIT)
            fifoN -= UNIT
            System.arraycopy(fifo, UNIT, fifo, 0, fifoN)
        }
        System.arraycopy(hist, UNIT, hist, 0, hist.size - UNIT)
        System.arraycopy(out, 0, hist, hist.size - UNIT, UNIT)
        return hidden < FADE_OUT
    }

    private fun fill(): Boolean {
        val depth = if (newest < 0) 0 else units.size
        if (buffering) {
            if (depth < target) return false
            buffering = false
            next = units.keys.min()
            excess = 0
        }
        val a = units.remove(next)
        if (a == null) {
            if (units.isEmpty()) { buffering = true; stalls++; return false }
            // Hay siguientes pero este no llegó: se rellena y se sigue.
            next++; lost++
            val f = ShortArray(UNIT); hide(f, 0); push(f, false)
            return true
        }
        next++
        // ¿Se juntó de más? Se quita un período de la voz.
        excess = if (units.size > target + 1) excess + 1 else 0
        val b = if (excess > 12 || units.size > target + 8) units[next] else null
        if (b != null && hidden == 0) {
            units.remove(next); next++; excess = 6
            push(squeeze(a, b), true)
        } else push(a, true)
        return true
    }

    private fun push(s: ShortArray, real: Boolean) {
        if (real && hidden > 0) {
            // Unir lo inventado con lo real sin salto.
            val tail = ShortArray(FADE); hide(tail, 0)
            for (i in 0 until FADE) s[i] = (tail[i] + (s[i] - tail[i]) * (i + 1) / (FADE + 1)).toShort()
            hidden = 0
        }
        System.arraycopy(s, 0, fifo, fifoN, s.size); fifoN += s.size
    }

    /** Une a+b quitando el trozo cuyo principio y final más se parecen. */
    private fun squeeze(a: ShortArray, b: ShortArray): ShortArray {
        val x = a + b
        var best = 160; var bestC = -2.0
        var k = 60
        while (k <= x.size - FADE) {
            val c = likeness(x, 0, x, k, FADE)
            if (c > bestC) { bestC = c; best = k }
            k += 2
        }
        val out = ShortArray(x.size - best)
        for (i in out.indices) out[i] = if (i < FADE) (x[i] + (x[best + i] - x[i]) * (i + 1) / (FADE + 1)).toShort() else x[best + i]
        return out
    }

    private fun likeness(x: ShortArray, i0: Int, y: ShortArray, j0: Int, n: Int): Double {
        var xy = 0.0; var xx = 1.0; var yy = 1.0
        for (i in 0 until n) { val p = x[i0 + i].toDouble(); val q = y[j0 + i].toDouble(); xy += p * q; xx += p * p; yy += q * q }
        return xy / sqrt(xx * yy)
    }

    /** Continúa el último tono, bajando el volumen hasta el silencio en 60 ms. */
    private fun hide(out: ShortArray, from: Int) {
        if (from >= out.size) return
        // Lo que suena justo antes: lo ya entregado y lo que queda en la fila.
        val h = ShortArray(hist.size)
        val keep = hist.size - fifoN
        System.arraycopy(hist, fifoN, h, 0, keep)
        System.arraycopy(fifo, 0, h, keep, fifoN)
        if (hidden == 0) {
            var bestC = -2.0
            var p = 60
            while (p <= 480) {
                val c = likeness(h, h.size - 240, h, h.size - 240 - p, 240)
                if (c > bestC) { bestC = c; period = p }
                p++
            }
            phase = 0
            System.arraycopy(h, h.size - period, loop, 0, period)
        }
        for (i in from until out.size) {
            val g = max(0, FADE_OUT - hidden)
            out[i] = (loop[phase] * g / FADE_OUT).toShort()
            phase = (phase + 1) % period
            hidden++
        }
        if (hidden > 1_000_000) hidden = 1_000_000
    }

    private val loop = ShortArray(480)
    private val FADE_OUT = 1440
}
