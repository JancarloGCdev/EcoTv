package com.tvespejo

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File

/**
 * Reproduce en la TV los mensajes de voz grabados en el celular (con su
 * propio micrófono, sin pasar por ningún servicio). Si llegan varios, suenan
 * uno detrás de otro.
 */
object VoicePlayer {
    private const val TAG = "TVEspejo"
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<File>()
    private var player: MediaPlayer? = null

    fun play(ctx: Context, data: ByteArray, mime: String, seconds: Int, from: String) {
        val app = ctx.applicationContext
        val ext = when {
            "mp4" in mime || "aac" in mime || "m4a" in mime -> "m4a"
            "ogg" in mime -> "ogg"
            else -> "webm"
        }
        val f = File(app.cacheDir, "voz-${System.nanoTime()}.$ext")
        try {
            f.writeBytes(data)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo guardar el mensaje de voz", e)
            return
        }
        val dur = if (seconds > 0) " · $seconds s" else ""
        Inbox.add(app, "voice", if (seconds > 0) "Nota de voz de $seconds s" else "Nota de voz", from)
        MessageOverlay.show(app, "De $from$dur", title = "Mensaje de voz", showMs = ((seconds + 3) * 1000L).coerceIn(5_000L, 35_000L))
        main.post {
            queue.addLast(f)
            if (player == null) next()
        }
    }

    private fun next() {
        val f = queue.removeFirstOrNull() ?: return
        val mp = MediaPlayer()
        fun done() {
            try { mp.release() } catch (_: Exception) {}
            f.delete()
            player = null
            next()
        }
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(f.path)
            mp.setOnCompletionListener { done() }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "Error al reproducir el mensaje de voz ($what/$extra)")
                done(); true
            }
            mp.prepare()
            player = mp
            mp.start()
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo reproducir el mensaje de voz", e)
            done()
        }
    }
}
