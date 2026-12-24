package com.tvespejo

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log

/**
 * Mantiene encendidos el servidor web y el control remoto ("compartir" del
 * paso 2) sin capturar la pantalla.
 *
 * La captura (y con ella el icono de Android que avisa que se esta grabando
 * la pantalla) solo se activa mientras un celular esta mirando el video, y se
 * apaga sola poco despues de que se va el ultimo. Asi el icono no estorba al
 * ver series o peliculas.
 *
 * Eso solo sirve si la app tiene el permiso PROJECT_MEDIA (lo da
 * INSTALAR-EN-TV.bat con adb): entonces Android concede la captura sin
 * preguntar. Si se instalo sin adb (por ejemplo con Downloader), cada captura
 * nueva muestra un aviso en la TV que alguien tiene que aceptar; en ese caso
 * se pide al iniciar (paso 2) y la captura queda activa.
 */
object Hub {

    private const val TAG = "TVEspejo"
    /** Tiempo sin nadie mirando antes de soltar la captura. */
    private const val IDLE_MS = 15_000L
    /** Si el permiso no llega en este tiempo, se puede volver a pedir. */
    private const val REQUEST_TIMEOUT_MS = 15_000L

    private val handler = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var server: StreamServer? = null
    private var streamer: ScreenStreamer? = null
    private var requestedAt = 0L

    /** El servidor esta encendido (paso 2 activo). */
    @Volatile
    var running = false
        private set

    private val stopCapture = Runnable {
        val c = app
        // Sin el permiso automatico no se suelta: volver a capturar pediria aceptar en la TV.
        if (streamer?.hasClients() != true && c != null && captureAutoAllowed(c)) {
            Log.i(TAG, "Nadie mirando: se suelta la captura")
            app?.let { it.stopService(Intent(it, CaptureService::class.java)) }
        }
    }

    @Synchronized
    fun start(ctx: Context) {
        if (running) return
        val c = ctx.applicationContext
        app = c
        try {
            val s = ScreenStreamer(c) { needed -> handler.post { onDemand(needed) } }
            streamer = s
            server = StreamServer(c, PORT, s).also { it.start(0, false) }
            running = true
            Log.i(TAG, "Listo en el puerto $PORT: ${localIps()} (captura sin preguntar: ${captureAutoAllowed(c)})")
            // Instalada sin adb: se pide la captura ahora, que hay alguien frente a la TV.
            if (!captureAutoAllowed(c)) handler.post { onDemand(true) }
            // Tailscale ya no se ofrece en la app: si quedo activado de una version anterior, se apaga.
            if (Prefs.remote(c)) RemoteAccess.disable(c)
            TvPower.start(c)
            P2PAccess.startIfReady(c)
            // Motor de voz listo de antemano para leer los mensajes sin demora.
            Speaker.warmUp(c)
            // Mensajes programados: se revisan cada pocos segundos mientras la TV esta encendida.
            Schedules.start(c)
            // La TV aparece en «Duplicar pantalla» del iPhone.
            Iphone.start(c)
            // Una vez al dia mira si hay una version nueva de Calco.
            Updater.start(c)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo iniciar el servidor", e)
            stop(c)
        }
    }

    @Synchronized
    fun stop(ctx: Context) {
        val c = ctx.applicationContext
        running = false
        handler.removeCallbacks(stopCapture)
        RemoteAccess.stop()
        P2PAccess.stop()
        Iphone.stop()
        TvPower.stop(c)
        Updater.stop()
        try { server?.stop() } catch (_: Exception) {}
        try { streamer?.release() } catch (_: Exception) {}
        server = null
        streamer = null
        c.stopService(Intent(c, CaptureService::class.java))
    }

    /** Hay un celular mirando la imagen. */
    fun watching(): Boolean = streamer?.hasClients() == true

    /** Android da la captura sin mostrar el aviso (PROJECT_MEDIA concedido con adb). */
    fun captureAutoAllowed(c: Context): Boolean = try {
        val ops = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29)
            ops.unsafeCheckOpNoThrow("android:project_media", Process.myUid(), c.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow("android:project_media", Process.myUid(), c.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    /** Lo llama CaptureService cuando ya tiene permiso de captura. */
    fun attach(projection: android.media.projection.MediaProjection): Boolean {
        requestedAt = 0
        val s = streamer ?: return false
        s.attach(projection)
        // Si el celular se fue mientras llegaba el permiso, se suelta pronto.
        onDemand(s.hasClients())
        return true
    }

    /** Lo llama CaptureService al terminar la captura. */
    fun detach() {
        streamer?.detach()
    }

    private fun onDemand(needed: Boolean) {
        handler.removeCallbacks(stopCapture)
        if (!needed) {
            handler.postDelayed(stopCapture, IDLE_MS)
            return
        }
        if (CaptureService.capturing) return
        val now = System.currentTimeMillis()
        if (now - requestedAt < REQUEST_TIMEOUT_MS) return
        val c = app ?: return
        requestedAt = now
        Log.i(TAG, "Alguien quiere mirar: se pide la captura")
        streamer?.setStarting(true)
        ProjectionRequestActivity.launch(c)
        // Si el permiso no llega (rechazado), se avisa al celular.
        handler.postDelayed({
            if (!CaptureService.capturing) streamer?.setStarting(false)
        }, REQUEST_TIMEOUT_MS)
    }
}
