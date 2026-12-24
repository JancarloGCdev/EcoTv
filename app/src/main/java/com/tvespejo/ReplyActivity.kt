package com.tvespejo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * Ventana para contestar un mensaje con el control remoto: respuestas rápidas
 * o escribir una (con el teclado de la TV, que también deja dictar).
 * Se cierra sola si nadie responde en 2 minutos.
 */
class ReplyActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val autoClose = Runnable { finish() }
    private var msgText = ""
    private var from = ""
    private var inboxId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.parseColor("#CC050A14")))
        build(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        build(intent)
    }

    private fun build(i: Intent) {
        MessageOverlay.quitar()
        msgText = i.getStringExtra("text").orEmpty()
        from = i.getStringExtra("from").orEmpty()
        inboxId = i.getStringExtra("id").orEmpty()
        val title = i.getStringExtra("title") ?: "Mensaje"
        val ctx = this
        val ancho = (resources.displayMetrics.widthPixels * if (msgText.length > 120) 0.84 else 0.62).toInt()

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(ctx, Ui.CARD, 24f, Ui.ACCENT, 2f)
            val p = Ui.dp(ctx, 36f)
            setPadding(p, p, p, p)
        }
        card.addView(Ui.text(ctx, 18f, Ui.DIM).apply { text = title })
        card.addView(Ui.text(ctx, 34f, Ui.TEXT, bold = true).apply {
            text = msgText
            setPadding(0, Ui.dp(ctx, 8f), 0, Ui.dp(ctx, 24f))
            // Los botones de abajo siempre quedan a la vista.
            Ui.cabe(this, ancho - 2 * Ui.dp(ctx, 36f),
                resources.displayMetrics.heightPixels - Ui.dp(ctx, 350f), floatArrayOf(34f, 28f, 23f, 19f, 16f))
        })
        card.addView(Ui.text(ctx, 16f, Ui.DIM).apply { text = "Responde con el control:" })

        // Dos filas: en una sola, la última respuesta no cabía y quedaba aplastada.
        val quick = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ui.dp(ctx, 14f), 0, Ui.dp(ctx, 4f))
        }
        quick.clipChildren = false
        var line = LinearLayout(ctx)
        val answers = listOf("👍 Listo", "Ya voy", "Ahora no", "Llámame", "Gracias ❤️")
        var first: View? = null
        for ((n, a) in answers.withIndex()) {
            val b = Ui.button(ctx, a, primary = n == 0) { send(a) }
            if (first == null) first = b
            if (n % 3 == 0) {
                line = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
                quick.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = Ui.dp(ctx, 10f)
                })
            }
            line.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = Ui.dp(ctx, 14f)
            })
        }
        card.addView(quick)

        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(ctx).apply {
            hint = "Escribir otra respuesta…"
            typeface = Ui.brand(ctx)
            setHintTextColor(Ui.DIM)
            setTextColor(Ui.TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 1
            filters = arrayOf(android.text.InputFilter.LengthFilter(200))
            setPadding(Ui.dp(ctx, 18f), Ui.dp(ctx, 12f), Ui.dp(ctx, 18f), Ui.dp(ctx, 12f))
            setOnEditorActionListener { v, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE) {
                    val t = v.text.toString().trim()
                    if (t.isNotEmpty()) send(t)
                    true
                } else false
            }
            Ui.focusable(this, Ui.BTN, 14f)
        }
        row.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Ui.button(ctx, "Enviar") {
            val t = input.text.toString().trim()
            if (t.isNotEmpty()) send(t) else input.requestFocus()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = Ui.dp(ctx, 14f)
        })
        row.addView(Ui.button(ctx, "Cerrar") { finish() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = Ui.dp(ctx, 14f)
        })
        card.addView(row)

        val root = FrameLayout(ctx)
        root.addView(card, FrameLayout.LayoutParams(
            ancho, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)
        first?.requestFocus()
        main.removeCallbacks(autoClose)
        main.postDelayed(autoClose, 120_000)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        main.removeCallbacks(autoClose)
        main.postDelayed(autoClose, 120_000)
    }

    private fun send(answer: String) {
        Messages.reply(this, msgText, from, answer, inboxId)
        MessageOverlay.show(applicationContext, "«$answer»", title = "Respuesta enviada", showMs = 3_000L)
        finish()
    }

    override fun onDestroy() {
        main.removeCallbacks(autoClose)
        super.onDestroy()
    }
}
