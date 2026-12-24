package com.tvespejo

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Acceso desde cualquier lugar con ID y contrasena, sin cuentas (como RustDesk).
 *
 * Arranca el ayudante en Go en modo "p2p" (tsnet/p2p.go): espera en un
 * servidor publico de encuentro a que un celular lo llame desde la pagina
 * publicada en Netlify ([Prefs.P2P_PAGE]) y se conecta directo con WebRTC.
 *
 * Solo corre mientras el paso 2 esta activo y hay perfil: la contrasena del
 * perfil es la que protege la conexion.
 */
object P2PAccess {
    private const val TAG = "TVEspejo"
    private const val BIN = "libtvespejo_tsnet.so"

    /** state: off | noprofile | starting | online | error */
    data class State(
        val state: String,
        val key: String? = null,
        val peers: Int = 0,
        val msg: String? = null,
    )

    @Volatile var state = State("off")
        private set

    /** Secreto que solo conocen el ayudante y el servidor de la TV (cambia en cada arranque). */
    private val secret: String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    fun secretOk(s: String?): Boolean =
        s != null && MessageDigest.isEqual(s.toByteArray(), secret.toByteArray())

    private class Child(val process: Process, val writer: Writer) {
        @Volatile var alive = true
        @Volatile var stopping = false
    }

    private val lock = Any()
    private var child: Child? = null
    private val handler = Handler(Looper.getMainLooper())
    private var app: Context? = null

    private fun binary(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, BIN)

    /** Lo llama Hub al encender el paso 2. */
    fun startIfReady(ctx: Context): Unit = synchronized(lock) {
        val c = ctx.applicationContext
        app = c
        if (!Hub.running) { stopLocked(); return@synchronized }
        val key = Auth.p2pKey(c)
        if (key == null) {
            stopLocked()
            state = State("noprofile")
            return@synchronized
        }
        if (child?.alive == true) return@synchronized
        val bin = binary(c)
        if (!bin.exists()) {
            state = State("error", msg = "Esta versión se compiló sin el acceso remoto (falta Go al compilar).")
            return@synchronized
        }
        val dir = File(c.filesDir, "p2p").apply { mkdirs() }
        val pb = ProcessBuilder(
            bin.absolutePath, "p2p",
            "-dir", dir.absolutePath,
            "-id", Prefs.p2pId(c),
            "-target", "127.0.0.1:$PORT",
        )
        pb.environment().apply {
            put("HOME", c.filesDir.absolutePath)
            put("TMPDIR", c.cacheDir.absolutePath)
            // Por variables de entorno y no por argumentos: asi no aparecen en la lista de procesos.
            put("TVESPEJO_P2P_KEY", key)
            put("TVESPEJO_BRIDGE", secret)
        }
        val p = try {
            pb.start()
        } catch (e: IOException) {
            Log.e(TAG, "No se pudo iniciar el acceso con ID", e)
            state = State("error", msg = "No se pudo iniciar: ${e.message}")
            return@synchronized
        }
        val ch = Child(p, p.outputStream.bufferedWriter())
        child = ch
        state = State("starting")
        if (!TvPower.on) tellPower(false)
        thread(name = "p2p-out", isDaemon = true) {
            try {
                p.inputStream.bufferedReader().forEachLine { if (!ch.stopping) parse(it) }
            } catch (_: IOException) {}
            val code = try { p.waitFor() } catch (_: InterruptedException) { -1 }
            ch.alive = false
            synchronized(lock) {
                if (child === ch) {
                    child = null
                    if (!ch.stopping) {
                        state = State("error", msg = "Se detuvo (código $code). Reintentando…")
                        // Si se cae solo, se vuelve a intentar.
                        handler.postDelayed({ app?.let { startIfReady(it) } }, 10_000)
                    }
                }
            }
        }
        thread(name = "p2p-err", isDaemon = true) {
            try {
                p.errorStream.bufferedReader().forEachLine { Log.i(TAG, it) }
            } catch (_: IOException) {}
        }
    }

    /** El perfil cambio (nueva contrasena = nueva clave) o se borro. */
    fun onAccountChanged(ctx: Context) {
        synchronized(lock) { stopLocked() }
        startIfReady(ctx)
    }

    fun stop(): Unit = synchronized(lock) { stopLocked() }

    /** La TV se apagó o se encendió: el ayudante lo publica en el servidor de encuentro. */
    fun tellPower(on: Boolean): Unit = synchronized(lock) {
        val c = child ?: return@synchronized
        try {
            c.writer.write(if (on) "screen on\n" else "screen off\n")
            c.writer.flush()
        } catch (_: IOException) {}
    }

    private fun stopLocked() {
        val c = child
        if (c != null) {
            c.stopping = true
            try {
                c.writer.write("quit\n")
                c.writer.flush()
            } catch (_: IOException) {}
            thread(isDaemon = true) {
                Thread.sleep(3_000)
                if (c.alive) c.process.destroy()
            }
            child = null
        }
        state = State("off")
    }

    private fun parse(line: String) {
        val o = try { JSONObject(line) } catch (_: Exception) { return }
        if (o.optString("event") == "locked") {
            app?.let { Auth.alertTv(it, o.optLong("secs") * 1000) }
            return
        }
        state = State(
            state = o.optString("state", "starting"),
            key = o.optString("key").takeIf { it.isNotEmpty() },
            peers = o.optInt("peers"),
            msg = o.optString("msg").takeIf { it.isNotEmpty() },
        )
    }

    /** Enlace para abrir desde el celular (con el ID y la clave publica de la TV). */
    fun link(ctx: Context): String {
        val k = state.key
        return Prefs.P2P_PAGE + "#id=" + Prefs.p2pId(ctx) + (if (k != null) "&k=$k" else "")
    }
}
