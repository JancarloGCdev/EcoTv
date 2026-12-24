package com.tvespejo

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * "¿Dejar entrar a este equipo?" en la TV. Empieza con el foco en Rechazar
 * para que un OK sin querer no deje entrar a nadie. Si nadie contesta, se
 * cierra sola y la solicitud vence.
 */
class ApproveActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var reqId = ""
    private val tick = object : Runnable {
        override fun run() {
            val r = Approvals.next()
            if (r == null) { finish(); return }
            if (r.id != reqId) build()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.parseColor("#D9050A14")))
        build()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        build()
    }

    override fun onResume() { super.onResume(); main.postDelayed(tick, 1000) }
    override fun onPause() { super.onPause(); main.removeCallbacks(tick) }

    private fun build() {
        val r = Approvals.next() ?: run { finish(); return }
        reqId = r.id
        val ctx = this
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(ctx, Ui.CARD, 24f, Ui.WARN, 2f)
            val p = Ui.dp(ctx, 36f)
            setPadding(p, p, p, p)
        }
        card.addView(Ui.text(ctx, 18f, Ui.WARN, bold = true).apply { text = "Solicitud de entrada" })
        card.addView(Ui.text(ctx, 32f, Ui.TEXT, bold = true).apply {
            text = "¿Dejar entrar a «${r.name}»?"
            setPadding(0, Ui.dp(ctx, 8f), 0, Ui.dp(ctx, 12f))
        })
        val why = StringBuilder(if (r.via == "qr") "Tiene una foto del código QR de esta TV y está en otra red." else "Escribió bien la contraseña del perfil")
        if (r.via != "qr") why.append(if (r.via == "internet") ", desde internet." else ", desde la red de la casa.")
        why.append(if (r.wasRemoved) "\nEste equipo fue quitado antes de la lista de dispositivos."
                   else "\nEs un equipo que esta TV no conoce.")
        why.append("\nSi no sabes quién es, recházalo" + if (r.via == "qr") "." else " y cambia la contraseña.")
        card.addView(Ui.text(ctx, 18f, Ui.DIM).apply { text = why })

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, Ui.dp(ctx, 28f), 0, 0)
        }
        val deny = Ui.button(ctx, "Rechazar", primary = true) { Approvals.decide(ctx, r.id, false); next() }
        val allow = Ui.button(ctx, "Dejar entrar") { Approvals.decide(ctx, r.id, true); next() }
        row.addView(allow, LinearLayout.LayoutParams(-2, -2))
        row.addView(deny, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(ctx, 16f) })
        card.addView(row)

        val root = FrameLayout(ctx)
        root.addView(card, FrameLayout.LayoutParams(Ui.dp(ctx, 760f), -2, Gravity.CENTER))
        setContentView(root)
        deny.requestFocus()
    }

    private fun next() {
        if (Approvals.next() == null) finish() else build()
    }
}
