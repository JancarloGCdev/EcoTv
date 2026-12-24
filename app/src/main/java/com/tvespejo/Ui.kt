package com.tvespejo

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.TextView

/** Colores y piezas visuales de la pantalla de la TV (pensada para verse de lejos). */
object Ui {
    val BG = Color.parseColor("#0B1220")
    val CARD = Color.parseColor("#152036")
    val CARD_ACTIVE = Color.parseColor("#1B2A47")
    val LINE = Color.parseColor("#26375A")
    val TEXT = Color.parseColor("#E6ECF5")
    val DIM = Color.parseColor("#8A98B3")
    val ACCENT = Color.parseColor("#3D8BFD")
    val OK = Color.parseColor("#2EB67D")
    val WARN = Color.parseColor("#F5A524")
    val BTN = Color.parseColor("#22304D")
    val BTN_OFF = Color.parseColor("#182238")

    fun dp(ctx: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    fun rounded(ctx: Context, color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 2f) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(ctx, strokeDp), strokeColor)
        }

    fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private var regular: Typeface? = null
    private var strong: Typeface? = null

    /** La letra de la marca (Instrument Sans), la misma de la pagina. */
    fun brand(ctx: Context, bold: Boolean = false): Typeface {
        (if (bold) strong else regular)?.let { return it }
        val am = ctx.applicationContext.assets
        val path = "marca/letra.ttf"
        val t = try {
            if (android.os.Build.VERSION.SDK_INT >= 26)
                Typeface.Builder(am, path).setFontVariationSettings("'wght' ${if (bold) 600 else 400}, 'wdth' 100").build()
            else Typeface.create(Typeface.createFromAsset(am, path), if (bold) Typeface.BOLD else Typeface.NORMAL)
        } catch (_: RuntimeException) { null } ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (bold) strong = t else regular = t
        return t
    }

    /**
     * Texto que nunca se sale: achica la letra hasta que quepa en ese espacio y, si ni
     * así cabe (muchos saltos de línea), termina en «…».
     */
    fun cabe(v: TextView, ancho: Int, alto: Int, tamanos: FloatArray) {
        for (sp in tamanos) {
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            v.measure(android.view.View.MeasureSpec.makeMeasureSpec(ancho, android.view.View.MeasureSpec.AT_MOST), 0)
            if (v.measuredHeight <= alto) return
        }
        v.maxLines = ((alto - v.paddingTop - v.paddingBottom) / v.lineHeight).coerceAtLeast(1)
        v.ellipsize = android.text.TextUtils.TruncateAt.END
    }

    fun text(ctx: Context, sizeSp: Float, color: Int = TEXT, bold: Boolean = false) = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = brand(ctx, bold)
    }

    /**
     * Boton grande para manejar con el control: se ilumina con el foco y se
     * ve apagado cuando no se puede usar.
     */
    /** Interruptor de Calco: azul encendido, gris apagado, con la bolita blanca. */
    fun styleSwitch(s: android.widget.Switch) {
        val c = s.context
        s.typeface = brand(c)
        s.switchPadding = dp(c, 14f)
        fun pill(color: Int) = GradientDrawable().apply {
            setColor(color); cornerRadius = dp(c, 14f).toFloat(); setSize(dp(c, 48f), dp(c, 28f))
        }
        val on = intArrayOf(android.R.attr.state_checked)
        s.trackTintList = null
        s.thumbTintList = null
        s.trackDrawable = StateListDrawable().apply {
            addState(on, pill(ACCENT))
            addState(intArrayOf(), pill(Color.parseColor("#46536E")))
            setEnterFadeDuration(140); setExitFadeDuration(140)
        }
        // El borde transparente deja aire entre la bolita y la pista.
        s.thumbDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setSize(dp(c, 28f), dp(c, 28f))
            setStroke(dp(c, 4f), Color.TRANSPARENT)
        }
        s.switchMinWidth = dp(c, 48f)
    }

    /** Botón pequeño, para ir al lado del dato que cambia. */
    fun smallButton(ctx: Context, label: String, onClick: () -> Unit) = button(ctx, label, onClick = onClick).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        minHeight = dp(ctx, 36f); minimumHeight = dp(ctx, 36f)
        minWidth = 0; minimumWidth = 0
        setPadding(dp(ctx, 14f), 0, dp(ctx, 14f), 0)
        isSingleLine = true
    }

    /** Tarjeta grande y breve en el centro: que nadie dude de que ya quedó. */
    fun exito(raiz: android.widget.FrameLayout, titulo: String, detalle: String) {
        val c = raiz.context
        val card = android.widget.LinearLayout(c).apply {
            orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
            background = rounded(c, Color.parseColor("#F2152036"), 28f)
            val p = dp(c, 34f); setPadding(p + p / 3, p, p + p / 3, p)
            addView(android.widget.ImageView(c).apply {
                setImageResource(R.drawable.ic_check); background = circle(OK)
                val q = dp(c, 16f); setPadding(q, q, q, q)
            }, android.widget.LinearLayout.LayoutParams(dp(c, 76f), dp(c, 76f)))
            addView(text(c, 30f, TEXT, bold = true).apply { text = titulo; gravity = android.view.Gravity.CENTER; setPadding(0, dp(c, 18f), 0, 0) }, android.widget.LinearLayout.LayoutParams(-2, -2))
            addView(text(c, 18f, DIM).apply { text = detalle; gravity = android.view.Gravity.CENTER; setPadding(0, dp(c, 6f), 0, 0) }, android.widget.LinearLayout.LayoutParams(-2, -2))
        }
        raiz.addView(card, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
        card.alpha = 0f; card.scaleX = 0.9f; card.scaleY = 0.9f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).withEndAction {
            card.animate().alpha(0f).setStartDelay(2_400).setDuration(350).withEndAction { raiz.removeView(card) }.start()
        }.start()
    }

    fun button(ctx: Context, label: String, primary: Boolean = false, onClick: () -> Unit) = Button(ctx).apply {
        text = label
        typeface = brand(ctx, bold = true)
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        minHeight = dp(ctx, 52f)
        minimumHeight = dp(ctx, 52f)
        setPadding(dp(ctx, 24f), 0, dp(ctx, 24f), 0)
        val normal = if (primary) ACCENT else BTN
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(ctx, BTN_OFF, 14f))
            addState(intArrayOf(android.R.attr.state_focused), Glow.button(ctx))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(ctx, ACCENT, 14f))
            addState(intArrayOf(), rounded(ctx, normal, 14f))
            setEnterFadeDuration(140)
            setExitFadeDuration(140)
        }
        setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(Color.parseColor("#4A5873"), Color.WHITE)
            )
        )
        gravity = Gravity.CENTER
        stateListAnimator = null
        setOnFocusChangeListener { v, has ->
            if (has) Glow.release(v)
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f).setDuration(120).start()
        }
        setOnClickListener { onClick() }
    }

    /** Fondo de interruptores y mensajes: se enciende con el foco, sin contorno. */
    fun focusable(v: View, normal: Int, radiusDp: Float) {
        v.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), Glow.card(v.context, radiusDp))
            addState(intArrayOf(), rounded(v.context, normal, radiusDp))
            setEnterFadeDuration(140)
            setExitFadeDuration(140)
        }
        v.setOnFocusChangeListener { x, has -> if (has) Glow.release(x) }
    }

    fun setUsable(v: View, usable: Boolean) {
        v.isEnabled = usable
        v.isFocusable = usable
    }
}
