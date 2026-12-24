package com.calco.pantalla

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/** Hace que la TV aparezca en «Duplicar pantalla» del iPhone. */
class Anuncio(ctx: Context, private val aviso: (String) -> Unit) {
    private val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val puestos = ArrayList<NsdManager.RegistrationListener>()

    fun publicar(f: Ficha, puerto: Int) {
        uno(f.nombre, "_airplay._tcp", f.airplay, puerto)
        uno(f.nombreRaop, "_raop._tcp", f.raop, puerto)
    }

    private fun uno(nombre: String, tipo: String, datos: Map<String, String>, puerto: Int) {
        val s = NsdServiceInfo().apply {
            serviceName = nombre; serviceType = tipo; port = puerto
            datos.forEach { (k, v) -> setAttribute(k, v) }
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = aviso("anunciada ${i.serviceName} $tipo")
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) = aviso("no se pudo anunciar $tipo: $e")
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        nsd.registerService(s, NsdManager.PROTOCOL_DNS_SD, l)
        puestos.add(l)
    }

    fun quitar() {
        puestos.forEach { try { nsd.unregisterService(it) } catch (_: Exception) {} }
        puestos.clear()
    }
}
