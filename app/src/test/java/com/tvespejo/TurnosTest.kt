package com.tvespejo

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnosTest {
    @Test fun esperaSegunElMensaje() {
        assertEquals(0, Turnos.pedir("a", 10_000, 1_000))
        assertEquals(9, Turnos.pedir("a", 5_000, 2_500))   // sigue esperando, y no se alarga
        assertEquals(0, Turnos.pedir("b", 5_000, 2_500))   // otro equipo no espera
        assertEquals(0, Turnos.pedir("a", 5_000, 10_200))  // con un segundo de gracia
        assertEquals(5, Turnos.pedir("a", 5_000, 10_300))
        assertEquals(0, Turnos.pedir("a", 5_000, 60_000))
    }
}
