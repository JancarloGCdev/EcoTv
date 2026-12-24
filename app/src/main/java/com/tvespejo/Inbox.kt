package com.tvespejo

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Bandeja de la TV: los mensajes que llegaron (texto, voz, programados y los
 * que pedían respuesta), con el equipo que los mandó. Se guarda en la TV y se
 * ve en la pantalla de TV Espejo, filtrando por equipo.
 */
object Inbox {
    private const val FILE = "bandeja.json"
    private const val MAX = 200

    /** Para refrescar la pantalla de la bandeja si está abierta. */
    @Volatile var changed: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, FILE)

    private fun load(ctx: Context): JSONArray =
        try { JSONArray(file(ctx).readText()) } catch (_: Exception) { JSONArray() }

    private fun save(ctx: Context, a: JSONArray) {
        try { file(ctx).writeText(a.toString()) } catch (_: Exception) {}
        main.post { changed?.invoke() }
    }

    /** kind: text | voice | sched. Devuelve el id de la entrada. */
    @Synchronized
    fun add(ctx: Context, kind: String, text: String, from: String, ask: Boolean = false): String {
        val id = java.util.UUID.randomUUID().toString().take(8)
        val a = load(ctx)
        a.put(JSONObject()
            .put("id", id)
            .put("at", System.currentTimeMillis())
            .put("kind", kind)
            .put("from", Safe.line(from, 40).ifEmpty { "Equipo sin nombre" })
            .put("text", Safe.text(text, 300))
            .put("ask", ask)
            .put("new", true))
        val out = JSONArray()
        for (i in maxOf(0, a.length() - MAX) until a.length()) out.put(a.get(i))
        save(ctx, out)
        return id
    }

    @Synchronized
    fun setReply(ctx: Context, id: String, answer: String) {
        if (id.isEmpty()) return
        val a = load(ctx)
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            if (o.optString("id") == id) { o.put("reply", Safe.text(answer, 200)); save(ctx, a); return }
        }
    }

    /** Más recientes primero. */
    @Synchronized
    fun list(ctx: Context): List<JSONObject> {
        val a = load(ctx)
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.reversed()
    }

    @Synchronized
    fun unread(ctx: Context): Int {
        val a = load(ctx)
        return (0 until a.length()).count { a.optJSONObject(it)?.optBoolean("new") == true }
    }

    @Synchronized
    fun markRead(ctx: Context) {
        val a = load(ctx)
        var any = false
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { if (it.optBoolean("new")) { it.put("new", false); any = true } }
        if (any) save(ctx, a)
    }

    /** Borra todo, o solo lo de un equipo. */
    @Synchronized
    fun clear(ctx: Context, from: String? = null) {
        if (from == null) { save(ctx, JSONArray()); return }
        val a = load(ctx)
        val out = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { if (it.optString("from") != from) out.put(it) }
        save(ctx, out)
    }
}
