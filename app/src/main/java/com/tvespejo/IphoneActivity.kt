package com.tvespejo

import android.app.Activity
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** La pantalla del iPhone en la TV (ver [Iphone]). La primera vez pregunta si se permite. */
@Suppress("DEPRECATION") // pedir el foco del sonido: la forma nueva no existe en Android 7
class IphoneActivity : Activity(), SurfaceHolder.Callback {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var raiz: FrameLayout
    private lateinit var pantalla: SurfaceView
    private lateinit var tapa: View
    private lateinit var carga: LinearLayout
    private lateinit var cargaTxt: TextView
    private lateinit var aviso: LinearLayout
    private lateinit var avisoSub: TextView
    private var pregunta: View? = null
    private var ancho = 0
    private var alto = 0
    private var conFoco = false
    private var visto = false
    private val foco = AudioManager.OnAudioFocusChangeListener {}
    private val vence = Runnable { if (!Iphone.permitido) Iphone.cortar() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        raiz = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); isFocusable = true; isFocusableInTouchMode = true }
        pantalla = SurfaceView(this).apply { holder.addCallback(this@IphoneActivity) }
        raiz.addView(pantalla, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        tapa = View(this).apply { setBackgroundColor(Color.BLACK) }
        raiz.addView(tapa, FrameLayout.LayoutParams(-1, -1))
        cargaTxt = Ui.text(this, 20f, Ui.TEXT).apply { gravity = Gravity.CENTER; setPadding(0, Ui.dp(this@IphoneActivity, 14f), 0, 0) }
        carga = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(ProgressBar(this@IphoneActivity)); addView(cargaTxt)
        }
        raiz.addView(carga, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        avisoSub = Ui.text(this, 14f, Ui.DIM)
        aviso = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(context, Color.parseColor("#E6152036"), 16f)
            val p = Ui.dp(context, 16f); setPadding(p + p / 4, p * 3 / 4, p + p / 4, p * 3 / 4)
            addView(Ui.text(context, 18f, Ui.TEXT, bold = true).apply { text = "Pantalla compartida" }); addView(avisoSub)
        }
        val g = Ui.dp(this, 32f)
        raiz.addView(aviso, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(g, g, g, g) })
        setContentView(raiz)
        raiz.addOnLayoutChangeListener { _, l, t, r, a, ol, ot, or, oa -> if (r - l != or - ol || a - t != oa - ot) main.post { ajustar() } }
        Iphone.abierta(this)
        mostrar()
    }

    override fun onResume() { super.onResume(); main.removeCallbacks(pulso); main.post(pulso) }
    override fun onPause() { super.onPause(); main.removeCallbacks(pulso) }

    /** Abrieron otra cosa en la TV, o se apagó. */
    override fun onStop() { super.onStop(); if (!isFinishing) { Iphone.cortar(); finish() } }

    override fun onDestroy() {
        Iphone.cerrada(this)
        if (conFoco) (getSystemService(AUDIO_SERVICE) as AudioManager).abandonAudioFocus(foco)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    fun mostrar() {
        if (!Iphone.viva) return
        main.removeCallbacks(vence)
        pregunta?.let { raiz.removeView(it) }; pregunta = null
        visto = false
        if (!Iphone.permitido) {
            tapa.visibility = View.VISIBLE; carga.visibility = View.GONE; aviso.visibility = View.GONE
            preguntar()
            main.postDelayed(vence, 60_000)
            return
        }
        raiz.requestFocus()
        aviso.visibility = View.VISIBLE
        avisoSub.text = "${Iphone.quien}  ·  ATRÁS para quitar"
        aviso.animate().cancel(); aviso.alpha = 1f
        aviso.animate().alpha(0f).setStartDelay(5_000).setDuration(500).start()
        pedirSonido()
        cargaTxt.text = "Conectando…"
        ver()
    }

    /** Se destapa cuando está permitido y ya hay imagen. */
    private fun ver() {
        if (!Iphone.permitido) return
        val hay = ancho > 0
        tapa.visibility = if (hay) View.GONE else View.VISIBLE
        carga.visibility = if (hay) View.GONE else View.VISIBLE
        if (hay && !visto) { visto = true; Ui.exito(raiz, "¡Listo! Tu pantalla ya se ve", Iphone.quien); Iphone.seVe() }
    }

    private fun preguntar() {
        val c = this
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(c, Ui.CARD, 24f, Ui.ACCENT, 2f)
            val p = Ui.dp(c, 36f); setPadding(p, p, p, p)
        }
        card.addView(Ui.text(c, 32f, Ui.TEXT, bold = true).apply { text = "¿Mostrar la pantalla de «${Iphone.quien}»?" })
        card.addView(Ui.text(c, 18f, Ui.DIM).apply {
            text = "Está en el mismo wifi que la TV. Si lo permites, la próxima vez entra directo."
            setPadding(0, Ui.dp(c, 12f), 0, 0)
        })
        val fila = LinearLayout(c).apply { gravity = Gravity.END; setPadding(0, Ui.dp(c, 28f), 0, 0) }
        fila.addView(Ui.button(c, "Permitir") { Iphone.permitir() }, LinearLayout.LayoutParams(-2, -2))
        // El foco empieza en «No»: un OK sin querer no deja entrar a nadie.
        val no = Ui.button(c, "No", primary = true) { Iphone.negar() }
        fila.addView(no, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(c, 16f) })
        card.addView(fila)
        raiz.addView(card, FrameLayout.LayoutParams(Ui.dp(c, 720f), -2, Gravity.CENTER))
        pregunta = card
        no.requestFocus()
    }

    fun pedirSonido() {
        if (conFoco || !Iphone.permitido) return
        conFoco = true
        (getSystemService(AUDIO_SERVICE) as AudioManager).requestAudioFocus(foco, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
    }

    fun tamano(w: Int, h: Int) { if (w > 0 && h > 0) { ancho = w; alto = h; ajustar(); ver() } }

    /** La imagen entera, sin deformar; también al girar el iPhone. */
    private fun ajustar() {
        if (ancho <= 0 || raiz.width <= 0) return
        val e = minOf(raiz.width.toFloat() / ancho, raiz.height.toFloat() / alto)
        val w = Math.round(ancho * e); val h = Math.round(alto * e)
        val lp = pantalla.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; pantalla.layoutParams = lp }
    }

    override fun surfaceCreated(h: SurfaceHolder) = Iphone.superficie(this, h.surface)
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, a: Int) {}
    override fun surfaceDestroyed(h: SurfaceHolder) = Iphone.superficie(this, null)

    private var segundos = 0
    private val pulso = object : Runnable {
        override fun run() {
            segundos++
            // Música sin pantalla: también llega por aquí.
            if (Iphone.permitido && ancho == 0 && Iphone.suena && segundos > 5) cargaTxt.text = "Sonido de ${Iphone.quien}"
            if (segundos % 5 == 0) {
                val i = Iphone.imagen
                Log.i("TVEspejo", "iphone: ${ancho}x$alto · ${i.mostrados.getAndSet(0) / 5} cuadros/s · retraso ${Iphone.retraso} ms · en cola ${i.dentro.get()} · perdidos ${i.perdidos.get()}")
            }
            main.postDelayed(this, 1000)
        }
    }

    override fun onKeyDown(code: Int, ev: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE || code == KeyEvent.KEYCODE_MEDIA_STOP) {
            if (Iphone.permitido) Iphone.cortar() else Iphone.negar()
            finish(); return true
        }
        return super.onKeyDown(code, ev)
    }
}
