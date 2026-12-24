package com.calco.pantalla

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Pone en orden los paquetes de sonido y dice cuáles faltan. */
class Ordenador(private val espera: Int = 14, private val entregar: (ByteArray) -> Unit,
                private val pedir: (desde: Int, cuantos: Int) -> Unit) {
    private val guardados = HashMap<Int, ByteArray>()
    private var sigue = -1
    private var pedidoHasta = -1

    @Synchronized fun llega(numero: Int, datos: ByteArray) {
        if (sigue < 0) sigue = numero
        val d = distancia(numero, sigue)
        if (d > 1000 || d < -1000) { guardados.clear(); sigue = numero; pedidoHasta = -1 }
        else if (d < 0) return
        else if (d > 0 && !guardados.containsKey(numero)) {
            val desde = if (pedidoHasta >= 0 && distancia(pedidoHasta, sigue) > 0) pedidoHasta else sigue
            val falta = distancia(numero, desde)
            if (falta > 0 && !guardados.containsKey(desde)) pedir(desde, falta)
            pedidoHasta = (numero + 1) and 0xffff
        }
        guardados[numero] = datos
        soltar()
        if (guardados.size > espera) {
            sigue = guardados.keys.minByOrNull { distancia(it, sigue) }!!
            soltar()
        }
    }

    private fun soltar() {
        while (true) { entregar(guardados.remove(sigue) ?: return); sigue = (sigue + 1) and 0xffff }
    }

    @Synchronized fun vaciar() { guardados.clear(); sigue = -1; pedidoHasta = -1 }

    companion object { fun distancia(a: Int, b: Int) = ((a - b) and 0xffff).let { if (it >= 0x8000) it - 0x10000 else it } }
}

/** Recibe el sonido del celular por UDP. */
class Sonido(private val celular: InetAddress, private val controlSuyo: Int, private val clave: ByteArray,
             private val iv: ByteArray, private val salida: Salida) {
    private val datos = DatagramSocket().apply { receiveBufferSize = 512 * 1024 }
    private val control = DatagramSocket()
    val puertoDatos: Int get() = datos.localPort
    val puertoControl: Int get() = control.localPort
    @Volatile private var activo = true
    private var pedidos = 0
    private val orden = Ordenador(entregar = { salida.sonido(it) }, pedir = ::pedir)

    fun iniciar() {
        thread(name = "sonido", isDaemon = true) { escuchar(datos, 0) }
        thread(name = "sonido-control", isDaemon = true) { escuchar(control, 4) }
    }

    private fun escuchar(s: DatagramSocket, salto: Int) {
        val cifra = Cipher.getInstance("AES/CBC/NoPadding")
        val p = DatagramPacket(ByteArray(4096), 4096)
        while (activo) {
            try {
                p.length = 4096
                s.receive(p)
                if (p.address != celular) continue
                // En el canal de control solo interesan los paquetes repetidos (tipo 0x56).
                if (salto > 0 && (p.length < 4 || (p.data[1].toInt() and 0x7f) != 0x56)) continue
                val n = p.length - salto - 12
                if (n <= 4) continue
                val numero = ByteBuffer.wrap(p.data).getShort(salto + 2).toInt() and 0xffff
                val cuadro = p.data.copyOfRange(salto + 12, salto + 12 + n)
                cifra.init(Cipher.DECRYPT_MODE, SecretKeySpec(clave, "AES"), IvParameterSpec(iv))
                if (n >= 16) cifra.doFinal(cuadro, 0, n / 16 * 16).copyInto(cuadro)
                orden.llega(numero, cuadro)
            } catch (e: Exception) { if (activo) salida.aviso("sonido: $e") else return }
        }
    }

    private fun pedir(desde: Int, cuantos: Int) {
        if (controlSuyo !in 1..65535) return
        val b = ByteBuffer.allocate(8).put(0x80.toByte()).put(0xd5.toByte())
            .putShort((pedidos++).toShort()).putShort(desde.toShort()).putShort(cuantos.toShort())
        try { control.send(DatagramPacket(b.array(), 8, celular, controlSuyo)) } catch (_: Exception) {}
    }

    fun vaciar() = orden.vaciar()
    fun cerrar() { activo = false; datos.close(); control.close() }
}
