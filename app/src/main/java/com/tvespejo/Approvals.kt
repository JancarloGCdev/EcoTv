package com.tvespejo

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Aprobación en la TV para entrar con la contraseña.
 *
 * Cada página guarda un identificador al azar de su equipo ("did") y lo manda
 * al entrar. Si un equipo se quita desde la lista de dispositivos:
 *  - ese equipo queda marcado: aunque sepa la contraseña, alguien frente a la
 *    TV tiene que aceptarlo;
 *  - y se activa "aprobar equipos nuevos": como el identificador se puede
 *    borrar (otro navegador, modo privado), también los equipos que la TV no
 *    conoce necesitan aprobación. Se puede apagar en la pantalla de la TV.
 * Los equipos que ya quedaron recordados siguen entrando solos.
 *
 * Contra el abuso (que alguien llene la TV de ventanas):
 *  - solo se pide aprobación después de acertar la contraseña (los fallos ya
 *    se bloquean con espera creciente, ver Auth);
 *  - una solicitud a la vez por equipo y como mucho 3 esperando;
 *  - como mucho 8 solicitudes cada 10 minutos en total;
 *  - si la TV rechaza, ese equipo y esa dirección esperan 10 min (luego 20,
 *    40… hasta 24 h); si nadie contesta, 2 min;
 *  - 3 rechazos en una hora: 30 min sin aceptar solicitudes de nadie.
 */
object Approvals {
    private const val TAG = "TVEspejo"
    private const val FILE = "aprobaciones"
    private const val MAX_PENDING = 3
    private const val WAIT_MS = 90_000L
    private const val WINDOW_MS = 10 * 60_000L
    private const val MAX_PER_WINDOW = 8
    private const val DENY_MS = 10 * 60_000L
    private const val MAX_DENY_MS = 24 * 3600_000L
    private const val TIMEOUT_MS = 2 * 60_000L
    private const val QUIET_MS = 30 * 60_000L

    private val rnd = SecureRandom()
    private val main = Handler(Looper.getMainLooper())

    class Req(val id: String, val key: String, val didh: String, val name: String, val via: String,
              val ipKey: String, val wasRemoved: Boolean) {
        val at = System.currentTimeMillis()
        @Volatile var state = "wait"   // wait | ok | denied | expired
    }

    private val pending = LinkedHashMap<String, Req>()
    private val cooldown = HashMap<String, Pair<Long, Int>>() // clave -> (hasta, nivel)
    private val recent = ArrayList<Long>()
    private val denies = ArrayList<Long>()
    private var quietUntil = 0L

    /** Para la pantalla de la TV. */
    @Volatile var changed: (() -> Unit)? = null

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)

    /** Huella del identificador del equipo (no se guarda el identificador en sí). "" si no vino o no es válido. */
    fun didHash(did: String?): String {
        if (did == null || !Regex("[A-Za-z0-9_-]{16,64}").matches(did)) return ""
        return b64(MessageDigest.getInstance("SHA-256").digest("tvespejo-did:$did".toByteArray())).take(16)
    }

    fun requireNew(ctx: Context) = sp(ctx).getBoolean("nuevos", false)
    fun setRequireNew(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("nuevos", on).apply()
        main.post { changed?.invoke() }
    }

    private fun trusted(ctx: Context) = try { JSONArray(sp(ctx).getString("conocidos", "[]")) } catch (_: Exception) { JSONArray() }
    private fun blocked(ctx: Context) = try { JSONObject(sp(ctx).getString("quitados", "{}")) } catch (_: Exception) { JSONObject() }

    private fun isTrusted(ctx: Context, h: String): Boolean {
        val a = trusted(ctx)
        return (0 until a.length()).any { a.optString(it) == h }
    }

    fun isBlocked(ctx: Context, h: String) = h.isNotEmpty() && blocked(ctx).has(h)

    /** ¿Este equipo necesita que lo acepten en la TV para entrar con la contraseña? */
    @Synchronized
    fun needs(ctx: Context, h: String): Boolean =
        isBlocked(ctx, h) || (requireNew(ctx) && (h.isEmpty() || !isTrusted(ctx, h)))

    /** Entró bien sin necesitar aprobación (o fue aprobado): la TV ya lo conoce. */
    @Synchronized
    fun trust(ctx: Context, h: String) {
        if (h.isEmpty()) return
        val b = blocked(ctx)
        if (b.has(h)) { b.remove(h); sp(ctx).edit().putString("quitados", b.toString()).apply() }
        if (isTrusted(ctx, h)) return
        val a = trusted(ctx)
        a.put(h)
        val out = JSONArray()
        for (i in maxOf(0, a.length() - 100) until a.length()) out.put(a.get(i))
        sp(ctx).edit().putString("conocidos", out.toString()).apply()
    }

    /** Se quitó un equipo desde la lista de dispositivos. */
    @Synchronized
    fun block(ctx: Context, h: String, name: String) {
        if (h.isNotEmpty()) {
            val b = blocked(ctx)
            b.put(h, Safe.line(name))
            while (b.length() > 100) b.remove(b.keys().next())
            val a = trusted(ctx)
            val out = JSONArray()
            for (i in 0 until a.length()) if (a.optString(i) != h) out.put(a.optString(i))
            sp(ctx).edit().putString("quitados", b.toString()).putString("conocidos", out.toString()).apply()
        }
        setRequireNew(ctx, true)
    }

    private fun cooling(key: String, now: Long): Long {
        val c = cooldown[key] ?: return 0
        return if (c.first > now) c.first - now else 0
    }

    private fun punish(key: String, base: Long, now: Long) {
        if (key.isEmpty()) return
        val level = cooldown[key]?.second ?: 0
        val ms = minOf(base shl minOf(level, 10), MAX_DENY_MS)
        cooldown[key] = Pair(now + ms, level + 1)
        if (cooldown.size > 500) cooldown.entries.removeAll { it.value.first < now - MAX_DENY_MS }
    }

    private fun mins(ms: Long) = ((ms + 59_999) / 60_000).toInt()

    private fun expire(now: Long) {
        val it = pending.values.iterator()
        while (it.hasNext()) {
            val r = it.next()
            if (r.state == "wait" && now - r.at > WAIT_MS) {
                r.state = "expired"
                punish("d:" + r.didh, TIMEOUT_MS, now); punish(r.ipKey, TIMEOUT_MS, now)
            }
            // Las ya resueltas se guardan un rato para que el celular lea el resultado.
            if (r.state != "wait" && now - r.at > WAIT_MS + 60_000L) it.remove()
        }
    }

    sealed class Result {
        class Pending(val req: Req) : Result()
        class Refused(val msg: String) : Result()
    }

    /** Pide aprobación (la contraseña ya se comprobó). */
    @Synchronized
    fun request(ctx: Context, h: String, name: String, via: String, ipKey: String): Result {
        val now = System.currentTimeMillis()
        expire(now)
        if (quietUntil > now) return Result.Refused("La TV no está aceptando solicitudes ahora. Prueba en ${mins(quietUntil - now)} min.")
        val wait = maxOf(if (h.isNotEmpty()) cooling("d:$h", now) else 0, cooling(ipKey, now))
        if (wait > 0) return Result.Refused("La TV rechazó o no contestó tu solicitud. Podrás pedir otra en ${mins(wait)} min.")
        pending.values.firstOrNull { it.state == "wait" && h.isNotEmpty() && it.didh == h }?.let { return Result.Pending(it) }
        if (pending.values.count { it.state == "wait" } >= MAX_PENDING)
            return Result.Refused("Hay otras solicitudes esperando en la TV. Prueba en un momento.")
        recent.removeAll { now - it > WINDOW_MS }
        if (recent.size >= MAX_PER_WINDOW) return Result.Refused("Demasiadas solicitudes seguidas. Prueba en unos minutos.")
        recent.add(now)
        val req = Req(randomId(6), randomId(24), h, Safe.line(name).ifEmpty { "Equipo sin nombre" }, via, ipKey, isBlocked(ctx, h))
        pending[req.id] = req
        Log.i(TAG, "Solicitud de entrada de ${req.name} ($via)")
        main.post { showNext(ctx.applicationContext); changed?.invoke() }
        return Result.Pending(req)
    }

    /** El celular pregunta cómo va su solicitud (con la clave que solo él recibió). */
    @Synchronized
    fun poll(id: String, key: String): Req? {
        expire(System.currentTimeMillis())
        val r = pending[id] ?: return null
        if (!MessageDigest.isEqual(r.key.toByteArray(), key.toByteArray())) return null
        if (r.state == "ok") pending.remove(id) // el token se entrega una sola vez
        return r
    }

    /** Respuesta desde la TV. */
    @Synchronized
    fun decide(ctx: Context, id: String, allow: Boolean) {
        val r = pending[id] ?: return
        if (r.state != "wait") return
        val now = System.currentTimeMillis()
        if (allow) {
            r.state = "ok"
            trust(ctx, r.didh)
            cooldown.remove("d:" + r.didh); cooldown.remove(r.ipKey)
        } else {
            r.state = "denied"
            punish("d:" + r.didh, DENY_MS, now); punish(r.ipKey, DENY_MS, now)
            denies.removeAll { now - it > 3600_000L }
            denies.add(now)
            if (denies.size >= 3) { quietUntil = now + QUIET_MS; denies.clear() }
        }
        Log.i(TAG, "Solicitud de ${r.name}: ${r.state}")
        main.post { showNext(ctx.applicationContext); changed?.invoke() }
    }

    /** La primera solicitud sin contestar (la que muestra la ventana). */
    @Synchronized
    fun next(): Req? {
        expire(System.currentTimeMillis())
        return pending.values.firstOrNull { it.state == "wait" }
    }

    private fun showNext(ctx: Context) {
        val r = next() ?: return
        try {
            ctx.startActivity(Intent(ctx, ApproveActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("id", r.id))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo mostrar la solicitud", e)
            MessageOverlay.show(ctx, "${r.name} quiere entrar. Abre TV Espejo para aceptarlo.", title = "Solicitud de entrada")
        }
    }

    private fun randomId(bytes: Int) = b64(ByteArray(bytes).also { rnd.nextBytes(it) })
}
