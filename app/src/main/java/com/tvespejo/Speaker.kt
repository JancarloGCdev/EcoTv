package com.tvespejo

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Lee en voz alta los mensajes que llegan del celular, con el motor de voz de
 * la TV (en Google TV suele ser "Servicios de voz de Google"), en español.
 */
object Speaker {
    private const val TAG = "TVEspejo"
    private var tts: TextToSpeech? = null
    private var ready = false
    private val pending = ArrayList<String>()

    @Synchronized
    fun say(ctx: Context, text: String) {
        val t = tts
        if (t != null && ready) {
            speakNow(t, text)
            return
        }
        pending.add(text)
        if (t != null) return // todavia arrancando
        tts = TextToSpeech(ctx.applicationContext) { status -> onInit(status) }
    }

    @Synchronized
    private fun onInit(status: Int) {
        val t = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "La TV no tiene un motor de voz disponible ($status)")
            pending.clear()
            t.shutdown(); tts = null
            return
        }
        // Español de la región del sistema si es español; si no, español latino o el de España.
        val sys = Locale.getDefault()
        val candidates = listOf(
            if (sys.language == "es") sys else null,
            Locale("es", "US"), Locale("es", "MX"), Locale("es", "CO"), Locale("es", "ES"), Locale("es"),
        ).filterNotNull()
        for (l in candidates) {
            if (t.isLanguageAvailable(l) >= TextToSpeech.LANG_AVAILABLE) { t.language = l; break }
        }
        t.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        ready = true
        pending.forEach { speakNow(t, it) }
        pending.clear()
    }

    private fun speakNow(t: TextToSpeech, text: String) {
        t.speak(text, TextToSpeech.QUEUE_ADD, null, "msg-" + System.nanoTime())
    }
}
