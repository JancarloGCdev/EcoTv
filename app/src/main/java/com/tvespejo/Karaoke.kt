package com.tvespejo

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import kotlin.math.tanh

/**
 * Modo karaoke: la voz del micrófono del celular suena en vivo por los
 * parlantes de la TV, mezclada con lo que esté sonando (por ejemplo la música
 * de otra app). Llega en trozos PCM de 16 bits, mono, a 24 kHz.
 *
 * - Se reproduce a 48 kHz (la frecuencia de la salida de la TV) con el búfer
 *   mínimo, para que Android use su camino rápido de audio.
 * - [KaraBuffer] ordena lo que llega y tapa los huecos: en casa el colchón es de
 *   ~20 ms y con datos móviles crece lo justo para que la voz no se corte.
 *
 * Canta una sola persona a la vez: el último que activa el karaoke.
 */
object Karaoke {
    private const val TAG = "TVEspejo"
    private const val RATE_OUT = 48_000
    private const val CAP_START = 1920 // 40 ms a 48 kHz
    private const val CAP_STEP = 480   // +10 ms si hay cortes
    private const val CHUNK_CHARS_MAX = 1_000

    private val lock = Any()
    private var owner: Any? = null
    private var thread: Thread? = null
    private val buffer = KaraBuffer()
    @Volatile private var gain = 1f
    @Volatile private var lastSeq = -1L

    val active: Boolean get() = synchronized(lock) { owner != null }

    /** Quién canta ahora (null si nadie). */
    val current: Any? get() = synchronized(lock) { owner }

    fun start(ctx: Context, who: Any, from: String, volume: Double): Boolean {
        synchronized(lock) {
            setVolume(volume)
            buffer.reset()
            if (owner === who) return true
            val first = owner == null
            owner = who
            lastSeq = -1
            if (!first) return true
            if (!open()) { owner = null; return false }
        }
        MessageOverlay.show(ctx.applicationContext, "$from está cantando", title = "Karaoke", showMs = 4_000L)
        Log.i(TAG, "Karaoke encendido por $from")
        return true
    }

    fun setVolume(volume: Double) {
        gain = volume.toFloat().coerceIn(0f, 4f)
    }

    fun stop(who: Any) {
        val t: Thread?
        synchronized(lock) {
            if (owner !== who) return
            owner = null
            t = thread
            thread = null
        }
        t?.interrupt()
        Log.i(TAG, "Karaoke apagado: colchón ${buffer.delayMs} ms, ${buffer.lost} trozos perdidos, ${buffer.stalls} pausas")
    }

    /** Voz en el formato actual (20 ms por paquete, con copia de los dos anteriores). */
    fun feed(who: Any, data: ByteArray) {
        if (owner === who) buffer.putV2(data, SystemClock.elapsedRealtime())
    }

    /** Formato de las páginas anteriores: trozos de 10 ms en base64. */
    fun feed(who: Any, b64: String, seq: Long = -1) {
        if (owner !== who || b64.length > CHUNK_CHARS_MAX) return
        val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: Exception) { return }
        val s = ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 0xff) or (bytes[2 * it + 1].toInt() shl 8)).toShort() }
        buffer.putUnit(if (seq >= 0) seq else ++lastSeq, s, SystemClock.elapsedRealtime())
    }

    /** Volumen con límite suave: lo que se pasa se redondea en vez de tronar. */
    private fun loud(v: Short): Int {
        val x = v * gain / 32768f
        val a = if (x < 0) -x else x
        val y = if (a <= 0.7f) a else 0.7f + 0.28f * tanh((a - 0.7f) / 0.28f)
        return ((if (x < 0) -y else y) * 32767).toInt()
    }

    private fun open(): Boolean {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        // Que la captura de audio de la TV no devuelva la voz al celular (eco).
        if (Build.VERSION.SDK_INT >= 29) attrs.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        val min = AudioTrack.getMinBufferSize(RATE_OUT, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs.build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RATE_OUT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(min)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .apply { if (Build.VERSION.SDK_INT >= 26) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir el audio del karaoke", e)
            return false
        }
        val fast = Build.VERSION.SDK_INT >= 26 && t.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        // La TV reserva más búfer del pedido (~110 ms). Se limita lo que puede
        // llenarse a ~40 ms para que el retraso no crezca; si hay cortes, sube solo.
        if (Build.VERSION.SDK_INT >= 24) t.setBufferSizeInFrames(minOf(CAP_START, t.bufferCapacityInFrames))
        Log.i(TAG, "Karaoke: búfer ${t.bufferSizeInFrames} de ${if (Build.VERSION.SDK_INT >= 24) t.bufferCapacityInFrames else -1} cuadros a $RATE_OUT Hz, camino rápido: $fast")
        buffer.reset()
        thread = Thread({ loop(t) }, "karaoke").also { it.start() }
        return true
    }

    private fun loop(t: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var prev = 0
        val unit = ShortArray(KaraBuffer.UNIT)
        val out = ShortArray(KaraBuffer.UNIT * 4)
        try {
            t.play()
            var underruns = if (Build.VERSION.SDK_INT >= 24) t.underrunCount else 0
            var checkAt = System.nanoTime()
            while (!Thread.currentThread().isInterrupted) {
                if (Build.VERSION.SDK_INT >= 24 && System.nanoTime() - checkAt > 1_000_000_000L) {
                    checkAt = System.nanoTime()
                    val u = t.underrunCount
                    if (u > underruns && t.bufferSizeInFrames < t.bufferCapacityInFrames) {
                        t.setBufferSizeInFrames(minOf(t.bufferSizeInFrames + CAP_STEP, t.bufferCapacityInFrames))
                        Log.i(TAG, "Karaoke: cortes ($u), búfer sube a ${t.bufferSizeInFrames}")
                    }
                    underruns = u
                }
                buffer.pull(unit)
                // 24 kHz mono -> 48 kHz estéreo: un punto intermedio entre cada muestra.
                var o = 0
                for (x in unit) {
                    val v = loud(x)
                    val mid = ((prev + v) / 2).toShort()
                    out[o++] = mid; out[o++] = mid
                    out[o++] = v.toShort(); out[o++] = v.toShort()
                    prev = v
                }
                t.write(out, 0, o)
            }
        } catch (_: InterruptedException) {
        } finally {
            try { t.stop() } catch (_: Exception) {}
            t.release()
        }
    }
}
