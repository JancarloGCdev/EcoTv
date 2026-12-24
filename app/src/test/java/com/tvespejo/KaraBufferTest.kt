package com.tvespejo

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/** Simula una red y compara cómo suena la voz con el colchón anterior y con el nuevo. */
class KaraBufferTest {
    private val secs = 30
    private val voice = ShortArray(24_000 * secs).also {
        var ph = 0.0
        for (i in it.indices) {
            val t = i / 24_000.0
            ph += 2 * PI * (220 + 6 * sin(2 * PI * 5.5 * t)) / 24_000
            it[i] = (9000 * (sin(ph) + .5 * sin(2 * ph) + .25 * sin(3 * ph)) / 1.4).toInt().toShort()
        }
    }

    /** Hora de llegada (ms) de cada paquete de [ms] milisegundos; -1 si se perdió. */
    private fun net(ms: Int, mean: Double, stallEvery: Int, stallMs: Int, loss: Double, seed: Long): LongArray {
        val r = Random(seed); val n = secs * 1000 / ms
        var free = 0L
        return LongArray(n) {
            val sent = (it + 1L) * ms
            val inStall = stallEvery > 0 && sent % stallEvery < stallMs
            val stall = if (inStall) stallMs - sent % stallEvery else 0
            val a = sent + 40 + (-mean * ln(1 - r.nextDouble() * .999)).toLong() + stall
            free = maxOf(free, a - 25); if (r.nextDouble() < loss) -1 else maxOf(a, free - 40)
        }
    }

    private class Score(val silent: Double, val clicks: Int) { override fun toString() = "%.1f%% mudo, %d saltos".format(silent, clicks) }

    private fun score(o: ShortArray): Score {
        val from = 24_000 * 3 // los primeros segundos aprende la red
        var mute = 0; var units = 0; var clicks = 0
        var i = from
        while (i + 240 <= o.size) {
            var e = 0.0; for (k in 0 until 240) e += o[i + k].toDouble() * o[i + k]
            if (sqrt(e / 240) < 2000) mute++
            units++; i += 240
        }
        // La voz de prueba nunca cambia más de ~1700 entre dos muestras.
        var last = -999
        for (k in from + 1 until o.size) if (abs(o[k] - o[k - 1]) > 2600 && k - last > 48) { clicks++; last = k }
        return Score(100.0 * mute / units, clicks)
    }

    private fun old(net: LongArray): ShortArray {
        val out = ShortArray(voice.size + 24_000); val q = ArrayDeque<ShortArray>(); var lastSeq = -1
        val ev = net.withIndex().filter { it.value >= 0 }.sortedBy { it.value }; var e = 0; var on = false
        for (u in 0 until out.size / 240) {
            while (e < ev.size && ev[e].value <= u * 10L) { val s = ev[e++].index; if (s > lastSeq) { lastSeq = s; q.add(voice.copyOfRange(s * 240, s * 240 + 240)) }; while (q.size > 6) q.removeFirst() }
            if (!on && q.size >= 2) on = true
            if (on) q.removeFirstOrNull()?.copyInto(out, u * 240)
        }
        return out.copyOf(voice.size)
    }

    private fun new(net: LongArray): Triple<ShortArray, KaraBuffer, Int> {
        val b = KaraBuffer(); val out = ShortArray(voice.size + 24_000); val o = ShortArray(240)
        val ev = net.withIndex().filter { it.value >= 0 }.sortedBy { it.value }; var e = 0
        for (u in 0 until out.size / 240) {
            while (e < ev.size && ev[e].value <= u * 10L) { assertTrue(b.putV2(packet(ev[e].index), ev[e].value)); e++ }
            b.pull(o); o.copyInto(out, u * 240)
        }
        return Triple(out.copyOf(voice.size), b, b.delayMs)
    }

    // Mismo formato que arma la página.
    private fun packet(seq: Int): ByteArray {
        val c = minOf(2, seq); val b = ByteArray(6 + 480 + c * 244)
        b[0] = 0x4B; b[1] = c.toByte(); for (i in 0..3) b[2 + i] = (seq shr (8 * i)).toByte()
        for (i in 0 until 480) b[6 + i] = enc(voice[seq * 480 + i].toInt())
        for (k in 1..c) backup(voice.copyOfRange((seq - k) * 480, (seq - k + 1) * 480)).copyInto(b, 6 + 480 + (k - 1) * 244)
        return b
    }
    private fun enc(v: Int): Byte { val s = if (v < 0) 0x80 else 0; val m = minOf(abs(v), 32635) + 0x84; var e = 7; var k = 0x4000; while (e > 0 && m and k == 0) { e--; k = k shr 1 }; return (s or (e shl 4) or ((m shr (e + 3)) and 15)).inv().toByte() }
    private val step = KaraBuffer::class.java.getDeclaredField("STEP").let { it.isAccessible = true; it.get(null) as IntArray }
    private fun backup(x: ShortArray): ByteArray {
        val b = ByteArray(244); var p = x[0].toInt(); var i = 40; b[0] = p.toByte(); b[1] = (p shr 8).toByte(); b[2] = i.toByte()
        for (n in x.indices) { val s = step[i]; var d = x[n] - p; var c = 0; if (d < 0) { c = 8; d = -d }; var q = s shr 3; if (d >= s) { c = c or 4; d -= s; q += s }; if (d >= s shr 1) { c = c or 2; d -= s shr 1; q += s shr 1 }; if (d >= s shr 2) { c = c or 1; q += s shr 2 }
            p = (if (c and 8 != 0) p - q else p + q).coerceIn(-32768, 32767); i = (i + intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)[c and 7]).coerceIn(0, 88); b[4 + n / 2] = (b[4 + n / 2].toInt() or (c shl (4 * (n and 1)))).toByte() }
        return b
    }

    private fun compare(name: String, mean: Double, every: Int, stall: Int, loss: Double, seed: Long): Score {
        val a = score(old(net(10, mean, every, stall, loss, seed)))
        val (o, b, d) = new(net(20, mean, every, stall, loss, seed)); val s = score(o)
        println("KARA $name: antes $a | ahora $s | colchón $d ms, perdidos ${b.lost}, pausas ${b.stalls}")
        return s
    }

    @Test fun wifi() { for (s in 1L..3) { val r = compare("wifi", 2.0, 0, 0, .001, s); assertTrue(r.silent < .5 && r.clicks == 0) } }
    @Test fun datos() { for (s in 1L..3) { val r = compare("datos", 14.0, 0, 0, .02, s); assertTrue(r.silent < 1.0 && r.clicks <= 2) } }
    @Test fun datosMalos() { for (s in 1L..3) { val r = compare("datos malos", 22.0, 1700, 120, .05, s); assertTrue(r.silent < 2.0 && r.clicks <= 4) } }
    @Test fun basura() { val b = KaraBuffer(); assertTrue(!b.putV2(ByteArray(3), 0)); assertTrue(!b.putV2(ByteArray(2000) { 0x4B }, 0)); val o = ShortArray(240); repeat(50) { b.pull(o) }; assertTrue(o.all { it.toInt() == 0 }) }
}
