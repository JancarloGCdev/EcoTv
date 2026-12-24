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
        val app = context.applicationContext
        // Recien actualizada: Android cerro Calco para cambiarla y hay que dejarla como estaba.
        val replaced = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        val auto = Prefs.autoStart(app)
        if (!auto && !replaced) return
        val pending = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            if (auto) Hub.start(app)
            if (replaced) Updater.afterReplace(app)
            pending.finish()
        }, 3_000)
    }
}
