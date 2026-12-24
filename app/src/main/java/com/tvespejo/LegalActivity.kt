package com.tvespejo

import android.app.Activity
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Html
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Privacidad, condiciones, marcas y licencias, para leer con el control.
 * El texto es el mismo de la página (assets/web/legal.html y licencias.txt).
 */
class LegalActivity : Activity() {
    private class Row(val text: String, val kind: Char) // 't' título, 's' subtítulo, 'p' texto

    private lateinit var list: ListView
    private lateinit var btnLegal: View
    private lateinit var btnLic: View
    private var rows: List<Row> = emptyList()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int): Any = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun isEnabled(i: Int) = false
        override fun areAllItemsEnabled() = false
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val v = old as? TextView ?: Ui.text(this@LegalActivity, 18f)
            val r = rows[i]
            v.text = r.text
            v.textSize = when (r.kind) { 't' -> 26f; 's' -> 20f; else -> 18f }
            v.setTextColor(if (r.kind == 'p') Ui.DIM else Ui.TEXT)
            v.typeface = if (r.kind == 'p') Typeface.DEFAULT else Typeface.DEFAULT_BOLD
            v.setPadding(0, Ui.dp(this@LegalActivity, if (r.kind == 'p') 6f else 20f), 0, Ui.dp(this@LegalActivity, 4f))
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val padH = Ui.dp(this, 64f); val padV = Ui.dp(this, 32f)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            setPadding(padH, padV, padH, padV)
            clipChildren = false; clipToPadding = false
        }
        val top = LinearLayout(this).apply { clipChildren = false; clipToPadding = false }
        btnLegal = Ui.button(this, "Privacidad y condiciones") { show(readLegal()) }
        btnLic = Ui.button(this, "Licencias de terceros") { show(readLicenses()) }
        top.addView(btnLegal)
        top.addView(btnLic, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@LegalActivity, 14f) })
        root.addView(top)
        root.addView(Ui.text(this, 14f, Ui.DIM).apply { text = "▲ ▼ para leer · Atrás para salir" },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@LegalActivity, 14f) })

        list = ListView(this).apply {
            divider = null
            isVerticalScrollBarEnabled = true
            isFocusable = true
            setSelector(android.R.color.transparent)
            setOnKeyListener { _, code, e ->
                val dir = when (code) {
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> 1
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> -1
                    else -> 0
                }
                when {
                    dir == 0 -> false
                    // Arriba del todo: el foco vuelve a los botones.
                    dir < 0 && !canScrollList(-1) -> { if (e.action == KeyEvent.ACTION_DOWN) btnLegal.requestFocus(); true }
                    else -> { if (e.action == KeyEvent.ACTION_DOWN) smoothScrollBy(dir * height * 6 / 10, 220); true }
                }
            }
        }
        list.adapter = adapter
        // Dentro de su propio marco: el texto se recorta y no se monta sobre lo de arriba.
        root.addView(android.widget.FrameLayout(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = Ui.dp(this@LegalActivity, 6f) })
        setContentView(root)
        show(readLegal())
    }

    private fun show(r: List<Row>) {
        rows = r
        adapter.notifyDataSetChanged()
        list.setSelection(0)
        list.post { list.requestFocus() }
    }

    private fun asset(name: String) = try {
        assets.open("web/$name").use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (_: Exception) { "" }

    private fun readLegal(): List<Row> {
        val main = asset("legal.html").substringAfter("<main>").substringBefore("</main>")
        return Regex("<(h1|h2|h3|p|li)[^>]*>(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL).findAll(main).map {
            val tag = it.groupValues[1]
            @Suppress("DEPRECATION")
            val t = (if (Build.VERSION.SDK_INT >= 24) Html.fromHtml(it.groupValues[2], Html.FROM_HTML_MODE_COMPACT)
                     else Html.fromHtml(it.groupValues[2])).toString().trim()
            Row(if (tag == "li") "•  $t" else t, when (tag) { "h1", "h2" -> 't'; "h3" -> 's'; else -> 'p' })
        }.toList()
    }

    private fun readLicenses(): List<Row> =
        asset("licencias.txt").split(Regex("\n\\s*\n|\n={20,}\n")).map { it.trim('\n', '=') }.filter { it.isNotBlank() }
            .map { Row(it, if (it.startsWith("* ") && it.lines().all { l -> l.startsWith("* ") }) 's' else 'p') }
}
