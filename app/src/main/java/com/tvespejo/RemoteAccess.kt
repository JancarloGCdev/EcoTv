package com.tvespejo

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer
import kotlin.concurrent.thread

/**
 * Acceso desde fuera de casa, con Tailscale incluido en la app.
 *
 * Arranca el ayudante en Go (libtvespejo_tsnet.so, carpeta tsnet/ del
 * repositorio) como proceso hijo. El ayudante entra a la red de Tailscale y
 * publica la pagina de la TV en internet con Funnel (https://...ts.net).
 * Nos avisa de su estado con una linea JSON por cambio.
 *
 * Solo corre mientras la TV comparte la pantalla (lo arranca CaptureService),
 * y solo si la persona lo activo en el paso 4.
 */
object RemoteAccess {
    private const val TAG = "TVEspejo"
    private const val BIN = "libtvespejo_tsnet.so"

    /**
     * state: off | waiting | starting | login | enable | running | error
     * authUrl: enlace para iniciar sesion en Tailscale (login)
     * enableUrl: enlace para activar HTTPS y Funnel (enable)
     * url: direccion publica (running)
     */
    data class State(
        val state: String,
        val url: String? = null,
        val authUrl: String? = null,
        val enableUrl: String? = null,
        val msg: String? = null,
    )

    @Volatile var state = State("off")
        private set

    private class Child(val process: Process, val writer: Writer) {
        @Volatile var alive = true
        @Volatile var stopping = false
        @Volatile var wipe = false
    }

    private val lock = Any()
    private var child: Child? = null

    /** Si esta compilacion trae el ayudante (si se compilo sin Go, no). */
    fun available(ctx: Context) = binary(ctx).exists()

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, BIN)
    private fun stateDir(ctx: Context) = File(ctx.filesDir, "tailscale")

    /** Paso 4 -> "Activar". */
    fun enable(ctx: Context) {
        Prefs.setRemote(ctx, true)
        if (Hub.running) start(ctx)
        else state = State("waiting", msg = "Se activará cuando compartas la pantalla (paso 2).")
    }

    /** Paso 4 -> "Desactivar". La sesion de Tailscale se conserva para la proxima vez. */
    fun disable(ctx: Context) {
        Prefs.setRemote(ctx, false)
        stop()
    }

    /** Cerrar la sesion de Tailscale y olvidar todo (para usar otra cuenta). */
    fun logout(ctx: Context) {
        Prefs.setRemote(ctx, false)
        synchronized(lock) {
            val c = child
            if (c != null && c.alive) {
                c.stopping = true
                c.wipe = true
                send(c, "logout")
                killLater(c, 20_000)
            } else {
                stateDir(ctx).deleteRecursively()
            }
            child = null
            state = State("off")
        }
    }

    /** Lo llama CaptureService al empezar a transmitir. */
    fun startIfEnabled(ctx: Context) {
        if (Prefs.remote(ctx)) start(ctx)
    }

    fun start(ctx: Context) = synchronized(lock) {
        if (child?.alive == true) return@synchronized
        val bin = binary(ctx)
        if (!bin.exists()) {
            state = State("error", msg = "Esta versión se compiló sin el acceso remoto (falta Go al compilar).")
            return@synchronized
        }
        val dir = stateDir(ctx).apply { mkdirs() }
        val pb = ProcessBuilder(
            bin.absolutePath,
            "-dir", dir.absolutePath,
            "-hostname", "tv-espejo",
            "-target", "127.0.0.1:$PORT",
        )
        pb.environment().apply {
            put("HOME", ctx.filesDir.absolutePath)
            put("TMPDIR", ctx.cacheDir.absolutePath)
        }
        val p = try {
            pb.start()
        } catch (e: IOException) {
            Log.e(TAG, "No se pudo iniciar el ayudante", e)
            state = State("error", msg = "No se pudo iniciar el acceso remoto: ${e.message}")
            return@synchronized
        }
        val c = Child(p, p.outputStream.bufferedWriter())
        child = c
        state = State("starting", msg = "Iniciando…")
        val wipeDir = dir

        thread(name = "ts-out", isDaemon = true) {
            try {
                p.inputStream.bufferedReader().forEachLine { line -> if (!c.stopping) parse(line) }
            } catch (_: IOException) {}
            val code = try { p.waitFor() } catch (_: InterruptedException) { -1 }
            c.alive = false
            if (c.wipe) wipeDir.deleteRecursively()
            synchronized(lock) {
                if (child === c) {
                    child = null
                    if (!c.stopping && state.state != "error") {
                        state = State("error", msg = "El acceso remoto se detuvo (código $code).")
                    }
                }
            }
        }
        thread(name = "ts-err", isDaemon = true) {
            try {
                p.errorStream.bufferedReader().forEachLine { Log.i(TAG, it) }
            } catch (_: IOException) {}
        }
    }

    /** Detiene el ayudante (al dejar de transmitir o al desactivarlo). */
    fun stop() = synchronized(lock) {
        val c = child ?: run {
            if (state.state != "off") state = State("off")
            return@synchronized
        }
        c.stopping = true
        send(c, "quit")
        killLater(c, 5_000)
        child = null
        state = State("off")
    }

    private fun send(c: Child, cmd: String) {
        try {
            c.writer.write(cmd + "\n")
            c.writer.flush()
        } catch (_: IOException) {}
    }

    private fun killLater(c: Child, ms: Long) {
        thread(isDaemon = true) {
            Thread.sleep(ms)
            if (c.alive) c.process.destroy()
        }
    }

    private fun parse(line: String) {
        val o = try { JSONObject(line) } catch (_: Exception) { return }
        fun s(k: String) = o.optString(k).takeIf { it.isNotEmpty() }
        state = State(
            state = o.optString("state", "starting"),
            url = s("url"),
            authUrl = s("authURL"),
            enableUrl = s("enableURL"),
            msg = s("msg"),
        )
    }
}
