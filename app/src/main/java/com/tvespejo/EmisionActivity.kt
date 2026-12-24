package com.tvespejo

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Pantalla completa con lo que comparte un equipo (ver [Emision]). Siempre dice
 * quién comparte, y con ATRÁS se quita.
 */
@Suppress("DEPRECATION") // pedir el foco del sonido: la forma nueva no existe en Android 7
class EmisionActivity : Activity(), SurfaceHolder.Callback {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var raiz: FrameLayout
    private lateinit var pantalla: SurfaceView
    private lateinit var foto: ImageView
    private lateinit var tapa: View
    private lateinit var carga: LinearLayout
    private lateinit var cargaTxt: TextView
    private lateinit var aviso: LinearLayout
    private lateinit var avisoTxt: TextView
    private lateinit var avisoSub: TextView

    private var hay = false            // la superficie existe
    private var player: MediaPlayer? = null
    private var tela: TextureView? = null // para videos angostos (ver [telaPara])
    private var acerca = 1f            // zoom de la cámara hecho aquí, si el celular no puede
    private var listo = false          // el video se puede manejar
    private var abierto: Fuente? = null // lo que se está mostrando
    private var ancho = 0
    private var alto = 0
    private var conFoco = false
    private var visto = false          // ya se avisó que se ve
    private val foco = AudioManager.OnAudioFocusChangeListener {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        val llena = { FrameLayout.LayoutParams(-1, -1, Gravity.CENTER) }
        raiz = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); isFocusable = true; isFocusableInTouchMode = true }
        pantalla = SurfaceView(this).apply { holder.addCallback(this@EmisionActivity) }
        raiz.addView(pantalla, llena())
        tapa = View(this).apply { setBackgroundColor(Color.BLACK) }
        raiz.addView(tapa, llena())
        foto = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK); visibility = View.GONE }
        raiz.addView(foto, llena())

        cargaTxt = Ui.text(this, 20f, Ui.TEXT).apply { gravity = Gravity.CENTER; setPadding(0, Ui.dp(this@EmisionActivity, 14f), 0, 0) }
        carga = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(ProgressBar(this@EmisionActivity)); addView(cargaTxt)
        }
        raiz.addView(carga, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        avisoTxt = Ui.text(this, 18f, Ui.TEXT, bold = true)
        avisoSub = Ui.text(this, 14f, Ui.DIM)
        aviso = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(context, Color.parseColor("#E6152036"), 16f)
            val p = Ui.dp(context, 16f); setPadding(p + p / 4, p * 3 / 4, p + p / 4, p * 3 / 4)
            addView(avisoTxt); addView(avisoSub)
        }
        val g = Ui.dp(this, 32f)
        raiz.addView(aviso, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(g, g, g, g) })
        setContentView(raiz)
        raiz.requestFocus()
        raiz.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) main.post { ajustar() } }
        Emision.abierta(this)
        mostrar()
    }

    override fun onResume() { super.onResume(); main.removeCallbacks(pulso); main.post(pulso) }
    override fun onPause() { super.onPause(); main.removeCallbacks(pulso) }

    /** Abrieron otra cosa en la TV, o se apagó. */
    override fun onStop() {
        super.onStop()
        if (!isFinishing) { Emision.terminar("Dejó de verse en la TV: abrieron otra cosa o se apagó."); finish() }
    }

    override fun onDestroy() {
        Emision.cerrada(this)
        soltarVideo()
        if (conFoco) (getSystemService(AUDIO_SERVICE) as AudioManager).abandonAudioFocus(foco)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** Empieza algo nuevo: otro equipo, otra foto, otro video. */
    fun mostrar() {
        val e = Emision.emisor ?: return
        val m = Emision.modo
        visto = false; acerca = 1f
        avisoTxt.text = m.titulo + (if (Emision.posicion.isEmpty()) "" else " ${Emision.posicion}")
        avisoSub.text = "${e.quien}  ·  ATRÁS para quitar"
        aviso.animate().cancel(); aviso.alpha = 1f
        aviso.animate().alpha(0f).setStartDelay(6_000).setDuration(500).start()
        if (m.enVivo) {
            soltarVideo(); abierto = null
            foto.visibility = View.GONE; foto.setImageDrawable(null)
            tapa.visibility = View.VISIBLE
            cargando("Conectando…")
            return
        }
        val f = Emision.fuente
        if (f == null) { cargando("Cargando…"); return }
        if (f === abierto) return
        abierto = f
        soltarVideo()
        cargando("Cargando…")
        if (m == Emision.Modo.FOTO) verFoto(f)
        else {
            tapa.visibility = View.VISIBLE; foto.visibility = View.GONE; foto.setImageDrawable(null)
            pedirSonido()
            if (hay) verVideo(f)
        }
    }

    private fun cargando(t: String?) {
        carga.visibility = if (t == null) View.GONE else View.VISIBLE
        if (t != null) cargaTxt.text = t
    }

    fun pedirSonido() {
        if (conFoco) return
        conFoco = true
        (getSystemService(AUDIO_SERVICE) as AudioManager).requestAudioFocus(foco, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
    }

    // ---- Fotos ----

    private fun verFoto(f: Fuente) = thread(name = "emision-foto", isDaemon = true) {
        val bmp = try { f.todo()?.let { decodificar(it) } } catch (e: Exception) { Log.w("TVEspejo", "foto: $e"); null } catch (_: OutOfMemoryError) { null }
        main.post {
            if (abierto !== f || isFinishing) return@post
            cargando(null)
            if (bmp == null) { Emision.decir(JSONObject().put("t", "error").put("msg", "La TV no pudo abrir esa foto.")); return@post }
            foto.setImageBitmap(bmp)
            if (foto.visibility != View.VISIBLE) { foto.visibility = View.VISIBLE; foto.alpha = 0f; foto.animate().alpha(1f).setDuration(200).start() }
            Emision.decir(JSONObject().put("t", "visto").put("id", f.id))
        }
    }

    private fun decodificar(d: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(d, 0, d.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        o.inSampleSize = 1
        while (maxOf(o.outWidth, o.outHeight) / o.inSampleSize > 3840) o.inSampleSize *= 2
        o.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(d, 0, d.size, o)
    }

    // ---- Videos ----

    private fun verVideo(f: Fuente) {
        val p = MediaPlayer()
        player = p; listo = false
        fun fallo(que: String) {
            Log.w("TVEspejo", "video: $que")
            if (player !== p) return
            soltarVideo(); cargando(null)
            Emision.decir(JSONObject().put("t", "error").put("msg", "La TV no pudo reproducir ese video."))
        }
        try {
            p.setDataSource(f)
            p.setOnVideoSizeChangedListener { _, w, h -> if (player === p) tamano(w, h, false) }
            p.setOnPreparedListener {
                if (player !== p) return@setOnPreparedListener
                val empieza = { listo = true; p.start(); estado() }
                if (p.videoWidth in 1 until 1080 && p.videoWidth < p.videoHeight) telaPara(p, empieza)
                else { p.setSurface(pantalla.holder.surface); empieza() }
            }
            p.setOnInfoListener { _, que, _ ->
                if (que == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && player === p) { cargando(null); tapa.visibility = View.GONE }
                false
            }
            p.setOnErrorListener { _, a, b -> fallo("$a/$b"); true }
            p.setOnCompletionListener { if (player === p && listo) { estado(); Emision.decir(JSONObject().put("t", "otro").put("d", 1).put("fin", true)) } }
            p.prepareAsync()
        } catch (e: Exception) { fallo(e.toString()) }
    }

    /**
     * Un video angosto, de pie: algunas TVs lo pintan fuera de lo que se puede copiar y en
     * la página se vería negro. En una TextureView lo pinta Android, y sí se copia.
     */
    private fun telaPara(p: MediaPlayer, empieza: () -> Unit) {
        val t = TextureView(this)
        t.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(x: SurfaceTexture, w: Int, h: Int) {
                if (player === p) try { p.setSurface(Surface(x)); empieza() } catch (e: Exception) { Log.w("TVEspejo", "video: $e") }
            }
            override fun onSurfaceTextureSizeChanged(x: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(x: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(x: SurfaceTexture) {}
        }
        tela = t
        raiz.addView(t, raiz.indexOfChild(pantalla) + 1, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        ajustar()
    }

    private fun soltarVideo() {
        tela?.let { raiz.removeView(it) }; tela = null
        val p = player ?: return
        player = null; listo = false
        // Cerrar primero la fuente: si no, soltar el reproductor espera a un trozo que ya no viene.
        abierto?.close()
        thread(isDaemon = true) { try { p.release() } catch (_: Exception) {} }
    }

    private fun estado() {
        val p = player ?: return
        if (!listo) return
        try {
            Emision.decir(JSONObject().put("t", "estado").put("pos", p.currentPosition).put("dur", p.duration).put("pausa", !p.isPlaying))
        } catch (_: IllegalStateException) {}
    }

    fun mando(a: String, ms: Int) {
        val p = player ?: return
        if (!listo) return
        try {
            when (a) {
                "pausa" -> p.pause()
                "sigue" -> p.start()
                "ir" -> p.seekTo(ms.coerceIn(0, maxOf(0, p.duration)))
                "cambia" -> if (p.isPlaying) p.pause() else p.start()
            }
            estado()
        } catch (_: IllegalStateException) {}
    }

    // ---- Tamaño: la imagen entera, sin deformar ----

    fun tamano(w: Int, h: Int) = tamano(w, h, true)

    private fun tamano(w: Int, h: Int, vivo: Boolean) {
        if (w <= 0 || h <= 0) return
        ancho = w; alto = h
        ajustar()
        if (vivo) {
            cargando(null); tapa.visibility = View.GONE
            if (!visto) {
                visto = true
                Ui.exito(raiz, if (Emision.modo == Emision.Modo.CAMARA) "¡Listo! Tu cámara ya se ve" else "¡Listo! Tu pantalla ya se ve", Emision.emisor?.quien.orEmpty())
                Emision.decir(JSONObject().put("t", "visto"))
            }
        }
    }

    private fun ajustar() {
        val pw = raiz.width; val ph = raiz.height
        if (ancho <= 0 || pw <= 0) return
        val e = minOf(pw.toFloat() / ancho, ph.toFloat() / alto) * acerca
        val w = Math.round(ancho * e); val h = Math.round(alto * e)
        for (v in listOfNotNull(pantalla, tela)) {
            val lp = v.layoutParams as FrameLayout.LayoutParams
            if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; v.layoutParams = lp }
        }
    }

    /** Acercar la cámara desde la TV, para los celulares que no dejan hacerlo en la cámara. */
    fun zoom(z: Float) {
        if (Emision.modo != Emision.Modo.CAMARA || z.isNaN()) return
        acerca = z.coerceIn(1f, 4f); ajustar()
    }

    override fun surfaceCreated(h: SurfaceHolder) {
        hay = true
        Emision.superficie(this, h.surface)
        val f = abierto
        if (f != null && Emision.modo == Emision.Modo.VIDEO && player == null) verVideo(f)
    }
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, a: Int) {}
    override fun surfaceDestroyed(h: SurfaceHolder) {
        hay = false
        Emision.superficie(this, null)
        try { player?.setSurface(null) } catch (_: Exception) {}
    }

    // ---- Cada segundo ----

    private var segundos = 0
    private val pulso = object : Runnable {
        override fun run() {
            segundos++
            val quieto = System.currentTimeMillis() - Emision.ultimoDato
            if (Emision.modo.enVivo) {
                val n = Emision.cuadros()
                if (segundos % 5 == 0) Log.i("TVEspejo", "emisión: ${ancho}x$alto · $n cuadros/s · saltados ${Emision.saltados()} · en la TV ${Emision.demora()} ms")
                // Una pantalla quieta casi no manda nada, pero la conexión avisa si se corta.
                if (tapa.visibility == View.VISIBLE && quieto > 25_000) { Emision.terminar("No llegó la imagen a la TV. Prueba con otra red."); return }
            } else {
                estado()
                val f = abierto
                val espera = f != null && f.esperandoDesde.let { it > 0 && System.currentTimeMillis() - it > 700 }
                if (player != null && tapa.visibility != View.VISIBLE) cargando(if (espera) "Cargando…" else null)
            }
            main.postDelayed(this, 1000)
        }
    }

    // ---- Control remoto ----

    override fun onKeyDown(code: Int, ev: KeyEvent): Boolean {
        val vivo = Emision.modo.enVivo
        val esVideo = Emision.modo == Emision.Modo.VIDEO
        when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_MEDIA_STOP -> {
                Emision.terminar("Lo quitaron desde la TV."); finish(); return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> if (esVideo) { mando("cambia", 0); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (!vivo) { mover(-1, esVideo); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT -> if (!vivo) { mover(1, esVideo); return true }
        }
        return super.onKeyDown(code, ev)
    }

    /** En un video, 10 segundos; entre fotos, la siguiente o la anterior. */
    private fun mover(d: Int, esVideo: Boolean) {
        val p = player
        if (esVideo) { if (p != null && listo) try { mando("ir", p.currentPosition + d * 10_000) } catch (_: IllegalStateException) {} }
        else Emision.decir(JSONObject().put("t", "otro").put("d", d))
    }
}
