package com.calco.pantalla

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Muestra cada cuadro apenas está listo, sin guardar nada: así el retraso es el mínimo. */
class Imagen(private val tamano: (Int, Int) -> Unit, private val aviso: (String) -> Unit) {
    private val llave = Any()
    private var superficie: Surface? = null
    private var formato: Formato? = null
    private var codec: MediaCodec? = null
    private var faltaClave = true
    // Lo que llega antes de que la ventana esté lista: el celular solo manda un cuadro completo al empezar.
    private val pendientes = ArrayList<Pair<ByteArray, Long>>()
    private var pesan = 0
    val mostrados = AtomicInteger()
    val dentro = AtomicInteger()
    val perdidos = AtomicInteger()
    @Volatile var ultimaMarca = 0L; private set

    fun superficie(s: Surface?) = synchronized(llave) { apagar(); superficie = s; if (s != null) formato?.let { encender(it) }; Unit }

    fun formato(f: Formato) = synchronized(llave) {
        val nuevo = !f.igual(formato)
        formato = f
        if (nuevo || codec == null) { apagar(); encender(f) }
    }

    private fun encender(f: Formato) {
        val s = superficie ?: return
        if (f.ancho > 0 && f.alto > 0) tamano(f.ancho, f.alto)
        try {
            // Con un video angosto (un celular de pie) algunas TVs lo pintan fuera de lo que se puede
            // copiar, y en la página se vería negro. Declarando al menos 1080p no pasa.
            val m = MediaFormat.createVideoFormat("video/avc", f.ancho.coerceAtLeast(1920), f.alto.coerceAtLeast(1080))
            m.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(f.sps))
            m.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(f.pps))
            m.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            m.setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 30) m.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val c = MediaCodec.createDecoderByType("video/avc")
            try { c.configure(m, s, null, 0); c.start() } catch (e: Exception) { c.release(); throw e }
            codec = c
            faltaClave = true
            dentro.set(0)
            aviso("decodificador ${c.name} ${f.ancho}x${f.alto}")
            thread(name = "imagen", isDaemon = true) { sacar(c) }
            if (pendientes.isNotEmpty()) thread(name = "imagen-inicio", isDaemon = true) { synchronized(llave) { ponerPendientes() } }
        } catch (e: Exception) { aviso("video: $e") }
    }

    private fun sacar(c: MediaCodec) {
        val i = MediaCodec.BufferInfo()
        try {
            while (true) {
                val n = c.dequeueOutputBuffer(i, 50_000)
                if (n >= 0) {
                    c.releaseOutputBuffer(n, true)
                    ultimaMarca = i.presentationTimeUs
                    mostrados.incrementAndGet(); dentro.decrementAndGet()
                } else if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val o = c.outputFormat
                    val an = if (o.containsKey("crop-right")) o.getInteger("crop-right") - o.getInteger("crop-left") + 1 else o.getInteger(MediaFormat.KEY_WIDTH)
                    val al = if (o.containsKey("crop-bottom")) o.getInteger("crop-bottom") - o.getInteger("crop-top") + 1 else o.getInteger(MediaFormat.KEY_HEIGHT)
                    tamano(an, al)
                }
            }
        } catch (_: IllegalStateException) { /* se apagó o cambió el formato */ }
    }

    /** La marca viaja con el cuadro para saber, al mostrarlo, cuándo lo capturó el celular. */
    fun cuadro(d: ByteArray, marcaUs: Long) = synchronized(llave) {
        if (codec == null || pendientes.isNotEmpty()) {
            if (traeClave(d)) { pendientes.clear(); pesan = 0 } else if (pendientes.isEmpty()) return@synchronized
            pendientes.add(d to marcaUs); pesan += d.size
            if (pesan > 24 * 1024 * 1024) { pendientes.clear(); pesan = 0; return@synchronized }
            if (codec != null) ponerPendientes()
            return@synchronized
        }
        poner(d, marcaUs)
    }

    private fun ponerPendientes() {
        if (codec == null) return
        val l = ArrayList(pendientes); pendientes.clear(); pesan = 0
        l.forEach { poner(it.first, it.second) }
    }

    private fun poner(d: ByteArray, marcaUs: Long) {
        val c = codec ?: return
        if (faltaClave) { if (!traeClave(d)) return; faltaClave = false }
        try {
            val n = c.dequeueInputBuffer(100_000)
            val b = if (n >= 0) c.getInputBuffer(n) else null
            if (b == null) { perdidos.incrementAndGet(); return }
            b.clear()
            if (b.remaining() < d.size) { c.queueInputBuffer(n, 0, 0, marcaUs, 0); perdidos.incrementAndGet(); return }
            b.put(d)
            c.queueInputBuffer(n, 0, d.size, marcaUs, 0)
            dentro.incrementAndGet()
        } catch (e: IllegalStateException) {
            aviso("video: $e")
            apagar(); formato?.let { encender(it) }
        }
    }

    private fun apagar() { codec?.let { try { it.stop() } catch (_: Exception) {}; it.release() }; codec = null }
    fun cerrar() = synchronized(llave) { apagar(); formato = null; pendientes.clear(); pesan = 0; ultimaMarca = 0; perdidos.set(0) }

    companion object {
        /** ¿Trae un cuadro completo (tipo 5)? Sin él, lo primero saldría gris. */
        fun traeClave(d: ByteArray): Boolean {
            var i = 0
            while (i + 4 < d.size) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 0 && d[i + 3].toInt() == 1) {
                    if ((d[i + 4].toInt() and 31) == 5) return true
                    i += 4
                } else i++
            }
            return false
        }
    }
}

/** Sonido AAC-ELD del celular: cuadros de 480 muestras a 44 100 Hz. */
class Parlante(private val aviso: (String) -> Unit) {
    private val cola = ArrayBlockingQueue<ByteArray>(64)
    @Volatile private var hilo: Thread? = null
    @Volatile private var pista: AudioTrack? = null
    @Volatile private var nivel = 1f

    fun iniciar(tipo: Int) {
        parar()
        if (tipo != 8) { aviso("sonido de tipo $tipo todavía sin soporte"); return }
        hilo = thread(name = "parlante", isDaemon = true) { ciclo() }
    }

    fun poner(d: ByteArray) {
        if (hilo == null) return
        // Si se acumula (relojes distintos o un tirón de red), se salta para volver al vivo.
        if (cola.size > 24) while (cola.size > 6) cola.poll()
        cola.offer(d)
    }

    fun volumen(v: Float) { nivel = v; try { pista?.setVolume(v) } catch (_: Exception) {} }

    private fun ciclo() {
        val yo = Thread.currentThread()
        var c: MediaCodec? = null
        var t: AudioTrack? = null
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val m = MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 2)
            m.setInteger(MediaFormat.KEY_AAC_PROFILE, 39)
            m.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)))
            c = MediaCodec.createDecoderByType("audio/mp4a-latm")
            c.configure(m, null, null, 0); c.start()
            val f = AudioFormat.Builder().setSampleRate(44100).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            val min = AudioTrack.getMinBufferSize(44100, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val b = AudioTrack.Builder().setAudioFormat(f).setBufferSizeInBytes(min.coerceAtLeast(480 * 4 * 4))
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            t = b.build(); t.setVolume(nivel); t.play(); pista = t
            val i = MediaCodec.BufferInfo()
            var us = 0L
            while (hilo === yo) {
                val d = cola.poll(50, TimeUnit.MILLISECONDS)
                if (d != null) {
                    val n = c.dequeueInputBuffer(20_000)
                    if (n >= 0) {
                        val e = c.getInputBuffer(n)!!
                        e.clear(); e.put(d, 0, minOf(d.size, e.remaining()))
                        c.queueInputBuffer(n, 0, minOf(d.size, e.capacity()), us, 0); us += 10_884
                    }
                }
                while (true) {
                    val n = c.dequeueOutputBuffer(i, 0)
                    if (n >= 0) {
                        val s = c.getOutputBuffer(n)!!
                        s.position(i.offset); s.limit(i.offset + i.size)
                        t.write(s, i.size, AudioTrack.WRITE_BLOCKING)
                        c.releaseOutputBuffer(n, false)
                    } else if (n != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) break
                }
            }
        } catch (e: Exception) { if (hilo === yo) aviso("sonido: $e") }
        finally {
            if (pista === t) pista = null
            try { t?.release() } catch (_: Exception) {}
            try { c?.release() } catch (_: Exception) {}
        }
    }

    fun parar() { hilo = null; cola.clear() }
}
