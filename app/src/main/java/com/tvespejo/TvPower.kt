package com.tvespejo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log

/**
 * Sabe si la TV está encendida o en reposo y lo cuenta al momento a los
 * celulares: a los conectados por su canal, y a los demás por el servidor de
 * encuentro. Al apagarse, muchas TVs cortan el wifi a los pocos segundos; por
 * eso se avisa enseguida y no se espera a que pregunten.
 */
object TvPower {
    @Volatile var on = true
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val now = i.action != Intent.ACTION_SCREEN_OFF
            if (now == on) return
            on = now
            Log.i("TVEspejo", if (now) "TV encendida" else "TV apagada")
            StreamServer.current?.tellPower(now)
            P2PAccess.tellPower(now)
        }
    }
    private var registered = false

    @Synchronized
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        on = (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (registered) return
        c.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
        registered = true
    }

    @Synchronized
    fun stop(ctx: Context) {
        if (!registered) return
        registered = false
        try { ctx.applicationContext.unregisterReceiver(receiver) } catch (_: Exception) {}
    }
}
