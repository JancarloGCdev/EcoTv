package com.tvespejo

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.io.ByteArrayOutputStream

/**
 * Modo compatible: imagenes JPEG (unas 12 por segundo). Lo usa el navegador
 * cuando no puede decodificar H.264 (iPhone con iOS antiguo).
 */
class JpegGrabber(
    private val width: Int,
    private val height: Int,
    private val onFrame: (ByteArray) -> Unit,
) {
    private val thread = HandlerThread("jpeg").apply { start() }
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    val surface: Surface get() = reader.surface
    private var bitmap: Bitmap? = null
    private var last = 0L
    // Entre dos envíos se guarda el cuadro más nuevo y se manda al cumplirse la espera: si se
    // descartara, al quedarse quieta la TV la página se quedaría con una imagen vieja o negra.
    private var pendiente: android.media.Image? = null
    private var espera = false
    private val handler = Handler(thread.looper)
    private val out = ByteArrayOutputStream(256 * 1024)

    @Volatile var lastJpeg: ByteArray? = null
        private set

    init {
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            pendiente?.close()
            pendiente = img
            if (!espera) { espera = true; handler.postDelayed({ mandar() }, maxOf(0L, last + 80 - SystemClock.uptimeMillis())) }
        }, handler)
    }

    private fun mandar() {
        espera = false
        val img = pendiente ?: return
        pendiente = null
        try {
            last = SystemClock.uptimeMillis()
            val plane = img.planes[0]
            val rowWidth = plane.rowStride / plane.pixelStride
            var bmp = bitmap
            if (bmp == null || bmp.width != rowWidth) {
                bmp = Bitmap.createBitmap(rowWidth, height, Bitmap.Config.ARGB_8888)
                bitmap = bmp
            }
            bmp!!.copyPixelsFromBuffer(plane.buffer)
            val frame = if (rowWidth != width) Bitmap.createBitmap(bmp, 0, 0, width, height) else bmp
            out.reset()
            frame.compress(Bitmap.CompressFormat.JPEG, 60, out)
            if (frame !== bmp) frame.recycle()
            val jpg = out.toByteArray()
            lastJpeg = jpg
            onFrame(jpg)
        } catch (_: Exception) {
        } finally {
            try { img.close() } catch (_: Exception) {}
        }
    }

    fun release() {
        reader.setOnImageAvailableListener(null, null)
        handler.post { handler.removeCallbacksAndMessages(null); try { pendiente?.close() } catch (_: Exception) {}; pendiente = null; reader.close() }
        thread.quitSafely()
    }
}
