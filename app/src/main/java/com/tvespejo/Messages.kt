package com.tvespejo

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyPair
import java.util.concurrent.Executors

/**
 * Mensajes en la TV y sus respuestas.
 *
 * - Un mensaje puede pedir respuesta: entonces la TV abre una ventana con
 *   respuestas rápidas (o para escribir) que se maneja con el control.
 * - Las respuestas llegan a los celulares conectados y, aunque la página esté
 *   cerrada, como notificación (Web Push) a los que activaron los avisos.
 * - Se guardan las últimas respuestas para verlas al volver a conectarse.
 */
object Messages {
    private const val TAG = "TVEspejo"
    private const val MAX_REPLIES = 40
    private const val MAX_SUBS = 20
    const val PUSH_SUBJECT = "https://calcotv.netlify.app/"

    /** Solo se mandan avisos a servicios de notificaciones conocidos (no a cualquier dirección). */
    private val PUSH_HOSTS = listOf(".push.apple.com", "fcm.googleapis.com", ".push.services.mozilla.com", ".notify.windows.com")

    private val io = Executors.newSingleThreadExecutor()
    private val lock = Any()

    /** Avisa a los celulares conectados (lo pone StreamServer). */
    @Volatile var broadcast: ((String) -> Unit)? = null

    private fun file(ctx: Context, name: String) = File(ctx.applicationContext.filesDir, name)

    private fun readArray(f: File): JSONArray = try {
        if (f.exists()) JSONArray(f.readText()) else JSONArray()
    } catch (_: Exception) { JSONArray() }

    private fun write(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(f)
    }

    // ---------------- Mostrar ----------------

    /**
     * Muestra un mensaje en la TV. Devuelve null si salió bien o el texto del error.
     * [ask]: abre la ventana para responder con el control.
     */
    fun deliver(ctx: Context, rawText: String, rawFrom: String, speak: Boolean, ask: Boolean, title: String? = null): String? {
        val app = ctx.applicationContext
        val text = Safe.text(rawText, 300)
        val from = Safe.line(rawFrom, 40).ifEmpty { "Equipo sin nombre" }
        if (text.isEmpty()) return "Escribe un mensaje primero."
        val inboxId = Inbox.add(app, if (title != null) "sched" else "text", text, from, ask)
        if (speak) Speaker.say(app, text)
        val head = title ?: "Mensaje de $from"
        if (ask) {
            val i = Intent(app, ReplyActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("text", text).putExtra("from", from).putExtra("title", head)
                .putExtra("id", inboxId)
            try {
                app.startActivity(i)
                return null
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo abrir la ventana para responder", e)
                // Al menos se muestra el aviso normal.
            }
        }
        return when {
            MessageOverlay.show(app, text, title = head) -> null
            speak -> null
            else -> "La TV no permite mostrar mensajes: activa el control (paso 1)."
        }
    }

    // ---------------- Respuestas ----------------

    /** Nombre de la TV (el que tiene en Ajustes): es el remitente de las respuestas. */
    fun tvName(ctx: Context): String = Safe.line(
        android.provider.Settings.Global.getString(ctx.contentResolver, "device_name")
            ?: android.os.Build.MODEL ?: "", 40).ifEmpty { "TV" }

    fun reply(ctx: Context, msgText: String, from: String, rawAnswer: String, inboxId: String = "") {
        val app = ctx.applicationContext
        val answer = Safe.text(rawAnswer, 200)
        if (answer.isEmpty()) return
        Inbox.setReply(app, inboxId, answer)
        val item = JSONObject()
            .put("id", java.util.UUID.randomUUID().toString().take(8))
            .put("at", System.currentTimeMillis())
            .put("tv", tvName(app)).put("to", from).put("msg", msgText.take(300)).put("text", answer.take(300))
        synchronized(lock) {
            val f = file(app, "respuestas.json")
            val arr = readArray(f)
            arr.put(item)
            val keep = JSONArray()
            for (i in maxOf(0, arr.length() - MAX_REPLIES) until arr.length()) keep.put(arr.get(i))
            write(f, keep.toString())
        }
        broadcast?.invoke(JSONObject().put("t", "reply").put("item", item).toString())
        val body = answer.take(120) + if (msgText.isNotBlank()) "\nEn respuesta a «${msgText.take(60)}»" else ""
        pushAll(app, JSONObject().put("title", tvName(app)).put("body", body).put("tag", "reply-" + item.optString("id")))
        Log.i(TAG, "Respuesta desde la TV para $from")
    }

    fun replies(ctx: Context): JSONArray = synchronized(lock) { readArray(file(ctx, "respuestas.json")) }

    fun clearReplies(ctx: Context) = synchronized(lock) { file(ctx, "respuestas.json").delete() }

    // ---------------- Avisos (Web Push) ----------------

    private fun vapid(ctx: Context): KeyPair = synchronized(lock) {
        val f = file(ctx, "push-clave.json")
        try {
            if (f.exists()) {
                val j = JSONObject(f.readText())
                return WebPush.decodeKeyPair(j.getString("priv"), j.getString("pub"))
            }
        } catch (_: Exception) {}
        val kp = WebPush.newKeyPair()
        write(f, JSONObject().put("priv", WebPush.encodePrivate(kp)).put("pub", WebPush.encodePublic(kp)).toString())
        kp
    }

    fun vapidPublic(ctx: Context): String =
        B64u.enc(WebPush.rawPublic(vapid(ctx).public as java.security.interfaces.ECPublicKey))

    /** Guarda la suscripción de un celular. Devuelve null o el texto del error. */
    fun subscribe(ctx: Context, sub: JSONObject, name: String): String? {
        val endpoint = sub.optString("endpoint")
        val keys = sub.optJSONObject("keys") ?: return "Suscripción no válida."
        val host = try { URI(endpoint).let { if (it.scheme == "https") it.host else null } } catch (_: Exception) { null }
            ?: return "Suscripción no válida."
        if (PUSH_HOSTS.none { host == it.trimStart('.') || host.endsWith(it) }) return "Servicio de avisos no reconocido."
        try {
            require(B64u.dec(keys.optString("p256dh")).size == 65 && B64u.dec(keys.optString("auth")).size == 16)
        } catch (_: Exception) { return "Suscripción no válida." }
        synchronized(lock) {
            val f = file(ctx, "push-subs.json")
            val arr = readArray(f)
            val keep = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("endpoint") != endpoint) keep.put(o)
            }
            keep.put(JSONObject().put("endpoint", endpoint)
                .put("p256dh", keys.optString("p256dh")).put("auth", keys.optString("auth"))
                .put("name", name).put("at", System.currentTimeMillis()))
            val trimmed = JSONArray()
            for (i in maxOf(0, keep.length() - MAX_SUBS) until keep.length()) trimmed.put(keep.get(i))
            write(f, trimmed.toString())
        }
        return null
    }

    fun unsubscribe(ctx: Context, endpoint: String) = synchronized(lock) {
        val f = file(ctx, "push-subs.json")
        val arr = readArray(f)
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("endpoint") != endpoint) keep.put(o)
        }
        write(f, keep.toString())
    }

    fun isSubscribed(ctx: Context, endpoint: String): Boolean = synchronized(lock) {
        val arr = readArray(file(ctx, "push-subs.json"))
        (0 until arr.length()).any { arr.optJSONObject(it)?.optString("endpoint") == endpoint }
    }

    fun pushAll(ctx: Context, payload: JSONObject) {
        val app = ctx.applicationContext
        io.execute {
            val subs = synchronized(lock) { readArray(file(app, "push-subs.json")) }
            if (subs.length() == 0) return@execute
            val kp = try { vapid(app) } catch (e: Exception) { Log.e(TAG, "Clave de avisos", e); return@execute }
            val data = payload.toString().toByteArray()
            for (i in 0 until subs.length()) {
                val s = subs.optJSONObject(i) ?: continue
                val endpoint = s.optString("endpoint")
                try {
                    val body = WebPush.encrypt(data, B64u.dec(s.optString("p256dh")), B64u.dec(s.optString("auth")))
                    val c = URL(endpoint).openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 10_000; c.readTimeout = 15_000
                    c.doOutput = true
                    c.setRequestProperty("Content-Encoding", "aes128gcm")
                    c.setRequestProperty("Content-Type", "application/octet-stream")
                    c.setRequestProperty("TTL", "86400")
                    c.setRequestProperty("Urgency", "high")
                    c.setRequestProperty("Authorization", WebPush.vapidHeader(endpoint, kp, PUSH_SUBJECT))
                    c.outputStream.use { it.write(body) }
                    val code = c.responseCode
                    c.disconnect()
                    Log.i(TAG, "Aviso enviado a ${s.optString("name")}: $code")
                    // 404/410: el celular ya no tiene esa suscripción.
                    if (code == 404 || code == 410) unsubscribe(app, endpoint)
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo enviar el aviso a ${s.optString("name")}: ${e.message}")
                }
            }
        }
    }
}
