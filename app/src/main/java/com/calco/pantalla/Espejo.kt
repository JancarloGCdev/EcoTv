package com.calco.pantalla

import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import kotlin.concurrent.thread

class Formato(val sps: ByteArray, val pps: ByteArray, val ancho: Int, val alto: Int) {
    fun igual(o: Formato?) = o != null && sps.contentEquals(o.sps) && pps.contentEquals(o.pps)
}

/** Recibe por TCP el video H.264 del celular, lo descifra y lo entrega cuadro a cuadro. */
class Espejo(private val celular: InetAddress, clave: ByteArray, conexion: Long, private val salida: Salida) {
    private val servidor = ServerSocket(0)
    val puerto: Int get() = servidor.localPort
    private val cifra: Cipher = cifraVideo(clave, conexion)
    @Volatile private var activo = true
    @Volatile private var enlace: Socket? = null

    fun iniciar() = thread(name = "espejo", isDaemon = true) {
        try {
            while (activo) {
                val s = servidor.accept()
                if (s.inetAddress != celular) { s.close(); continue }
                enlace = s
                s.use { it.tcpNoDelay = true; leer(DataInputStream(it.getInputStream().buffered(256 * 1024))) }
            }
        } catch (_: EOFException) {
        } catch (e: Exception) { if (activo) salida.aviso("espejo: $e") }
    }

    private fun leer(entra: DataInputStream) {
        val cabeza = ByteArray(128)
        while (activo) {
            entra.readFully(cabeza)
            val b = ByteBuffer.wrap(cabeza).order(ByteOrder.LITTLE_ENDIAN)
            val largo = b.getInt(0)
            if (largo < 0 || largo > MAXIMO) throw IllegalStateException("tamaño raro: $largo")
            val datos = ByteArray(largo)
            entra.readFully(datos)
            when (cabeza[4].toInt()) {
                0 -> if (largo > 0) {
                    cifra.update(datos, 0, largo, datos, 0)
                    if (aAnexoB(datos)) salida.video(datos, b.getLong(8)) else salida.aviso("cuadro dañado")
                }
                1 -> {
                    if (cabeza[6].toInt() == 0x56) salida.pausa(true) else salida.pausa(false)
                    if (largo > 0) {
                        val an = b.getFloat(56).toInt().takeIf { it in 1..8192 } ?: b.getFloat(16).toInt()
                        val al = b.getFloat(60).toInt().takeIf { it in 1..8192 } ?: b.getFloat(20).toInt()
                        val f = formato(datos, an, al)
                        if (f != null) salida.formato(f) else salida.aviso("formato de video desconocido")
                    }
                }
            }
        }
    }

    fun cerrar() {
        activo = false
        try { servidor.close() } catch (_: Exception) {}
        try { enlace?.close() } catch (_: Exception) {}
    }

    companion object {
        const val MAXIMO = 8 * 1024 * 1024

        /** Cambia el tamaño que va delante de cada trozo por la marca 00 00 00 01. */
        fun aAnexoB(d: ByteArray): Boolean {
            var i = 0
            while (i < d.size) {
                if (i + 4 > d.size) return false
                val n = ByteBuffer.wrap(d, i, 4).int
                if (n <= 0 || n > d.size - i - 4 || d[i + 4] < 0) return false
                d[i] = 0; d[i + 1] = 0; d[i + 2] = 0; d[i + 3] = 1
                i += 4 + n
            }
            return true
        }

        fun formato(d: ByteArray, ancho: Int, alto: Int): Formato? {
            if (d.size < 11) return null
            val b = ByteBuffer.wrap(d)
            b.position(6)
            val n = b.short.toInt() and 0xffff
            if (n == 0 || b.remaining() < n + 3) return null
            val sps = ByteArray(n).also { b.get(it) }
            if ((sps[0].toInt() and 31) != 7) return null
            b.get()
            val m = b.short.toInt() and 0xffff
            if (m == 0 || b.remaining() < m) return null
            val pps = ByteArray(m).also { b.get(it) }
            val marca = byteArrayOf(0, 0, 0, 1)
            return Formato(marca + sps, marca + pps, ancho, alto)
        }
    }
}
