package com.tvespejo

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.util.Base64
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Modo karaoke: la voz del micrófono del celular suena en vivo por los
 * parlantes de la TV, mezclada con lo que esté sonando (por ejemplo la música
 * de otra app). Llega en trozos PCM de 16 bits, mono, a 24 kHz.
 *
 * Todo está pensado para el menor retraso posible:
 * - Se reproduce a 48 kHz (la frecuencia de la salida de la TV) con el búfer
 *   mínimo, para que Android use su camino rápido de audio.
 * - El colchón contra los saltos del Wi-Fi es de solo ~20 ms, y si se junta
 *   más de ~60 ms se descarta lo más viejo: mejor perder un pedacito que
 *   cantar cada vez más atrasado.
 * - Los trozos traen número: si por internet uno llega después del
 *   siguiente, se descarta.
 *
 * Canta una sola persona a la vez: el último que activa el karaoke.
 */
object Karaoke {
    private const val TAG = "TVEspejo"
    const val RATE_IN = 24_000
    private const val RATE_OUT = 48_000
    private const val START_MS = 20
    private const val MAX_QUEUED_MS = 60
    private const val CAP_START = 1920 // 40 ms a 48 kHz
    private const val CAP_STEP = 480   // +10 ms si hay cortes
    private const val CHUNK_BYTES_MAX = 4_800 // 100 ms

    private val lock = Any()
    private var owner: Any? = null
    private var thread: Thread? = null
    private val queue = LinkedBlockingQueue<ShortArray>()
    @Volatile private var queuedSamples = 0
    @Volatile private var gain = 1f
    @Volatile private var lastSeq = -1L

    val active: Boolean get() = synchronized(lock) { owner != null }

    /** Quién canta ahora (null si nadie). */
    val current: Any? get() = synchronized(lock) { owner }

    fun start(ctx: Context, who: Any, from: String, volume: Double): Boolean {
        synchronized(lock) {
            setVolume(volume)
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
        Log.i(TAG, "Karaoke apagado")
    }

    fun feed(who: Any, b64: String, seq: Long = -1) {
        if (owner !== who) return
        if (seq >= 0) {
            if (seq <= lastSeq && lastSeq - seq < 1000) return // llegó tarde: ya pasó su turno
            lastSeq = seq
        }
        val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: Exception) { return }
        if (bytes.isEmpty() || bytes.size > CHUNK_BYTES_MAX) return
        val n = bytes.size / 2
        val s = ShortArray(n)
        val g = gain
        for (i in 0 until n) {
            val v = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
            s[i] = if (g == 1f) v else (v * g).toInt().coerceIn(-32768, 32767).toShort()
        }
        queue.offer(s)
        queuedSamples += n
        while (queuedSamples > RATE_IN * MAX_QUEUED_MS / 1000) {
            val old = queue.poll() ?: break
            queuedSamples -= old.size
        }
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
        queue.clear()
        queuedSamples = 0
        thread = Thread({ loop(t) }, "karaoke").also { it.start() }
        return true
    }

    private fun loop(t: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var prev = 0
        var out = ShortArray(0)
        try {
            while (!Thread.currentThread().isInterrupted && queuedSamples < RATE_IN * START_MS / 1000) Thread.sleep(2)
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
                val s = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                queuedSamples -= s.size
                // 24 kHz mono -> 48 kHz estéreo: un punto intermedio entre cada muestra.
                if (out.size != s.size * 4) out = ShortArray(s.size * 4)
                var o = 0
                for (x in s) {
                    val v = x.toInt()
                    val mid = ((prev + v) / 2).toShort()
                    out[o++] = mid; out[o++] = mid
                    out[o++] = x; out[o++] = x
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
