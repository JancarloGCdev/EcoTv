package com.tvespejo

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout

/**
 * Aviso flotante en la esquina superior derecha de la TV, encima de cualquier
 * app (como el aviso de "sin conexion"). Se oculta solo despues de unos segundos.
 */
object MessageOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var current: View? = null
    private var currentWm: WindowManager? = null
    private val hide = Runnable { remove(animated = true) }

    /** Devuelve false si la TV no permite mostrarlo. */
    fun show(
        appCtx: Context,
        text: String,
        title: String = "Mensaje desde el celular",
        showMs: Long? = null,
    ): Boolean {
        val svc = ControlService.instance
        val ctx: Context
        val type: Int
        when {
            svc != null -> {
                ctx = svc
                type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }
            Build.VERSION.SDK_INT >= 26 && Settings.canDrawOverlays(appCtx) -> {
                ctx = appCtx
                type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            }
            else -> return false
        }
        main.post { display(ctx, type, text, title, showMs) }
        return true
    }

    /** Quita el aviso que haya, para que no tape la ventana de responder. */
    fun quitar() { main.post { remove(animated = false) } }

    /** Lo que dura un mensaje en la TV: lo que se tarda en leerlo con calma. */
    fun dura(text: String): Long = (4_000L + text.length * 70L).coerceIn(5_000L, 25_000L)

    private fun display(ctx: Context, type: Int, text: String, title: String, showMs: Long?) {
        remove(animated = false)
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(ctx, Ui.CARD, 18f, Ui.ACCENT, 2f)
            val p = Ui.dp(ctx, 18f)
            setPadding(p, p, Ui.dp(ctx, 24f), p)
            elevation = Ui.dp(ctx, 8f).toFloat()
        }
        val iconSize = Ui.dp(ctx, 44f)
        val icon = FrameLayout(ctx).apply { background = Ui.circle(Ui.ACCENT) }
        icon.addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_message)
            val p = Ui.dp(ctx, 10f); setPadding(p, p, p, p)
        }, FrameLayout.LayoutParams(iconSize, iconSize))
        card.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize).apply {
            marginEnd = Ui.dp(ctx, 16f)
        })
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Ui.text(ctx, 14f, Ui.DIM).apply { this.text = title })
        val margin = Ui.dp(ctx, 40f)
        val pantalla = ctx.resources.displayMetrics
        var franja = false
        texts.addView(Ui.text(ctx, 22f, Ui.TEXT, bold = true).apply {
            // Sin esto, cambiar el texto ya medido cierra la app.
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            this.text = text
            maxWidth = (pantalla.widthPixels * 0.38).toInt()
            measure(View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST), 0)
            // Corto: tarjeta en la esquina. Largo: franja a todo lo ancho, de pocas líneas,
            // para que tape lo menos posible de lo que se está viendo.
            franja = lineCount > 3
            if (franja) {
                if (text.count { it == '\n' } > 2) this.text = text.replace(Regex("\\s*\n\\s*"), " · ")
                val ancho = pantalla.widthPixels - 2 * margin - iconSize - Ui.dp(ctx, 58f)
                maxWidth = ancho
                Ui.cabe(this, ancho, Ui.dp(ctx, 116f), floatArrayOf(20f, 18f, 16f))
            }
        })
        card.addView(texts)

        val lp = WindowManager.LayoutParams(
            if (franja) pantalla.widthPixels - 2 * margin else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = margin
            y = margin
        }
        try {
            wm.addView(card, lp)
        } catch (e: Exception) {
            return
        }
        current = card
        currentWm = wm
        card.alpha = 0f
        card.translationX = Ui.dp(ctx, 60f).toFloat()
        card.animate().alpha(1f).translationX(0f).setDuration(250).start()

        val ms = showMs ?: dura(text)
        main.removeCallbacks(hide)
        main.postDelayed(hide, ms)
    }

    private fun remove(animated: Boolean) {
        val v = current ?: return
        val wm = currentWm ?: return
        current = null
        currentWm = null
        val detach = { try { wm.removeViewImmediate(v) } catch (_: Exception) {} }
        if (animated) {
            v.animate().alpha(0f).translationX(Ui.dp(v.context, 60f).toFloat())
                .setDuration(250).withEndAction { detach() }.start()
        } else {
            detach()
        }
    }
}
