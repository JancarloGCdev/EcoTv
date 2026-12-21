package com.tvespejo

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/** Lo que el streamer necesita de cada celular conectado. */
interface FrameSink {
    val wantsJpeg: Boolean
    /** Pantalla grande (computador): pide la imagen a 1920 en vez de 1280. */
    val wantsHd: Boolean
    /** Pidio el sonido (boton de altavoz en el iPhone). */
    val wantsAudio: Boolean
    fun offerFrame(type: Int, packet: ByteArray)
    fun offerAudio(packet: ByteArray)
    fun sendText(text: String)
    fun resetForNewStream()
}

/**
 * Duplica la pantalla de la TV en una pantalla virtual y reparte los cuadros
 * a los celulares conectados. Solo captura mientras haya alguien mirando:
 * avisa con onDemand(true) cuando hace falta la captura y con onDemand(false)
 * cuando ya no queda nadie (Hub decide cuando pedirla o soltarla).
 *
 * Cada captura trae una sola pantalla virtual: en Android 14 un permiso de
 * captura sirve para una sola pantalla virtual; para cambiar de modo solo se
 * le cambia la superficie de destino.
 */
class ScreenStreamer(ctx: Context, private val onDemand: (Boolean) -> Unit) {

    private val app = ctx.applicationContext
    private val lock = Any()
    private var projection: MediaProjection? = null
    private var audio: AudioCapture? = null
    private val clients = CopyOnWriteArrayList<FrameSink>()
    private val realW: Int
    private val realH: Int
    private val dpi: Int
    private var display: VirtualDisplay? = null
    /** Se pidio la captura y todavia no llega. */
    private var starting = false
    private var encoder: H264Encoder? = null
    private var jpeg: JpegGrabber? = null

    @Volatile var mode: String? = null
        private set
    /** H.264 a resolucion completa (1920) porque alguien mira en una pantalla grande. */
    @Volatile var hd = false
        private set
    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set

    init {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        realW = metrics.widthPixels
        realH = metrics.heightPixels
        dpi = metrics.densityDpi
    }

    fun hasClients(): Boolean = clients.isNotEmpty()

    /** Llega la captura: se crea la pantalla virtual y arranca el modo pedido. */
    fun attach(projection: MediaProjection) = synchronized(lock) {
        detachLocked(notify = false)
        starting = false
        this.projection = projection
        display = projection.createVirtualDisplay(
            "TVEspejo", realW, realH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null
        )
        if (!reconfigure()) broadcastHello()
        updateAudio()
    }

    /** Un celular encendio o apago el sonido. */
    fun audioChanged() = synchronized(lock) { updateAudio() }

    private fun audioAllowed() =
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** El sonido se captura solo si hay captura de pantalla y alguien lo pidio. */
    private fun updateAudio() {
        val proj = projection
        val want = proj != null && clients.any { it.wantsAudio }
        if (!want) {
            audio?.release(); audio = null
            return
        }
        if (audio != null) return
        val problem = if (android.os.Build.VERSION.SDK_INT < 29) {
            "Esta TV no permite capturar el sonido (necesita Android 10 o mayor)."
        } else if (!audioAllowed()) {
            "La TV no tiene permiso para el sonido. Abre TV Espejo en la TV y toca Iniciar (paso 2)."
        } else try {
            audio = AudioCapture(proj!!) { pts, pcm ->
                val p = packet(TYPE_AUDIO, pts, pcm)
                for (c in clients) if (c.wantsAudio) c.offerAudio(p)
            }
            null
        } catch (e: Exception) {
            Log.e("TVEspejo", "No se pudo capturar el sonido", e)
            "Esta TV no dejó capturar el sonido."
        }
        if (problem != null) {
            val msg = JSONObject().put("t", "audio").put("ok", false).put("msg", problem).toString()
            for (c in clients) if (c.wantsAudio) c.sendText(msg)
        }
    }

    /** Se fue la captura (por inactividad o porque Android la corto). */
    fun detach() = synchronized(lock) { detachLocked(notify = true) }

    private fun detachLocked(notify: Boolean) {
        val had = display != null
        audio?.release(); audio = null
        projection = null
        stopPipeline()
        display?.release()
        display = null
        mode = null
        if (had && notify) broadcastHello()
    }

    fun setStarting(on: Boolean) = synchronized(lock) {
        if (starting == on) return@synchronized
        starting = on
        if (display == null) broadcastHello()
    }

    private fun broadcastHello() {
        val h = hello()
        for (c in clients) {
            c.resetForNewStream()
            c.sendText(h)
        }
    }

    fun addClient(c: FrameSink) = synchronized(lock) {
        clients.add(c)
        if (!reconfigure()) {
            // El modo no cambio: solo hay que ponerlo al dia.
            c.resetForNewStream()
            c.sendText(hello())
            when (mode) {
                MODE_H264 -> encoder?.requestKeyFrame()
                MODE_JPEG -> jpeg?.lastJpeg?.let { c.offerFrame(TYPE_JPEG, packet(TYPE_JPEG, 0, it)) }
            }
        }
        updateAudio()
    }

    fun removeClient(c: FrameSink) = synchronized(lock) {
        if (clients.remove(c)) {
            reconfigure()
            updateAudio()
        }
    }

    fun requestKeyFrame() {
        encoder?.requestKeyFrame()
    }

    /** Elige el modo segun los clientes. Devuelve true si cambio. */
    private fun reconfigure(): Boolean {
        val wanted = when {
            clients.isEmpty() -> null
            clients.any { it.wantsJpeg } -> MODE_JPEG
            else -> MODE_H264
        }
        // Avisa si hace falta capturar (o si ya no queda nadie mirando).
        onDemand(wanted != null)
        if (wanted != null && display == null) starting = true
        val d = display ?: return false
        val wantedHd = wanted == MODE_H264 && clients.any { it.wantsHd }
        if (wanted == mode && wantedHd == hd) return false
        stopPipeline()
        mode = wanted
        hd = wantedHd
        try {
            when (wanted) {
                MODE_H264 -> {
                    // 720p para el celular; 1080p (con el doble de datos) para un computador.
                    val (w, h) = if (wantedHd) scaled(1920, 8) else scaled(1280, 16)
                    val enc = H264Encoder(w, h, if (wantedHd) 8_000_000 else 4_000_000) { key, pts, data ->
                        val type = if (key) TYPE_KEY else TYPE_DELTA
                        val p = packet(type, pts, data)
                        for (c in clients) c.offerFrame(type, p)
                    }
                    encoder = enc
                    width = w; height = h
                    d.resize(w, h, dpi)
                    d.surface = enc.surface
                }
                MODE_JPEG -> {
                    val (w, h) = scaled(960, 2)
                    val g = JpegGrabber(w, h) { jpg ->
                        val p = packet(TYPE_JPEG, 0, jpg)
                        for (c in clients) c.offerFrame(TYPE_JPEG, p)
                    }
                    jpeg = g
                    width = w; height = h
                    d.resize(w, h, dpi)
                    d.surface = g.surface
                }
            }
        } catch (e: Exception) {
            Log.e("TVEspejo", "No se pudo iniciar el modo $wanted", e)
            stopPipeline()
            mode = null
        }
        broadcastHello()
        return true
    }

    private fun stopPipeline() {
        display?.surface = null
        encoder?.release(); encoder = null
        jpeg?.release(); jpeg = null
    }

    private fun scaled(maxSide: Int, align: Int): Pair<Int, Int> {
        val s = minOf(1.0, maxSide.toDouble() / maxOf(realW, realH))
        fun al(v: Double) = maxOf(align, (v.toInt() / align) * align)
        return al(realW * s) to al(realH * s)
    }

    fun hello(): String = JSONObject()
        .put("t", "hello")
        // "starting": la TV esta activando la captura porque alguien entro.
        .put("mode", mode ?: if (starting || display != null) "starting" else "none")
        .put("hd", hd)
        .put("w", width)
        .put("h", height)
        .put("control", ControlService.instance != null)
        .put("audioRate", AudioCapture.OUT_RATE)
        .toString()

    fun release() = synchronized(lock) {
        clients.clear()
        detachLocked(notify = false)
    }

    companion object {
        const val MODE_H264 = "h264"
        const val MODE_JPEG = "jpeg"
        const val TYPE_KEY = 1
        const val TYPE_DELTA = 2
        const val TYPE_JPEG = 3
        /** PCM 16 bits estereo a AudioCapture.OUT_RATE. */
        const val TYPE_AUDIO = 4

        /** [tipo:1][marca de tiempo en us:8][datos] */
        fun packet(type: Int, ptsUs: Long, data: ByteArray): ByteArray =
            ByteBuffer.allocate(9 + data.size).put(type.toByte()).putLong(ptsUs).put(data).array()
    }
}
