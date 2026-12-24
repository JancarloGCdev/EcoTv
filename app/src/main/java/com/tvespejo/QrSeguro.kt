package com.tvespejo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * El código QR de la pantalla, que solo se ve en la TV: en la imagen que va a los
 * celulares (y en cualquier captura) ese cuadro sale vacío. Así, quien mira la TV
 * de lejos no puede usarlo para sumar otro equipo.
 */
class QrSeguro(ctx: Context) : SurfaceView(ctx), SurfaceHolder.Callback {
    private var bmp: Bitmap? = null
    private val pincel = Paint().apply { isFilterBitmap = false }

    /** Algunas cajitas no protegen la salida HDMI: ahí el cuadro saldría vacío también en la TV. */
    var protegido = false
        private set

    init {
        @Suppress("DEPRECATION")
        val d: Display? = if (Build.VERSION.SDK_INT >= 30) ctx.display
            else (ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
        protegido = d != null && d.flags and Display.FLAG_SECURE != 0
        setSecure(protegido)
        holder.addCallback(this)
        contentDescription = "Código QR para entrar con el celular"
    }

    fun poner(b: Bitmap?) {
        bmp = b
        visibility = if (b == null) INVISIBLE else VISIBLE
        pintar()
    }

    private fun pintar() {
        val b = bmp ?: return
        if (!holder.surface.isValid) return
        val c = try { holder.lockCanvas() } catch (_: Exception) { null } ?: return
        try {
            c.drawColor(Color.WHITE)
            // Cada cuadrito del código ocupa un número entero de puntos: se lee mejor de lejos.
            val k = maxOf(1, minOf(c.width, c.height) / b.width)
            val w = b.width * k; val x = (c.width - w) / 2; val y = (c.height - w) / 2
            c.drawBitmap(b, null, Rect(x, y, x + w, y + w), pincel)
        } finally { holder.unlockCanvasAndPost(c) }
    }

    override fun surfaceCreated(h: SurfaceHolder) = pintar()
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = pintar()
    override fun surfaceDestroyed(h: SurfaceHolder) {}
}
