package com.tvespejo

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import android.annotation.TargetApi

/**
 * Captura el sonido que reproducen las apps de la TV (Android 10 o mayor) y lo
 * entrega en trozos de 20 ms: PCM de 16 bits, estereo, 24000 Hz.
 *
 * Sin comprimir para no sumar retraso: unos 770 kbit/s, poco al lado del
 * video. Las apps que prohiben capturar su sonido (las de peliculas con
 * proteccion anticopia, por ejemplo) simplemente no se oyen.
 */
@TargetApi(29)
class AudioCapture(
    projection: MediaProjection,
    private val onChunk: (ptsUs: Long, pcm: ByteArray) -> Unit,
) {
    private val record: AudioRecord
    @Volatile private var running = true
    private val thread: Thread

    init {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(IN_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val min = AudioRecord.getMinBufferSize(
            IN_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        record = build(config, format, maxOf(min, IN_CHUNK_BYTES * 4))
        record.startRecording()
        thread = Thread(::loop, "audio").apply { start() }
    }

    @SuppressLint("MissingPermission") // se comprueba antes de crear AudioCapture
    private fun build(config: AudioPlaybackCaptureConfiguration, format: AudioFormat, size: Int) =
        AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(size)
            .setAudioPlaybackCaptureConfig(config)
            .build()

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val inBuf = ByteArray(IN_CHUNK_BYTES)
        var samplesOut = 0L
        while (running) {
            var got = 0
            while (got < inBuf.size && running) {
                val n = record.read(inBuf, got, inBuf.size - got)
                if (n <= 0) {
                    if (n < 0) Log.w("TVEspejo", "Audio: error $n")
                    running = false
                    break
                }
                got += n
            }
            if (got < inBuf.size) break
            val out = downsample(inBuf)
            val pts = samplesOut * 1_000_000L / OUT_RATE
            samplesOut += out.size / 4
            try {
                onChunk(pts, out)
            } catch (e: Exception) {
                Log.w("TVEspejo", "Audio: error enviando", e)
            }
        }
    }

    /** 48000 -> 24000 Hz promediando cada par de muestras (filtro suave contra el aliasing). */
    private fun downsample(src: ByteArray): ByteArray {
        val frames = src.size / 4
        val out = ByteArray(frames / 2 * 4)
        var o = 0
        var i = 0
        while (i + 8 <= src.size) {
            for (ch in 0..1) {
                val a = (src[i + ch * 2].toInt() and 0xff) or (src[i + ch * 2 + 1].toInt() shl 8)
                val b = (src[i + 4 + ch * 2].toInt() and 0xff) or (src[i + 4 + ch * 2 + 1].toInt() shl 8)
                val v = (a + b) / 2
                out[o++] = v.toByte()
                out[o++] = (v shr 8).toByte()
            }
            i += 8
        }
        return out
    }

    fun release() {
        running = false
        try { record.stop() } catch (_: Exception) {}
        try { thread.join(300) } catch (_: InterruptedException) {}
        try { record.release() } catch (_: Exception) {}
    }

    companion object {
        private const val IN_RATE = 48_000
        const val OUT_RATE = 24_000
        /** 20 ms a 48 kHz, estereo, 16 bits. */
        private const val IN_CHUNK_BYTES = IN_RATE / 50 * 4
    }
}
