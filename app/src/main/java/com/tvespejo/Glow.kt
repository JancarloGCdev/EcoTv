package com.tvespejo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView

/**
 * Fondo de lo que tiene el foco: la pieza encendida y, alrededor, una luz que
 * se va apagando. La luz se pinta por fuera de la vista (ver [release]).
 */
class Glow(ctx: Context, private val top: Int, private val bottom: Int, radiusDp: Float,
           private val strength: Float = 1f) : Drawable() {
    private val radius = Ui.dp(ctx, radiusDp).toFloat()
    private val spread = Ui.dp(ctx, SPREAD_DP).toFloat()
    private val light = Paint(Paint.ANTI_ALIAS_FLAG)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private var a = 255

    override fun onBoundsChange(b: Rect) {
        body.shader = LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(), top, bottom, Shader.TileMode.CLAMP)
    }

    override fun draw(c: Canvas) {
        // Capas muy tenues, de afuera hacia adentro: sumadas forman el degradado de luz.
        for (i in STEPS downTo 1) {
            val t = i / STEPS.toFloat()
            val grow = spread * t
            light.color = Ui.ACCENT
            light.alpha = (a * strength * 0.075f * (1f - t * 0.8f)).toInt()
            r.set(bounds); r.inset(-grow, -grow)
            c.drawRoundRect(r, radius + grow, radius + grow, light)
        }
        r.set(bounds)
        body.alpha = a
        c.drawRoundRect(r, radius, radius, body)
    }

    override fun setAlpha(alpha: Int) { if (a != alpha) { a = alpha; invalidateSelf() } }
    override fun getAlpha() = a
    override fun setColorFilter(f: ColorFilter?) { body.colorFilter = f }
    @Deprecated("Lo pide Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        const val SPREAD_DP = 16f
        private const val STEPS = 16

        fun button(ctx: Context) = Glow(ctx, Color.parseColor("#66A5FF"), Ui.ACCENT, 14f)

        /** Para piezas grandes u oscuras (interruptores, mensajes): luz más suave. */
        fun card(ctx: Context, radiusDp: Float) =
            Glow(ctx, Color.parseColor("#2A4270"), Color.parseColor("#223760"), radiusDp, 0.8f)

        /**
         * Deja que la luz de [v] se vea fuera de sus cajas. Las listas que se
         * desplazan siguen recortando lo que se sale de ellas (ver [keepInside]).
         */
        fun release(v: View) {
            var p = v.parent as? ViewGroup
            while (p != null) {
                p.clipChildren = false
                p.clipToPadding = false
                (p as? ScrollView)?.let { keepInside(it) }
                for (i in 0 until p.childCount) (p.getChildAt(i) as? ScrollView)?.let { keepInside(it) }
                p = p.parent as? ViewGroup
            }
        }

        private fun keepInside(s: ScrollView) {
            if (s.clipBounds != null) return
            s.clipBounds = Rect(0, 0, s.width, s.height)
            s.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> s.clipBounds = Rect(0, 0, r - l, b - t) }
        }
    }
}
