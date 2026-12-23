package com.tvespejo

import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Genera un aviso cifrado como lo haría la TV y lo deja en un archivo para
 * comprobarlo con otra implementación (la librería "http_ece" de Node).
 */
class WebPushTest {
    @Test
    fun cifraYFirma() {
        val ua = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val uaRaw = WebPush.rawPublic(ua.public as ECPublicKey)
        val auth = ByteArray(16) { (it * 7 + 3).toByte() }
        val payload = """{"title":"Respondieron en la TV","body":"«Ya voy» ñandú ✓"}""".toByteArray()
        val body = WebPush.encrypt(payload, uaRaw, auth)
        val vapid = WebPush.newKeyPair()
        val header = WebPush.vapidHeader("https://web.push.apple.com/abc123", vapid, Messages.PUSH_SUBJECT)
        // También el base64 propio contra el de Java.
        for (n in 0..40) {
            val b = ByteArray(n) { (it * 31 + n).toByte() }
            val j = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
            check(B64u.enc(b) == j) { "base64 $n" }
            check(B64u.dec(j).contentEquals(b)) { "base64 dec $n" }
        }
        val out = File(System.getProperty("java.io.tmpdir"), "webpush-prueba.json")
        out.writeText("""{"priv":"${B64u.enc(ua.private.encoded)}","pub":"${B64u.enc(uaRaw)}","auth":"${B64u.enc(auth)}","body":"${B64u.enc(body)}","header":"$header"}""")
        println("ESCRITO: " + out.absolutePath)
    }
}
