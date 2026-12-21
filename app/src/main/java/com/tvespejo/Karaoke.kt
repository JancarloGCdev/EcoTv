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
 * Para que el retraso no crezca, la cola se recorta: si se acumula más de
 * ~120 ms de audio (Wi-Fi lento a ratos), se descarta lo más viejo.
 *
 * Canta una sola persona a la vez: el último que activa el karaoke.
 */
object Karaoke {
    private const val TAG = "TVEspejo"
    const val RATE = 24_000
    private const val MAX_QUEUED_MS = 120
    private const val CHUNK_BYTES_MAX = 4_800 // 100 ms

    private val lock = Any()
    private var owner: Any? = null
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    private val queue = LinkedBlockingQueue<ShortArray>()
    @Volatile private var queuedSamples = 0
    @Volatile private var gain = 1f

    val active: Boolean get() = synchronized(lock) { owner != null }

    /** Quién canta ahora (null si nadie). */
    val current: Any? get() = synchronized(lock) { owner }

    fun start(ctx: Context, who: Any, from: String, volume: Double): Boolean {
        synchronized(lock) {
            setVolume(volume)
            if (owner === who) return true
            val first = owner == null
            owner = who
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

    fun feed(who: Any, b64: String) {
        if (owner !== who) return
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
        // Recortar: mejor perder un pedacito que cantar cada vez más atrasado.
        while (queuedSamples > RATE * MAX_QUEUED_MS / 1000) {
            val old = queue.poll() ?: break
            queuedSamples -= old.size
        }
    }

    private fun open(): Boolean {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        // Que la captura de audio de la TV no devuelva la voz al celular (eco).
        if (Build.VERSION.SDK_INT >= 29) attrs.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs.build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(min, RATE / 25 * 2)) // ~40 ms
                .setTransferMode(AudioTrack.MODE_STREAM)
                .apply { if (Build.VERSION.SDK_INT >= 26) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo abrir el audio del karaoke", e)
            return false
        }
        queue.clear()
        queuedSamples = 0
        track = t
        thread = Thread({ loop(t) }, "karaoke").also { it.start() }
        return true
    }

    private fun loop(t: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            // Un colchón inicial pequeño (~40 ms) absorbe los saltos del Wi-Fi.
            while (!Thread.currentThread().isInterrupted && queuedSamples < RATE / 25) Thread.sleep(5)
            t.play()
            while (!Thread.currentThread().isInterrupted) {
                val s = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                queuedSamples -= s.size
                t.write(s, 0, s.size)
            }
        } catch (_: InterruptedException) {
        } finally {
            try { t.stop() } catch (_: Exception) {}
            t.release()
            synchronized(lock) { if (track === t) track = null }
        }
    }
}
