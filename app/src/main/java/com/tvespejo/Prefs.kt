package com.tvespejo

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

const val PORT = 8080

object Prefs {
    private const val FILE = "tvespejo"

    /**
     * Pagina publica para entrar con ID y contrasena desde cualquier lugar
     * (GitHub Pages del repositorio). Si haces un fork, cambia esta direccion.
     */
    const val P2P_PAGE = "https://jancarlogcdev.github.io/TVMirrorToIphone/"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun pin(ctx: Context): String = sp(ctx).getString("pin", null) ?: newPin(ctx)

    fun newPin(ctx: Context): String {
        val p = (SecureRandom().nextInt(900_000) + 100_000).toString()
        sp(ctx).edit().putString("pin", p).apply()
        return p
    }

    fun autoStart(ctx: Context): Boolean = sp(ctx).getBoolean("autostart", true)

    fun setAutoStart(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("autostart", on).apply()
    }

    /** ID de la TV para entrar desde cualquier lugar (9 cifras, fijo). */
    @Synchronized
    fun p2pId(ctx: Context): String {
        sp(ctx).getString("p2pid", null)?.let { return it }
        val id = (SecureRandom().nextInt(900_000_000) + 100_000_000).toString()
        sp(ctx).edit().putString("p2pid", id).commit()
        return id
    }

    /** "123 456 789" */
    fun formatId(id: String) = id.chunked(3).joinToString(" ")

    /** Acceso desde fuera de casa (Tailscale integrado) activado en el paso 4. */
    fun remote(ctx: Context): Boolean = sp(ctx).getBoolean("remote", false)

    fun setRemote(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean("remote", on).apply()
    }
}

/** Direcciones IPv4 de la TV (red local, cable o Tailscale). */
fun localIps(): List<String> = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .map { it.hostAddress ?: "" }
        .filter { it.isNotEmpty() }
} catch (e: Exception) {
    emptyList()
}

/** Tailscale usa direcciones 100.64.0.0/10. */
fun isTailscaleIp(ip: String): Boolean {
    val p = ip.split('.')
    if (p.size != 4 || p[0] != "100") return false
    val second = p[1].toIntOrNull() ?: return false
    return second in 64..127
}

const val TAILSCALE_PKG = "com.tailscale.ipn"
