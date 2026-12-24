package com.tvespejo

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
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
            if (i.action == Intent.ACTION_DREAMING_STARTED) { protector = true; return }
            if (i.action == Intent.ACTION_DREAMING_STOPPED) { protector = false; seguir(); return }
            val now = i.action != Intent.ACTION_SCREEN_OFF
            if (now == on) return
            on = now
            Log.i("TVEspejo", if (now) "TV encendida" else "TV apagada")
            StreamServer.current?.tellPower(now)
            P2PAccess.tellPower(now)
        }
    }
    private var registered = false

    // ---- Protector de pantalla: taparía lo que se abra debajo ----

    @Volatile private var protector = false
    private val main = Handler(Looper.getMainLooper())
    private var luego: (() -> Unit)? = null

    /** Quita el protector de pantalla, si está puesto, y después abre lo que se pidió. */
    fun despertar(abrir: () -> Unit) { main.post {
        val s = ControlService.instance
        val puesto = protector || s?.windows?.any { it.root?.packageName?.contains("dream") == true } == true
        if (!puesto || s == null) { abrir(); return@post }
        Log.i("TVEspejo", "Se quita el protector de pantalla para mostrar lo que comparten")
        luego = abrir
        s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        main.postDelayed({ seguir() }, 1_500)
    } }

    private fun seguir() { val f = luego ?: return; luego = null; main.postDelayed({ f() }, 150) }

    @Synchronized
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        on = (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (registered) return
        c.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_DREAMING_STARTED); addAction(Intent.ACTION_DREAMING_STOPPED) })
        registered = true
    }

    @Synchronized
    fun stop(ctx: Context) {
        if (!registered) return
        registered = false
        try { ctx.applicationContext.unregisterReceiver(receiver) } catch (_: Exception) {}
    }
}
