package com.tvespejo

import android.os.SystemClock

/**
 * Contra el exceso de mensajes: después de mandar uno, ese equipo espera lo que
 * se tarda en leerlo (o en oírlo). La página ya bloquea el botón; aquí se exige
 * igual, por si alguien se salta la página. Los demás equipos no esperan.
 */
object Turnos {
    private val hasta = HashMap<String, Long>()

    /** 0 si ya puede mandar (y se aparta el turno), o los segundos que faltan. */
    @Synchronized fun pedir(equipo: String, ms: Long, ahora: Long = SystemClock.elapsedRealtime()): Int {
        hasta.values.removeAll { it <= ahora }
        val falta = (hasta[equipo] ?: 0L) - ahora
        // Un segundo de gracia: lo que tarda en llegar por la red varía.
        if (falta > 1_000) return ((falta + 999) / 1_000).toInt()
        hasta[equipo] = ahora + ms
        return 0
    }
}
