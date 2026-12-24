package com.tvespejo

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

class FuenteTest {
    private val video = ByteArray(5 * 1024 * 1024 + 123) { (it * 31 + (it shr 9)).toByte() }

    /** Un celular de mentira: responde los bloques en orden y en trozos, y obedece «olvida». */
    private class Celular(val d: ByteArray, val id: Int) {
        val cola = LinkedBlockingQueue<Int>()
        val pedidos = ArrayList<Int>()
        lateinit var f: Fuente
        fun pedir(b: Int) { synchronized(pedidos) { pedidos.add(b) }; cola.add(b) }
        fun arrancar() = thread(isDaemon = true) {
            while (true) {
                val b = cola.take()
                val desde = b * Fuente.BLOQUE
                val n = minOf(Fuente.BLOQUE, d.size - desde)
                var i = 0
                while (i < n) {
                    val k = minOf(15000, n - i)
                    f.llego(ByteBuffer.allocate(12 + k).putInt(id).putInt(b).putInt(i).put(d, desde + i, k).array())
                    i += k
                }
            }
        }
    }

    private fun nueva(espera: Long = 3000): Pair<Fuente, Celular> {
        val c = Celular(video, 7)
        c.f = Fuente(7, video.size.toLong(), c::pedir, { c.cola.clear() }, espera)
        return c.f to c
    }

    @Test fun leeTodoIgual() {
        val (f, c) = nueva(); c.arrancar()
        assertArrayEquals(video, f.todo())
        assertEquals(-1, f.readAt(video.size.toLong(), ByteArray(10), 0, 10))
    }

    @Test fun saltaAlFinalYVuelve() {
        val (f, c) = nueva(); c.arrancar()
        val b = ByteArray(1000)
        for (pos in listOf(0, video.size - 1000, 300_000, video.size - 5000, 10, Fuente.BLOQUE - 500)) {
            var n = 0
            while (n < b.size) n += f.readAt((pos + n).toLong(), b, n, b.size - n)
            assertArrayEquals("en $pos", video.copyOfRange(pos, pos + 1000), b)
        }
        assertTrue("pide solo lo necesario: ${c.pedidos.size}", c.pedidos.size <= 45)
    }

    @Test fun ignoraLoRepetidoYLoDeOtroVideo() {
        val (f, _) = nueva(400)
        val t = thread { Thread.sleep(80)
            fun m(id: Int, de: Int, n: Int, x: Byte) = f.llego(ByteBuffer.allocate(12 + n).putInt(id).putInt(0).putInt(de).put(ByteArray(n) { x }).array())
            m(8, 0, 1000, 9)          // de otro video
            m(7, 0, 100_000, 1); m(7, 0, 100_000, 5) // repetido
            m(7, 200_000, 10, 5)      // fuera de lugar
            m(7, 100_000, Fuente.BLOQUE, 5) // se pasa del bloque
            m(7, 100_000, Fuente.BLOQUE - 100_000, 1)
        }
        val b = ByteArray(Fuente.BLOQUE)
        assertEquals(b.size, f.readAt(0, b, 0, b.size)); t.join()
        assertTrue(b.all { it == 1.toByte() })
    }

    @Test fun alCerrarNoSeQuedaEsperando() {
        val (f, _) = nueva(20_000)
        thread { Thread.sleep(100); f.close() }
        val t = System.nanoTime()
        assertNull(f.todo())
        assertTrue((System.nanoTime() - t) / 1_000_000 < 2000)
    }

    @Test fun encuentraLaCabezaDelVideo() {
        val d = ByteArray(6) + byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4, 5, 0, 0, 1, 0x65, 9, 9)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 3), EmisionVideo.nal(d, 6, 7))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x68, 4, 5), EmisionVideo.nal(d, 6, 8))
        assertNull(EmisionVideo.nal(d, 6, 9))
    }
}
