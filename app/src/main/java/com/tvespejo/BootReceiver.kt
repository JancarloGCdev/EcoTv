package com.tvespejo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Al encender la TV deja listo el servidor. El servicio de accesibilidad
 * (ControlService) tambien lo intenta al conectarse; el que llegue segundo no
 * hace nada porque Hub ya esta corriendo.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Prefs.autoStart(context)) return
        val app = context.applicationContext
        val pending = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            Hub.start(app)
            pending.finish()
        }, 3_000)
    }
}
