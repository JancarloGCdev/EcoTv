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
    private var startedAt = 0L

    /**
     * Prepara el motor de voz al iniciar la app: arrancarlo y cargar la voz
     * tarda varios segundos, y si se hace al llegar el mensaje se nota la demora.
     */
    @Synchronized
    fun warmUp(ctx: Context) {
        if (tts != null) return
        startedAt = System.currentTimeMillis()
        tts = TextToSpeech(ctx.applicationContext) { status -> onInit(status) }
    }

    @Synchronized
    fun say(ctx: Context, text: String) {
        val t = tts
        if (t != null && ready) {
            speakNow(t, text)
            return
        }
        pending.add(text)
        if (t != null) return // todavia arrancando
        startedAt = System.currentTimeMillis()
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
        // Una voz instalada en la TV responde al instante; las de internet tardan en empezar.
        try {
            val lang = t.voice?.locale ?: t.language
            val local = t.voices?.filter {
                it.locale.language == "es" && !it.isNetworkConnectionRequired &&
                    !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }.orEmpty()
            val best = local.filter { it.locale == lang }.maxByOrNull { it.quality }
                ?: local.filter { it.locale.country == lang?.country }.maxByOrNull { it.quality }
                ?: local.maxByOrNull { it.quality }
            if (best != null) t.voice = best
            Log.i(TAG, "Voz lista en ${System.currentTimeMillis() - startedAt} ms: ${t.voice?.name} (${local.size} voces locales en español)")
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo elegir una voz local", e)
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
