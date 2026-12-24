package com.calco.pantalla

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import kotlin.concurrent.thread

const val DE_1900_A_1970 = 2208988800L

fun nanosANtp(ns: Long): Long {
    val s = ns / 1_000_000_000L
    val resto = ns % 1_000_000_000L
    return (s shl 32) or ((resto shl 32) / 1_000_000_000L)
}

fun ntpANanos(v: Long): Long {
    var s = v ushr 32
    if (s >= DE_1900_A_1970) s -= DE_1900_A_1970
    return s * 1_000_000_000L + (((v and 0xffffffffL) * 1_000_000_000L) ushr 32)
}

/** Pregunta la hora al celular cada pocos segundos: sirve para medir el retraso real. */
class Reloj(private val celular: InetAddress, private val puertoSuyo: Int) {
    private val socket = DatagramSocket().apply { soTimeout = 300 }
    val puerto: Int get() = socket.localPort
    @Volatile private var desfase: Long? = null
    @Volatile private var activo = true

    fun iniciar() { if (puertoSuyo in 1..65535) thread(name = "reloj", isDaemon = true) { ciclo() } }

    private fun ciclo() {
        val pide = ByteArray(32).also { it[0] = 0x80.toByte(); it[1] = 0xd2.toByte(); it[3] = 7 }
        val muestras = ArrayDeque<LongArray>()
        var vueltas = 0
        while (activo) {
            try {
                val t1 = System.nanoTime()
                ByteBuffer.wrap(pide).putLong(24, nanosANtp(t1))
                socket.send(DatagramPacket(pide, 32, celular, puertoSuyo))
                val r = DatagramPacket(ByteArray(128), 128)
                socket.receive(r)
                val t4 = System.nanoTime()
                if (r.length >= 32) {
                    val b = ByteBuffer.wrap(r.data)
                    val t2 = ntpANanos(b.getLong(16)); val t3 = ntpANanos(b.getLong(24))
                    ByteBuffer.wrap(pide).putLong(8, b.getLong(24)).putLong(16, nanosANtp(t4))
                    muestras.addLast(longArrayOf((t4 - t1) - (t3 - t2), ((t2 - t1) + (t3 - t4)) / 2))
                    while (muestras.size > 8) muestras.removeFirst()
                    desfase = muestras.minByOrNull { it[0] }!![1]
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) { if (!activo) return }
            try { Thread.sleep(if (++vueltas < 5) 300 else 3000) } catch (_: InterruptedException) { return }
        }
    }

    /** Milisegundos entre que el celular capturó la imagen y ahora. */
    fun retrasoMs(marca: Long): Long? {
        val d = desfase ?: return null
        return (System.nanoTime() + d - ntpANanos(marca)) / 1_000_000
    }

    fun cerrar() { activo = false; socket.close() }
}
