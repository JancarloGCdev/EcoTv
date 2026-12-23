package com.tvespejo

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Mensajes programados: se guardan en la TV y salen a su hora aunque el
 * celular esté apagado. Pueden ser de una vez (fecha y hora) o repetirse
 * ciertos días de la semana. La hora es la de la TV.
 *
 * Si la TV estaba apagada a la hora, el mensaje sale al encenderla siempre
 * que no hayan pasado más de 2 horas (si no, se salta ese turno).
 */
object Schedules {
    private const val TAG = "TVEspejo"
    private const val MAX = 50
    private const val LATE_OK_MS = 2 * 3600_000L
    private const val TICK_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var app: Context? = null
    @Volatile var changed: (() -> Unit)? = null

    private val tick = object : Runnable {
        override fun run() {
            try { check() } catch (e: Exception) { Log.e(TAG, "Programados", e) }
            main.postDelayed(this, TICK_MS)
        }
    }

    fun start(ctx: Context) {
        if (app != null) return
        app = ctx.applicationContext
        main.postDelayed(tick, 5_000L)
    }

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "programados.json")

    private fun load(ctx: Context): JSONArray = try {
        val f = file(ctx); if (f.exists()) JSONArray(f.readText()) else JSONArray()
    } catch (_: Exception) { JSONArray() }

    private fun save(ctx: Context, arr: JSONArray) {
        val f = file(ctx)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(f)
    }

    /** Días: bit 0 = lunes … bit 6 = domingo. 0 = una sola vez (usa "date"). */
    private fun nextRun(o: JSONObject, after: Long): Long {
        val hh = o.optInt("hh"); val mm = o.optInt("mm")
        val days = o.optInt("days")
        val c = Calendar.getInstance()
        if (days == 0) {
            val d = o.optString("date").split("-").mapNotNull { it.toIntOrNull() }
            if (d.size != 3) return -1
            c.set(d[0], d[1] - 1, d[2], hh, mm, 0); c.set(Calendar.MILLISECOND, 0)
            return c.timeInMillis
        }
        c.timeInMillis = after
        c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        c.set(Calendar.HOUR_OF_DAY, hh); c.set(Calendar.MINUTE, mm)
        for (i in 0..7) {
            if (i > 0) c.add(Calendar.DAY_OF_MONTH, 1)
            val dow = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7 // lunes = 0
            if (days and (1 shl dow) != 0 && c.timeInMillis > after) return c.timeInMillis
        }
        return -1
    }

    fun list(ctx: Context): JSONArray = synchronized(lock) { load(ctx) }

    /** Devuelve null si se guardó, o el texto del error. */
    fun add(ctx: Context, m: JSONObject, from: String): String? {
        val text = m.optString("text").trim().take(300)
        if (text.isEmpty()) return "Escribe el mensaje."
        val hh = m.optInt("hh", -1); val mm = m.optInt("mm", -1)
        if (hh !in 0..23 || mm !in 0..59) return "Elige la hora."
        val days = m.optInt("days", 0)
        if (days !in 0..127) return "Días no válidos."
        val date = m.optString("date")
        if (days == 0 && !Regex("""\d{4}-\d{2}-\d{2}""").matches(date)) return "Elige el día."
        val o = JSONObject()
            .put("id", java.util.UUID.randomUUID().toString().take(8))
            .put("text", text).put("hh", hh).put("mm", mm).put("days", days)
            .put("speak", m.optBoolean("speak")).put("ask", m.optBoolean("ask"))
            .put("from", from).put("created", System.currentTimeMillis())
        if (days == 0) o.put("date", date)
        val now = System.currentTimeMillis()
        val next = nextRun(o, now)
        if (next < 0) return "Fecha no válida."
        if (next <= now) return "Esa hora ya pasó. Elige una hora futura."
        o.put("next", next)
        synchronized(lock) {
            val arr = load(ctx)
            if (arr.length() >= MAX) return "Ya hay $MAX mensajes programados. Borra alguno."
            arr.put(o)
            save(ctx, arr)
        }
        Log.i(TAG, "Mensaje programado para ${java.util.Date(next)}")
        changed?.invoke()
        return null
    }

    fun remove(ctx: Context, id: String) {
        synchronized(lock) {
            val arr = load(ctx)
            val keep = JSONArray()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { if (it.optString("id") != id) keep.put(it) }
            save(ctx, keep)
        }
        changed?.invoke()
    }

    private fun check() {
        val ctx = app ?: return
        val now = System.currentTimeMillis()
        val due = ArrayList<JSONObject>()
        var dirty = false
        synchronized(lock) {
            val arr = load(ctx)
            val keep = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val next = o.optLong("next", -1)
                if (next < 0 || next > now) { keep.put(o); continue }
                dirty = true
                if (now - next <= LATE_OK_MS) due.add(o)
                if (o.optInt("days") != 0) {
                    o.put("next", nextRun(o, now))
                    keep.put(o)
                }
            }
            if (dirty) save(ctx, keep)
        }
        for (o in due) {
            Messages.deliver(ctx, o.optString("text"), o.optString("from"), o.optBoolean("speak"), o.optBoolean("ask"),
                title = "Mensaje programado de ${o.optString("from")}")
        }
        if (dirty) changed?.invoke()
    }
}
