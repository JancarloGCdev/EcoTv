package com.tvespejo

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject
import java.util.Calendar

/**
 * Bandeja de mensajes recibidos en la TV, con filtro por equipo:
 * a la izquierda los equipos que mandaron algo, a la derecha sus mensajes.
 */
class InboxActivity : Activity() {
    private var filter: String? = null   // null = todos
    private var keepFocus = false
    private lateinit var devCol: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var header: android.widget.TextView
    private lateinit var clearBtn: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = this
        val padH = Ui.dp(ctx, 48f); val padV = Ui.dp(ctx, 32f)
        // Espacio para la luz del foco dentro de las listas (se compensa con márgenes negativos).
        val glow = Ui.dp(ctx, Glow.SPREAD_DP)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Ui.BG)
            setPadding(padH, padV, padH, padV)
        }
        // Izquierda: equipos.
        val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        left.addView(Ui.text(ctx, 28f, Ui.TEXT, bold = true).apply { text = "Mensajes" })
        left.addView(Ui.text(ctx, 15f, Ui.DIM).apply { text = "Lo que te mandaron a esta TV" },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(ctx, 16f) })
        devCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        left.addView(ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false; clipToPadding = false
            setPadding(glow, glow, glow, glow); addView(devCol)
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(-glow, -glow, -glow, -glow) })
        clearBtn = Ui.button(ctx, "Borrar") { confirmClear() }
        left.addView(clearBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(ctx, 12f) })
        root.addView(left, LinearLayout.LayoutParams(Ui.dp(ctx, 330f), -1).apply { marginEnd = Ui.dp(ctx, 28f) })

        // Derecha: mensajes.
        val right = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        header = Ui.text(ctx, 20f, Ui.DIM, bold = true)
        right.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(ctx, 12f) })
        list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        right.addView(ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false; clipToPadding = false
            setPadding(glow, glow, glow, glow); addView(list)
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(-glow, -glow, -glow, -glow) })
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        setContentView(root)
        render()
    }

    override fun onResume() {
        super.onResume()
        Inbox.changed = { render() }
        Inbox.markRead(this)
    }

    override fun onPause() {
        super.onPause()
        Inbox.changed = null
        Inbox.markRead(this)
    }

    private fun render() {
        val ctx = this
        val all = Inbox.list(ctx)
        val devs = LinkedHashMap<String, Int>()
        for (m in all) devs[m.optString("from")] = (devs[m.optString("from")] ?: 0) + 1
        if (filter != null && filter !in devs) filter = null

        devCol.removeAllViews()
        fun chip(label: String, count: Int, value: String?) {
            val b = Ui.button(ctx, "$label  ·  $count", primary = filter == value) { filter = value; keepFocus = true; render() }
            b.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            b.isSingleLine = true
            b.ellipsize = android.text.TextUtils.TruncateAt.END
            devCol.addView(b, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(ctx, 8f) })
            // Al elegir un equipo el foco se queda en él (la lista se vuelve a dibujar).
            if (keepFocus && filter == value) { keepFocus = false; b.post { b.requestFocus() } }
        }
        chip("Todos", all.size, null)
        for ((d, n) in devs) chip(d, n, d)

        val shown = if (filter == null) all else all.filter { it.optString("from") == filter }
        header.text = if (filter == null) "Todos los equipos" else "De $filter"
        Ui.setUsable(clearBtn, shown.isNotEmpty())
        list.removeAllViews()
        if (shown.isEmpty()) {
            list.addView(Ui.text(ctx, 18f, Ui.DIM).apply {
                text = "Todavía no hay mensajes. Desde el celular: «Mensaje a la pantalla», notas de voz o «Programar»."
            })
            return
        }
        for (m in shown) list.addView(item(m), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(ctx, 10f) })
    }

    private fun item(m: JSONObject): View {
        val ctx = this
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dp(ctx, 16f); setPadding(p, p, p, p)
            isFocusable = true
            Ui.focusable(this, Ui.CARD, 16f)
        }
        val kind = when (m.optString("kind")) {
            "voice" -> "🎤 Nota de voz"
            "sched" -> "⏰ Programado"
            else -> if (m.optBoolean("ask")) "↩ Pidió respuesta" else "💬 Mensaje"
        }
        val top = StringBuilder(kind).append("  ·  ").append(whenText(m.optLong("at")))
        if (filter == null) top.append("  ·  ").append(m.optString("from"))
        box.addView(Ui.text(ctx, 14f, if (m.optBoolean("new")) Ui.ACCENT else Ui.DIM, bold = true).apply { text = top })
        box.addView(Ui.text(ctx, 22f, Ui.TEXT).apply {
            text = m.optString("text")
            setPadding(0, Ui.dp(ctx, 4f), 0, 0)
        })
        if (m.has("reply")) box.addView(Ui.text(ctx, 16f, Ui.OK, bold = true).apply {
            text = "Respondiste: ${m.optString("reply")}"
            setPadding(0, Ui.dp(ctx, 6f), 0, 0)
        })
        return box
    }

    private fun whenText(at: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = at }
        val now = Calendar.getInstance()
        val time = DateFormat.getTimeFormat(this).format(c.time)
        return when {
            c.get(Calendar.YEAR) == now.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR) -> "hoy $time"
            c.get(Calendar.YEAR) == now.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR) - 1 -> "ayer $time"
            else -> DateFormat.format("d MMM", c).toString() + " $time"
        }
    }

    private fun confirmClear() {
        val f = filter
        AlertDialog.Builder(this)
            .setTitle(if (f == null) "¿Borrar todos los mensajes?" else "¿Borrar los mensajes de $f?")
            .setPositiveButton("Borrar") { _, _ -> Inbox.clear(this, f); filter = null; render() }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
