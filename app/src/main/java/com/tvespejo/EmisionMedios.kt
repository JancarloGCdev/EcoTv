package com.tvespejo

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private const val TAG = "TVEspejo"

/**
 * Una foto o un video que está en el celular. La TV pide bloques a medida que
 * los necesita (con unos cuantos de adelanto) y los guarda solo en memoria: así
 * un video largo empieza enseguida, se puede adelantar y no ocupa la TV.
 *
 * Cada mensaje: [id, 4 bytes][bloque, 4][posición en el bloque, 4][datos]
 */
class Fuente(
    val id: Int,
    private val tam: Long,
    private val pedir: (Int) -> Unit,
    private val olvidar: () -> Unit,
    private val esperaMs: Long = 25_000,
) : MediaDataSource() {
    private class Parcial(val d: ByteArray) { var n = 0 }

    private val llave = Object()
    private val listos = LinkedHashMap<Int, ByteArray>(64, 0.75f, true)
    private val enCamino = HashMap<Int, Parcial>()
    private val ultimo = ((tam - 1) / BLOQUE).toInt()
    private var cerrada = false

    /** Desde cuándo alguien espera un bloque (0 = nadie): para mostrar «Cargando…». */
    @Volatile var esperandoDesde = 0L; private set

    override fun getSize() = tam

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= tam) return -1
        if (size <= 0) return 0
        val b = (position / BLOQUE).toInt()
        synchronized(llave) {
            if (cerrada) return -1
            if (b !in listos && b !in enCamino) {
                // Saltó a otra parte: lo que venía en camino ya no urge.
                if (enCamino.isNotEmpty()) { enCamino.clear(); olvidar() }
            }
            for (k in b..minOf(b + ADELANTO, ultimo)) if (k !in listos && k !in enCamino) {
                enCamino[k] = Parcial(ByteArray(minOf(BLOQUE.toLong(), tam - k.toLong() * BLOQUE).toInt()))
                pedir(k)
            }
            val limite = System.nanoTime() + esperaMs * 1_000_000
            while (b !in listos) {
                if (cerrada) return -1
                val falta = (limite - System.nanoTime()) / 1_000_000
                if (falta <= 0) throw IOException("El celular no mandó el video a tiempo")
                if (esperandoDesde == 0L) esperandoDesde = System.currentTimeMillis()
                llave.wait(falta)
            }
            esperandoDesde = 0
            val d = listos[b]!!
            val de = (position % BLOQUE).toInt()
            val n = minOf(size, d.size - de)
            System.arraycopy(d, de, buffer, offset, n)
            return n
        }
    }

    /** Llegó un trozo. Se acepta solo el que sigue: los repetidos o viejos se ignoran. */
    fun llego(m: ByteArray) {
        if (m.size <= CABEZA) return
        val h = ByteBuffer.wrap(m)
        if (h.int != id) return
        val b = h.int
        val de = h.int
        synchronized(llave) {
            val p = enCamino[b] ?: return
            val n = m.size - CABEZA
            if (de != p.n || n > p.d.size - de) return
            System.arraycopy(m, CABEZA, p.d, de, n)
            p.n += n
            if (p.n < p.d.size) return
            enCamino.remove(b)
            listos[b] = p.d
            val i = listos.entries.iterator()
            while (listos.size > MAXIMO && i.hasNext()) { i.next(); i.remove() }
            llave.notifyAll()
        }
    }

    /** Todo el contenido (para una foto). */
    fun todo(): ByteArray? {
        val d = ByteArray(tam.toInt())
        var n = 0
        while (n < d.size) {
            val k = readAt(n.toLong(), d, n, d.size - n)
            if (k <= 0) return null
            n += k
        }
        return d
    }

    override fun close() = synchronized(llave) {
        cerrada = true
        listos.clear(); enCamino.clear()
        llave.notifyAll()
    }

    companion object {
        const val CABEZA = 12
        const val BLOQUE = 256 * 1024
        private const val ADELANTO = 8
        private const val MAXIMO = 40
    }
}

/**
 * Video en vivo. Muestra cada cuadro apenas está listo, sin cola ni espera: así
 * el retraso es el mínimo. Si la TV no da abasto, salta al próximo cuadro completo.
 */
class EmisionVideo(private val tamano: (Int, Int) -> Unit, private val pedirClave: () -> Unit) {
    private class Cuadro(val vp8: Boolean, val clave: Boolean, val d: ByteArray)

    private val cola = ArrayBlockingQueue<Cuadro>(12)
    private val llave = Any()
    private var sup: Surface? = null
    private var codec: MediaCodec? = null
    private var firma: ByteArray? = null
    @Volatile private var faltaClave = true
    @Volatile private var vivo = true
    private var ultPedido = 0L
    val mostrados = AtomicInteger()
    val saltados = AtomicInteger()
    /** Milisegundos entre que llega un cuadro y se muestra. */
    @Volatile var demora = 0; private set

    init { thread(name = "emision-video", isDaemon = true) { ciclo() } }

    fun superficie(s: Surface?) = synchronized(llave) {
        apagar()
        sup = s
        reiniciar()
    }

    private fun reiniciar() { cola.clear(); faltaClave = true; pedir() }

    private fun pedir() {
        val t = System.currentTimeMillis()
        if (t - ultPedido < 400) return
        ultPedido = t
        pedirClave()
    }

    /** m: mensaje completo, con sus 6 bytes de cabeza. */
    fun poner(vp8: Boolean, clave: Boolean, m: ByteArray) {
        if (faltaClave && !clave) { pedir(); return }
        faltaClave = false
        if (!cola.offer(Cuadro(vp8, clave, m))) {
            saltados.addAndGet(cola.size + 1)
            cola.clear(); faltaClave = true; pedir()
        }
    }

    private fun ciclo() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) } catch (_: Exception) {}
        var pendiente: Cuadro? = null
        val info = MediaCodec.BufferInfo()
        while (vivo) {
            if (pendiente == null) pendiente = cola.poll(3, TimeUnit.MILLISECONDS)
            synchronized(llave) {
                val q = pendiente
                try {
                    if (q != null) {
                        if (sup == null) pendiente = null
                        else {
                            if (q.clave) preparar(q)
                            val c = codec
                            if (c == null) { pendiente = null; reiniciar() }
                            else {
                                val n = c.dequeueInputBuffer(4_000)
                                if (n >= 0) {
                                    val b = c.getInputBuffer(n)!!
                                    b.clear()
                                    val largo = q.d.size - CABEZA
                                    if (b.remaining() >= largo) {
                                        b.put(q.d, CABEZA, largo)
                                        c.queueInputBuffer(n, 0, largo, System.nanoTime() / 1000, 0)
                                    } else { c.queueInputBuffer(n, 0, 0, 0, 0); reiniciar() }
                                    pendiente = null
                                }
                            }
                        }
                    }
                    codec?.let { sacar(it, info) }
                } catch (e: Exception) { // el decodificador se atascó: se rehace con el próximo cuadro completo
                    Log.w(TAG, "emisión, video: $e")
                    apagar(); pendiente = null; reiniciar()
                }
            }
        }
        synchronized(llave) { apagar() }
    }

    private fun sacar(c: MediaCodec, i: MediaCodec.BufferInfo) {
        while (true) {
            val n = c.dequeueOutputBuffer(i, 0)
            if (n >= 0) {
                c.releaseOutputBuffer(n, true)
                mostrados.incrementAndGet()
                demora = ((System.nanoTime() / 1000 - i.presentationTimeUs) / 1000).toInt()
            }
            else if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val o = c.outputFormat
                val w = if (o.containsKey("crop-right")) o.getInteger("crop-right") - o.getInteger("crop-left") + 1 else o.getInteger(MediaFormat.KEY_WIDTH)
                val h = if (o.containsKey("crop-bottom")) o.getInteger("crop-bottom") - o.getInteger("crop-top") + 1 else o.getInteger(MediaFormat.KEY_HEIGHT)
                Log.i(TAG, "emisión: ${w}x$h")
                tamano(w, h)
            } else if (n != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) return
        }
    }

    /** Al empezar, o cuando el celular gira o cambia de calidad, se prepara el decodificador. */
    private fun preparar(q: Cuadro) {
        val f = if (q.vp8) dimVp8(q.d, CABEZA) else nal(q.d, CABEZA, 7)
        if (codec != null && (f == null || f.contentEquals(firma))) return
        apagar()
        firma = f
        val mime = if (q.vp8) "video/x-vnd.on2.vp8" else "video/avc"
        val m = MediaFormat.createVideoFormat(mime, 1920, 1080)
        if (!q.vp8) {
            f?.let { m.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            nal(q.d, CABEZA, 8)?.let { m.setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
        } else f?.let {
            // Nunca menos de 1080p: si no, algunas TVs no dejan copiar un video angosto y en la página se ve negro.
            m.setInteger(MediaFormat.KEY_WIDTH, maxOf(1920, (it[0].toInt() and 255) or ((it[1].toInt() and 63) shl 8)))
            m.setInteger(MediaFormat.KEY_HEIGHT, maxOf(1080, (it[2].toInt() and 255) or ((it[3].toInt() and 63) shl 8)))
        }
        m.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
        m.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val c = MediaCodec.createDecoderByType(mime)
        try {
            if (Build.VERSION.SDK_INT >= 30 && c.codecInfo.getCapabilitiesForType(mime)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) m.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            c.configure(m, sup, null, 0); c.start()
        } catch (e: Exception) { c.release(); throw e }
        Log.i(TAG, "emisión: ${c.name}")
        codec = c
    }

    private fun apagar() { codec?.let { try { it.stop() } catch (_: Exception) {}; try { it.release() } catch (_: Exception) {} }; codec = null; firma = null }

    fun cerrar() { vivo = false; synchronized(llave) { apagar(); sup = null } }

    companion object {
        const val CABEZA = 6

        /** El primer bloque de un tipo (7 = SPS, 8 = PPS), con su marca de inicio. */
        fun nal(d: ByteArray, desde: Int, tipo: Int): ByteArray? {
            fun inicio(i: Int) = i + 3 < d.size && d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1
            val tope = minOf(d.size, desde + 2048)
            var i = desde
            while (i < tope) {
                if (inicio(i) && (d[i + 3].toInt() and 31) == tipo) {
                    var j = i + 4
                    while (j < d.size && !inicio(j)) j++
                    if (j >= d.size) j = d.size else if (d[j - 1].toInt() == 0) j--
                    return byteArrayOf(0, 0, 0, 1) + d.copyOfRange(i + 3, j)
                }
                i++
            }
            return null
        }

        /** Ancho y alto de un cuadro clave VP8 (4 bytes). */
        fun dimVp8(d: ByteArray, desde: Int): ByteArray? =
            if (d.size >= desde + 10 && d[desde + 3].toInt() and 255 == 0x9d) d.copyOfRange(desde + 6, desde + 10) else null
    }
}

/** Sonido en vivo (Opus). Junta apenas lo justo para que no se corte; si se atrasa, salta. */
class EmisionSonido {
    private val cola = ArrayBlockingQueue<ByteArray>(100)
    @Volatile private var vivo = true

    init { thread(name = "emision-sonido", isDaemon = true) { ciclo() } }

    fun poner(m: ByteArray) {
        // Los relojes de los dos equipos no van idénticos: si se acumula, se vuelve al vivo.
        if (cola.size > 10) while (cola.size > 3) cola.poll()
        cola.offer(m)
    }

    fun cerrar() { vivo = false; cola.clear() }

    private fun ciclo() {
        var c: MediaCodec? = null
        var t: AudioTrack? = null
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val m = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 2)
            m.setByteBuffer("csd-0", ByteBuffer.wrap(cabeza()))
            m.setByteBuffer("csd-1", nanos(0))
            m.setByteBuffer("csd-2", nanos(80_000_000))
            c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            c.configure(m, null, null, 0); c.start()
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val b = AudioTrack.Builder()
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(maxOf(min, RATE / 25 * 4))
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            t = b.build(); t.play()
            val i = MediaCodec.BufferInfo()
            var us = 0L
            while (vivo) {
                cola.poll(20, TimeUnit.MILLISECONDS)?.let { d ->
                    val n = c.dequeueInputBuffer(20_000)
                    if (n >= 0) {
                        val e = c.getInputBuffer(n)!!
                        e.clear(); e.put(d, 6, d.size - 6)
                        c.queueInputBuffer(n, 0, d.size - 6, us, 0); us += 20_000
                    }
                }
                while (true) {
                    val n = c.dequeueOutputBuffer(i, 0)
                    if (n >= 0) {
                        val s = c.getOutputBuffer(n)!!
                        s.position(i.offset); s.limit(i.offset + i.size)
                        t.write(s, i.size, AudioTrack.WRITE_BLOCKING)
                        c.releaseOutputBuffer(n, false)
                    } else if (n == MediaCodec.INFO_TRY_AGAIN_LATER) break
                }
            }
        } catch (e: Exception) { if (vivo) Log.w(TAG, "emisión, sonido: $e") }
        finally {
            try { t?.release() } catch (_: Exception) {}
            try { c?.release() } catch (_: Exception) {}
        }
    }

    private fun nanos(n: Long) = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).putLong(n).apply { flip() }

    private fun cabeza(): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        .put("OpusHead".toByteArray()).put(1).put(2).putShort(0).putInt(RATE).putShort(0).put(0).array()

    companion object { private const val RATE = 48_000 }
}
