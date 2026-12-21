package com.tvespejo

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONObject

/**
 * Traduce los comandos del celular. Volumen y multimedia van por AudioManager
 * (no necesitan permisos); flechas, OK, atras, inicio, toques y texto van por
 * el servicio de accesibilidad.
 */
object Controller {

    private const val NO_A11Y =
        "El control está desactivado: activa \"TV Espejo\" en Accesibilidad de la TV (o corre INSTALAR-EN-TV.bat)."

    /** Devuelve un mensaje de error para el celular, o null si salio bien. */
    fun handle(ctx: Context, msg: JSONObject): String? {
        return when (msg.optString("t")) {
            "key" -> key(ctx, msg.optString("k"))
            "tap" -> withA11y { it.tap(msg.optDouble("x").toFloat(), msg.optDouble("y").toFloat()) }
            "swipe" -> withA11y {
                it.swipe(
                    msg.optDouble("x1").toFloat(), msg.optDouble("y1").toFloat(),
                    msg.optDouble("x2").toFloat(), msg.optDouble("y2").toFloat(),
                    msg.optLong("ms", 300).coerceIn(50, 2000),
                )
            }
            "text" -> withA11y(failMsg = "No hay un campo de texto seleccionado en la TV.") {
                it.setText(msg.optString("s"))
            }
            "msg" -> {
                val text = msg.optString("s").trim().take(300)
                if (text.isEmpty()) return "Escribe un mensaje primero."
                val speak = msg.optBoolean("speak", false)
                if (speak) Speaker.say(ctx, text)
                when {
                    MessageOverlay.show(ctx.applicationContext, text) -> null
                    speak -> null // no se pudo mostrar, pero se lee en voz alta
                    else -> "La TV no permite mostrar mensajes: activa el control (paso 1)."
                }
            }
            else -> null
        }
    }

    private inline fun withA11y(
        failMsg: String? = null,
        action: (ControlService) -> Boolean,
    ): String? {
        val svc = ControlService.instance ?: return NO_A11Y
        return if (action(svc)) null else failMsg
    }

    private fun key(ctx: Context, k: String): String? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (k) {
            "volup" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "voldown" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
            "playpause" -> media(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "next" -> media(am, KeyEvent.KEYCODE_MEDIA_NEXT)
            "prev" -> media(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "ff" -> media(am, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            "rew" -> media(am, KeyEvent.KEYCODE_MEDIA_REWIND)
            else -> {
                val svc = ControlService.instance ?: return NO_A11Y
                if (!svc.key(k)) return null // sin foco donde moverse: no es un error para mostrar
            }
        }
        return null
    }

    private fun media(am: AudioManager, code: Int) {
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }
}
