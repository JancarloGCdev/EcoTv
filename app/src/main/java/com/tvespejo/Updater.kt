package com.tvespejo

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Actualiza Calco desde la propia TV, sin Downloader.
 *
 * Una vez al dia pregunta a GitHub cual es la ultima version publicada. Nunca
 * baja ni instala nada por su cuenta: eso empieza cuando alguien pulsa
 * «Actualizar», y Android siempre pide confirmar la instalacion. Solo se acepta
 * una APK de Calco, mas nueva y firmada con la misma clave (ademas, Android
 * rechaza cualquier otra).
 */
object Updater {
    private const val TAG = "TVEspejo"
    private const val REPO = "https://github.com/JancarloGCdev/EcoTv"
    private const val DAY_MS = 24 * 60 * 60_000L
    private const val HOUR_MS = 60 * 60_000L
    private const val MAX_BYTES = 200L * 1024 * 1024

    enum class Step { IDLE, DOWNLOADING, INSTALLING }

    @Volatile var step = Step.IDLE
        private set
    /** Porcentaje descargado. */
    @Volatile var percent = 0
        private set
    /** Por que no se pudo, para mostrarlo en la TV. */
    @Volatile var error: String? = null
        private set
    @Volatile private var checking = false

    private val io = Executors.newSingleThreadExecutor()
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var timer: Runnable? = null

    private fun sp(c: Context) = c.getSharedPreferences("update", Context.MODE_PRIVATE)

    /** Version nueva disponible, o null si la TV ya tiene la ultima. */
    fun available(c: Context): String? = sp(c).getString("latest", null)?.takeIf { newer(it, BuildInfo.version(c)) }

    /** Lo que se manda a los celulares: «v» solo si hay algo que instalar. */
    fun json(c: Context): String = JSONObject().put("t", "update").put("v", available(c) ?: JSONObject.NULL).toString()

    @Synchronized
    fun start(ctx: Context) {
        if (timer != null) return
        val c = ctx.applicationContext
        val r = object : Runnable {
            override fun run() {
                check(c, DAY_MS)
                main.postDelayed(this, HOUR_MS)
            }
        }
        timer = r
        main.postDelayed(r, 60_000) // al encender la TV hay cosas mas urgentes
    }

    @Synchronized
    fun stop() {
        timer?.let { main.removeCallbacks(it) }
        timer = null
    }

    /** Pregunta por la ultima version si la ultima consulta tiene mas de [olderThan]. */
    fun check(ctx: Context, olderThan: Long) {
        val c = ctx.applicationContext
        val since = System.currentTimeMillis() - sp(c).getLong("at", 0)
        if (checking || since in 0 until olderThan) return
        checking = true
        io.execute {
            try {
                val v = latest()
                val before = available(c)
                sp(c).edit().putString("latest", v).putLong("at", System.currentTimeMillis()).apply()
                Log.i(TAG, "Ultima version publicada: $v (esta TV: ${BuildInfo.version(c)})")
                if (available(c) != before) StreamServer.current?.tellUpdate()
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo buscar una version nueva: ${e.message}")
            } finally {
                checking = false
            }
        }
    }

    /** GitHub responde con la direccion de la ultima version: de ahi se lee el numero, sin bajar nada. */
    private fun latest(): String {
        var url = URL("$REPO/releases/latest/download/TV-Espejo.apk")
        repeat(4) {
            val c = url.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.requestMethod = "HEAD"
                c.connectTimeout = 10_000; c.readTimeout = 10_000
                val to = c.getHeaderField("Location")
                versionIn(to)?.let { return it }
                url = moved(url, to) ?: throw IOException("respuesta ${c.responseCode}")
            } finally {
                c.disconnect()
            }
        }
        throw IOException("demasiadas redirecciones")
    }

    /** Si el repositorio cambia de nombre, GitHub manda a la direccion nueva: se sigue solo dentro de github.com. */
    internal fun moved(from: URL, location: String?): URL? =
        location?.let { runCatching { URL(from, it) }.getOrNull() }?.takeIf { it.protocol == "https" && it.host == "github.com" }

    internal fun versionIn(location: String?): String? =
        location?.let { Regex("/releases/download/v(\\d{1,5}(?:\\.\\d{1,5}){1,3})/").find(it)?.groupValues?.get(1) }

    /** Compara por numeros: 0.12.0 es mas nueva que 0.11.10, y 0.11.10 que 0.11.9. */
    internal fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrNull(i) ?: 0) - (y.getOrNull(i) ?: 0)
            if (d != 0) return d > 0
        }
        return false
    }

    // ---------- Permiso «Instalar apps desconocidas» ----------

    fun canInstall(c: Context): Boolean = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    /**
     * Algunas versiones de Android cierran la app al dar el permiso: se anota que
     * se iba a actualizar para seguir al volver.
     */
    fun setWaitingPermission(c: Context, on: Boolean) {
        sp(c).edit().putLong("asked", if (on) System.currentTimeMillis() else 0).commit()
    }

    fun waitingPermission(c: Context): Boolean =
        System.currentTimeMillis() - sp(c).getLong("asked", 0) in 0 until 10 * 60_000L

    // ---------- Descargar e instalar ----------

    fun install(ctx: Context) {
        val c = ctx.applicationContext
        val v = available(c) ?: return
        synchronized(this) {
            if (step != Step.IDLE) return
            step = Step.DOWNLOADING
        }
        percent = 0
        error = null
        io.execute {
            val f = file(c)
            try {
                download("$REPO/releases/download/v$v/TV-Espejo.apk", f)
                verify(c, f)
                step = Step.INSTALLING
                commit(c, f)
            } catch (e: Refused) {
                fail(c, e.message ?: "No se pudo actualizar.")
            } catch (e: Exception) {
                Log.w(TAG, "Actualizacion", e)
                val full = c.cacheDir.usableSpace < 60L * 1024 * 1024
                fail(c, if (full) "Falta espacio en la TV. Borra alguna app y prueba otra vez."
                    else "No se pudo descargar. Revisa el internet de la TV y prueba otra vez.")
            }
        }
    }

    private class Refused(m: String) : Exception(m)

    private fun file(c: Context) = File(c.cacheDir, "calco-nueva.apk")

    private fun fail(c: Context, why: String) {
        Log.w(TAG, "Actualizacion: $why")
        file(c).delete()
        error = why
        step = Step.IDLE
    }

    private fun download(url: String, to: File) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            if (c.responseCode != 200) throw IOException("respuesta ${c.responseCode}")
            val total = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (total > MAX_BYTES) throw IOException("archivo demasiado grande")
            var done = 0L
            c.inputStream.use { input ->
                to.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > MAX_BYTES) throw IOException("archivo demasiado grande")
                        out.write(buf, 0, n)
                        if (total > 0) percent = (done * 100 / total).toInt()
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("descarga incompleta")
        } finally {
            c.disconnect()
        }
    }

    /** La APK debe ser Calco, mas nueva y con la misma firma que la instalada. */
    private fun verify(c: Context, f: File) {
        val pm = c.packageManager
        val new = pm.getPackageArchiveInfo(f.path, signatureFlag()) ?: throw Refused("El archivo descargado está dañado. Prueba otra vez.")
        if (new.packageName != c.packageName) throw Refused("El archivo descargado no es Calco. No se instaló.")
        val mine = pm.getPackageInfo(c.packageName, signatureFlag())
        if (code(new) <= code(mine)) throw Refused("Esta TV ya tiene la última versión.")
        // Si Android no deja leer la firma del archivo, la comprueba el mismo al instalar.
        val sig = signatures(new)
        if (sig.isNotEmpty() && sig != signatures(mine)) throw Refused("La versión nueva no tiene la firma de Calco. No se instaló.")
    }

    @Suppress("DEPRECATION")
    private fun signatureFlag() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signatures(p: PackageInfo): Set<String> =
        (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures)
            .orEmpty().map { it.toCharsString() }.toSet()

    @Suppress("DEPRECATION")
    private fun code(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    private fun commit(c: Context, f: File) {
        val pi = c.packageManager.packageInstaller
        for (s in pi.mySessions) try { pi.abandonSession(s.sessionId) } catch (_: Exception) {}
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        params.setSize(f.length())
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("calco", 0, f.length()).use { out ->
                f.inputStream().use { it.copyTo(out, 64 * 1024) }
                s.fsync(out)
            }
            // Mutable: Android agrega aqui el resultado. El destino es explicito.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val back = PendingIntent.getBroadcast(c, id, Intent(c, UpdateReceiver::class.java), flags)
            sp(c).edit().putBoolean("reopen", true).commit()
            s.commit(back.intentSender)
        }
        f.delete()
    }

    /** Respuesta de Android a la instalacion. */
    internal fun onStatus(c: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                try {
                    c.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    Log.w(TAG, "Instalador", e)
                    ended(c, "Esta TV no pudo abrir el instalador. Actualiza con Downloader.")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> { step = Step.IDLE }
            else -> {
                Log.w(TAG, "Instalacion: $st ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                ended(c, when (st) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "No se instaló: la actualización se canceló."
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "La TV bloqueó la instalación."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Falta espacio en la TV. Borra alguna app y prueba otra vez."
                    PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        "Esta TV no acepta la versión nueva. Actualiza con Downloader."
                    else -> "No se pudo instalar. Prueba otra vez."
                })
            }
        }
    }

    private fun ended(c: Context, why: String) {
        sp(c).edit().remove("reopen").apply()
        fail(c, why)
    }

    /**
     * Calco volvio a la pantalla mientras se esperaba la confirmacion. Si se salio
     * del aviso de Android con Atras, algunas TVs no avisan: se deja reintentar.
     */
    fun backFromInstaller() {
        if (step != Step.INSTALLING) return
        main.postDelayed({ if (step == Step.INSTALLING) step = Step.IDLE }, 20_000)
    }

    /** Recien actualizada: si se pidio desde Calco, se vuelve a abrir. */
    fun afterReplace(c: Context) {
        file(c).delete()
        val reopen = sp(c).getBoolean("reopen", false)
        sp(c).edit().remove("reopen").putBoolean("done", reopen).commit()
        if (reopen) open(c)
    }

    /** true una sola vez, la primera que se abre Calco tras actualizarse. */
    fun justUpdated(c: Context): Boolean {
        val d = sp(c).getBoolean("done", false)
        if (d) sp(c).edit().remove("done").apply()
        return d
    }

    /** Abre Calco en la TV; con [begin], como si se hubiera pulsado «Actualizar». */
    fun open(c: Context, begin: Boolean = false) {
        try {
            c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("update", begin))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir Calco", e)
        }
    }
}

/** Recibe de Android el resultado de instalar la version nueva. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.onStatus(context.applicationContext, intent)
}

object BuildInfo {
    @Volatile private var cached: String? = null
    fun version(c: Context): String = cached
        ?: (c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0").also { cached = it }
}
