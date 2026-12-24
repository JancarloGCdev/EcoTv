package com.tvespejo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun comparaPorNumeros() {
        assertTrue(Updater.newer("0.12.0", "0.11.10"))
        assertTrue(Updater.newer("0.11.10", "0.11.9"))
        assertTrue(Updater.newer("1.0", "0.99.99"))
        assertTrue(Updater.newer("0.12.0.1", "0.12.0"))
        assertFalse(Updater.newer("0.12.0", "0.12.0"))
        assertFalse(Updater.newer("0.12", "0.12.0"))
        assertFalse(Updater.newer("0.11.9", "0.11.10"))
    }

    @Test fun sigueElCambioDeNombreDelRepositorio() {
        val u = java.net.URL("https://github.com/JancarloGCdev/EcoTv/releases/latest/download/TV-Espejo.apk")
        assertEquals("https://github.com/JancarloGCdev/Otro/x.apk", Updater.moved(u, "https://github.com/JancarloGCdev/Otro/x.apk").toString())
        assertEquals("https://github.com/JancarloGCdev/Otro/x.apk", Updater.moved(u, "/JancarloGCdev/Otro/x.apk").toString())
        assertNull(Updater.moved(u, null))
        assertNull(Updater.moved(u, "http://github.com/x.apk"))
        assertNull(Updater.moved(u, "https://github.com.otro.net/x.apk"))
    }

    @Test fun leeLaVersionDelEnlace() {
        assertEquals("0.12.0", Updater.versionIn("https://github.com/JancarloGCdev/EcoTv/releases/download/v0.12.0/TV-Espejo.apk"))
        assertNull(Updater.versionIn(null))
        assertNull(Updater.versionIn("https://github.com/JancarloGCdev/EcoTv/releases"))
        assertNull(Updater.versionIn("https://github.com/x/releases/download/v1.0/../../otra/TV-Espejo.apk".replace("v1.0", "vx")))
    }
}
