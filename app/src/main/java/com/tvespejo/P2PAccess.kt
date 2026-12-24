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
 * Solo corre mientras el paso 2 esta activo. Se entra con la contrasena del
 * perfil, con el codigo QR de la pantalla (una sola vez) o, si ya entro con el
 * QR, con la llave propia de ese equipo. Ver tsnet/llaves.go.
 */
object P2PAccess {
    private const val TAG = "TVEspejo"
    private const val BIN = "libtvespejo_tsnet.so"

    /** state: off | starting | online | error */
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
            put("TVESPEJO_P2P_KEY", Auth.p2pKey(c) ?: "")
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
        qr = null
        state = State("starting")
        mandarLlaves(c)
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

    /** Cambio la contrasena, se borro el perfil o se agrego o quito un equipo: valen otras llaves. */
    fun llavesCambiaron(ctx: Context): Unit = synchronized(lock) { mandarLlaves(ctx.applicationContext) }

    private fun mandarLlaves(c: Context) {
        escribir("clave " + (Auth.p2pKey(c) ?: "-"))
        escribir("equipos " + Auth.llavesDeEquipos(c).joinToString(",").ifEmpty { "-" })
    }

    private fun escribir(linea: String) {
        val c = child ?: return
        try {
            c.writer.write(linea + "\n")
            c.writer.flush()
        } catch (_: IOException) {}
    }

    // ---------------- Codigo QR ----------------
    // Un secreto al azar que solo esta en la pantalla: sirve una vez y se cambia
    // cada 2 minutos (el anterior aguanta otros 2, por si lo estaban escaneando).

    private const val QR_NUEVO_MS = 120_000L
    private var qr: String? = null
    private var qrAt = 0L

    /** El enlace del QR, o null si todavia no hay conexion con el servidor de encuentro. */
    fun qrLink(ctx: Context): String? = synchronized(lock) {
        if (child?.alive != true || state.state != "online") return@synchronized null
        val now = android.os.SystemClock.elapsedRealtime()
        if (qr == null || now - qrAt > QR_NUEVO_MS) {
            val s = android.util.Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) },
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            escribir("qr ${sha256Hex("calco-qr:$s")} ${QR_NUEVO_MS * 2 / 1000}")
            qr = s; qrAt = now
        }
        // Lo que va tras «#» no lo recibe ningun servidor: se queda en el celular.
        Prefs.P2P_PAGE + "entrar#id=" + Prefs.p2pId(ctx) + "&q=" + qr
    }

    /** La pantalla ya no lo muestra: a quien lo acaba de escanear le queda 1 minuto. */
    fun qrFin(): Unit = synchronized(lock) { if (qr != null) { qr = null; escribir("qr fin 60") } }

    fun sha256Hex(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Cada entrada con el QR da un solo token, aunque la conexion siga abierta. */
    private val conToken = LinkedHashSet<String>()
    fun primerToken(visita: String): Boolean = synchronized(lock) {
        if (visita.isEmpty() || !conToken.add(visita)) return@synchronized false
        if (conToken.size > 200) conToken.remove(conToken.first())
        true
    }

    fun stop(): Unit = synchronized(lock) { stopLocked() }

    /** La TV se apagó o se encendió: el ayudante lo publica en el servidor de encuentro. */
    fun tellPower(on: Boolean): Unit = synchronized(lock) { escribir(if (on) "screen on" else "screen off") }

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
        qr = null
        state = State("off")
    }

    private fun parse(line: String) {
        val o = try { JSONObject(line) } catch (_: Exception) { return }
        if (o.optString("event") == "locked") {
            app?.let { Auth.alertTv(it, o.optLong("secs") * 1000) }
            return
        }
        if (o.optString("event") == "qr") { synchronized(lock) { qr = null }; return } // ya se uso: sale otro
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
