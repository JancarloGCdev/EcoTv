package com.calco.pantalla

import net.i2p.crypto.eddsa.EdDSAEngine
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Curva X25519 (RFC 7748): solo se usa una vez al conectar cada celular. */
object X25519 {
    private val P = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    private val A24 = BigInteger.valueOf(121665)
    private val BASE = ByteArray(32).also { it[0] = 9 }

    fun publica(privada: ByteArray) = multiplicar(privada, BASE)

    fun multiplicar(privada: ByteArray, punto: ByteArray): ByteArray {
        require(privada.size == 32 && punto.size == 32)
        val k = privada.copyOf()
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = ((k[31].toInt() and 127) or 64).toByte()
        val u = punto.copyOf()
        u[31] = (u[31].toInt() and 127).toByte()
        val e = BigInteger(1, k.reversedArray())
        val x1 = BigInteger(1, u.reversedArray()).mod(P)
        var x2 = BigInteger.ONE; var z2 = BigInteger.ZERO
        var x3 = x1; var z3 = BigInteger.ONE
        var antes = false
        for (t in 254 downTo 0) {
            val bit = e.testBit(t)
            if (bit != antes) { val x = x2; x2 = x3; x3 = x; val z = z2; z2 = z3; z3 = z }
            antes = bit
            val a = (x2 + z2).mod(P); val aa = (a * a).mod(P)
            val b = (x2 - z2).mod(P); val bb = (b * b).mod(P)
            val dif = (aa - bb).mod(P)
            val da = ((x3 - z3) * a).mod(P)
            val cb = ((x3 + z3) * b).mod(P)
            x3 = (da + cb).pow(2).mod(P)
            z3 = (x1 * (da - cb).pow(2)).mod(P)
            x2 = (aa * bb).mod(P)
            z2 = (dif * (aa + A24 * dif)).mod(P)
        }
        if (antes) { x2 = x3; z2 = z3 }
        val r = (x2 * z2.modPow(P - BigInteger.valueOf(2), P)).mod(P).toByteArray()
        val salida = ByteArray(32)
        for (i in r.indices) { val j = r.size - 1 - i; if (j < 32) salida[j] = r[i] }
        return salida
    }
}

fun sha512(vararg partes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-512").run { partes.forEach { update(it) }; digest() }

fun aesCtr(clave: ByteArray, iv: ByteArray): Cipher =
    Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(clave, "AES"), IvParameterSpec(iv))
    }

/** Clave propia y fija de esta TV: es la que se anuncia en la red. */
class Identidad(val semilla: ByteArray) {
    private val curva = EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519)
    private val privada = EdDSAPrivateKey(EdDSAPrivateKeySpec(semilla, curva))
    val publica: ByteArray = privada.abyte

    fun firmar(datos: ByteArray): ByteArray = EdDSAEngine().run { initSign(privada); signOneShot(datos) }

    companion object {
        fun nueva() = Identidad(ByteArray(32).also { SecureRandom().nextBytes(it) })
        fun valida(publica: ByteArray, datos: ByteArray, firma: ByteArray): Boolean = try {
            val curva = EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519)
            EdDSAEngine().run { initVerify(EdDSAPublicKey(EdDSAPublicKeySpec(publica, curva))); verifyOneShot(datos, firma) }
        } catch (e: Exception) { false }
    }
}

/** Saludo entre el celular y la TV: acuerdan un secreto y cada uno firma. */
class Emparejamiento(private val yo: Identidad) {
    var secreto: ByteArray? = null; private set
    var verificado = false; private set
    private var suya = ByteArray(0)
    private var nuestra = ByteArray(0)
    private var firmaSuya = ByteArray(0)

    /** Devuelve la respuesta, o null si el celular mandó algo inválido. */
    fun verificar(datos: ByteArray): ByteArray? {
        if (datos.size < 68) return null
        if (datos[0].toInt() != 0) {
            suya = datos.copyOfRange(4, 36)
            firmaSuya = datos.copyOfRange(36, 68)
            val privada = ByteArray(32).also { SecureRandom().nextBytes(it) }
            nuestra = X25519.publica(privada)
            val s = X25519.multiplicar(privada, suya)
            if (s.all { it.toInt() == 0 }) return null
            secreto = s
            verificado = false
            return nuestra + cifra(s).doFinal(yo.firmar(nuestra + suya))
        }
        val s = secreto ?: return null
        val c = cifra(s)
        c.update(ByteArray(64))
        verificado = Identidad.valida(firmaSuya, suya + nuestra, c.doFinal(datos.copyOfRange(4, 68)))
        return if (verificado) ByteArray(0) else null
    }

    companion object {
        fun cifra(secreto: ByteArray) = aesCtr(
            sha512("Pair-Verify-AES-Key".toByteArray(), secreto).copyOf(16),
            sha512("Pair-Verify-AES-IV".toByteArray(), secreto).copyOf(16))
    }
}

/** Con pareja verificada, la clave del iPhone se mezcla con el secreto común. */
fun claveSesion(aes: ByteArray, secreto: ByteArray?): ByteArray =
    if (secreto == null) aes.copyOf(16) else sha512(aes, secreto).copyOf(16)

fun cifraVideo(clave: ByteArray, conexion: Long): Cipher {
    val id = java.lang.Long.toUnsignedString(conexion)
    return aesCtr(sha512("AirPlayStreamKey$id".toByteArray(), clave).copyOf(16),
        sha512("AirPlayStreamIV$id".toByteArray(), clave).copyOf(16))
}
