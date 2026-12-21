package com.tvespejo

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface

/**
 * Codifica lo que se dibuja en [surface] a H.264 (Annex B).
 * Cada fotograma clave sale con SPS/PPS delante, asi un cliente nuevo puede
 * empezar a decodificar desde cualquier clave.
 */
class H264Encoder(
    width: Int,
    height: Int,
    bitRate: Int,
    private val onFrame: (key: Boolean, ptsUs: Long, data: ByteArray) -> Unit,
) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    @Volatile private var running = true
    private var config: ByteArray = ByteArray(0)
    private val thread: Thread

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Si la pantalla no cambia, repite el ultimo cuadro para que el video no se congele.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // Tiempo real: el codificador entrega cada cuadro sin esperar a juntar varios.
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
        thread = Thread(::drain, "h264").apply { start() }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try {
                codec.dequeueOutputBuffer(info, 100_000)
            } catch (e: IllegalStateException) {
                break
            }
            if (idx < 0) continue
            val buf = codec.getOutputBuffer(idx)
            if (buf != null && info.size > 0) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val bytes = ByteArray(info.size)
                buf.get(bytes)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    config = bytes
                } else {
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    try {
                        onFrame(key, info.presentationTimeUs, if (key) config + bytes else bytes)
                    } catch (e: Exception) {
                        Log.w("TVEspejo", "Error enviando cuadro", e)
                    }
                }
            }
            try { codec.releaseOutputBuffer(idx, false) } catch (_: IllegalStateException) { break }
        }
    }

    fun requestKeyFrame() {
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {}
    }

    fun release() {
        running = false
        try { thread.join(500) } catch (_: InterruptedException) {}
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        surface.release()
    }
}
