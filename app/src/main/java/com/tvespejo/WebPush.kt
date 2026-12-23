package com.tvespejo

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Notificaciones Web Push enviadas directo desde la TV, sin servidor propio:
 * la TV cifra el aviso para el celular (RFC 8291, "aes128gcm") y se firma con
 * su propia clave VAPID (RFC 8292). El servicio de avisos del celular (Apple,
 * Google...) solo ve datos cifrados.
 *
 * Aquí solo hay criptografía pura (sin Android), para poder probarla en la PC.
 */
object WebPush {
    private val rnd = SecureRandom()

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun encodePrivate(kp: KeyPair): String = B64u.enc(kp.private.encoded)
    fun encodePublic(kp: KeyPair): String = B64u.enc(kp.public.encoded)
    fun decodeKeyPair(priv: String, pub: String): KeyPair {
        val kf = KeyFactory.getInstance("EC")
        return KeyPair(
            kf.generatePublic(X509EncodedKeySpec(B64u.dec(pub))),
            kf.generatePrivate(PKCS8EncodedKeySpec(B64u.dec(priv))),
        )
    }

    /** Clave pública "cruda" (65 bytes, 0x04|X|Y), como la pide el navegador. */
    fun rawPublic(pub: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        fixed32(pub.w.affineX).copyInto(out, 1)
        fixed32(pub.w.affineY).copyInto(out, 33)
        return out
    }

    private fun fixed32(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    private fun publicFromRaw(raw: ByteArray, like: ECPublicKey): ECPublicKey {
        require(raw.size == 65 && raw[0].toInt() == 4) { "clave del celular no válida" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), like.params)) as ECPublicKey
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** Cuerpo cifrado para un celular (p256dh y auth vienen de su suscripción). */
    fun encrypt(payload: ByteArray, p256dh: ByteArray, auth: ByteArray, salt: ByteArray = ByteArray(16).also { rnd.nextBytes(it) }): ByteArray {
        val eph = newKeyPair()
        val ephPub = eph.public as ECPublicKey
        val ua = publicFromRaw(p256dh, ephPub)
        val shared = KeyAgreement.getInstance("ECDH").run { init(eph.private); doPhase(ua, true); generateSecret() }
        val asRaw = rawPublic(ephPub)
        val prkKey = hmac(auth, shared)
        val keyInfo = "WebPush: info".toByteArray() + byteArrayOf(0) + p256dh + asRaw + byteArrayOf(1)
        val ikm = hmac(prkKey, keyInfo)
        val prk = hmac(salt, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm".toByteArray() + byteArrayOf(0, 1)).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce".toByteArray() + byteArrayOf(0, 1)).copyOf(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(payload + byteArrayOf(2)) // 2 = último (y único) registro
        val out = ByteArrayOutputStream()
        out.write(salt)
        out.write(byteArrayOf(0, 0, 0x10, 0)) // tamaño de registro: 4096
        out.write(65)
        out.write(asRaw)
        out.write(ct)
        return out.toByteArray()
    }

    /** Encabezado "Authorization: vapid t=…, k=…" para el servicio de avisos de ese endpoint. */
    fun vapidHeader(endpoint: String, vapid: KeyPair, subject: String, nowSec: Long = System.currentTimeMillis() / 1000): String {
        val u = URI(endpoint)
        val aud = u.scheme + "://" + u.host + (if (u.port > 0) ":" + u.port else "")
        val header = B64u.enc("""{"typ":"JWT","alg":"ES256"}""".toByteArray())
        val claims = B64u.enc("""{"aud":"$aud","exp":${nowSec + 12 * 3600},"sub":"$subject"}""".toByteArray())
        val signing = "$header.$claims"
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(vapid.private as ECPrivateKey); update(signing.toByteArray()); sign()
        }
        val jwt = signing + "." + B64u.enc(derToRaw(der))
        return "vapid t=$jwt, k=${B64u.enc(rawPublic(vapid.public as ECPublicKey))}"
    }

    /** Firma ECDSA de Java (DER) a la forma r|s de 64 bytes que pide JWT. */
    private fun derToRaw(der: ByteArray): ByteArray {
        var i = 2
        if (der[1].toInt() and 0x80 != 0) i += der[1].toInt() and 0x7f
        fun int(): BigInteger {
            require(der[i].toInt() == 2)
            val len = der[i + 1].toInt()
            val v = BigInteger(1, der.copyOfRange(i + 2, i + 2 + len))
            i += 2 + len
            return v
        }
        val r = int(); val s = int()
        return fixed32(r) + fixed32(s)
    }
}

/** Base64 "url" sin relleno, sin depender de Android (para las pruebas en la PC). */
object B64u {
    private const val A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun enc(b: ByteArray): String {
        val sb = StringBuilder((b.size * 4 + 2) / 3)
        var i = 0
        while (i < b.size) {
            val n = (b[i].toInt() and 255 shl 16) or
                ((if (i + 1 < b.size) b[i + 1].toInt() and 255 else 0) shl 8) or
                (if (i + 2 < b.size) b[i + 2].toInt() and 255 else 0)
            sb.append(A[n shr 18 and 63]).append(A[n shr 12 and 63])
            if (i + 1 < b.size) sb.append(A[n shr 6 and 63])
            if (i + 2 < b.size) sb.append(A[n and 63])
            i += 3
        }
        return sb.toString()
    }

    fun dec(s: String): ByteArray {
        val clean = s.trim().trimEnd('=').replace('+', '-').replace('/', '_')
        val out = ByteArrayOutputStream()
        var acc = 0
        var bits = 0
        for (c in clean) {
            val v = A.indexOf(c)
            require(v >= 0) { "base64 no válido" }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write(acc shr bits and 255)
            }
        }
        return out.toByteArray()
    }
}
