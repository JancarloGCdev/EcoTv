package com.tvespejo

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Pantalla de la TV: guia paso a paso. Cada paso muestra si ya esta listo y
 * solo deja usar los botones que tienen sentido en ese momento.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1_500)
        }
    }

    private lateinit var step1: Step
    private lateinit var step2: Step
    private lateinit var step3: Step
    private lateinit var step4: Step

    private lateinit var btnA11y: View
    private lateinit var btnStart: View
    private lateinit var btnStop: View
    private lateinit var btnPin: View
    private lateinit var btnProfile: View
    private lateinit var btnRemote: TextView
    private lateinit var btnTsLogout: View
    private lateinit var rightTitle: TextView
    private lateinit var autoStart: Switch

    private lateinit var qr: ImageView
    private lateinit var qrHint: TextView
    private lateinit var urlLocal: TextView
    private lateinit var urlRemote: TextView
    private lateinit var pinView: TextView
    private lateinit var profileView: TextView
    private var qrFor: String? = null
    private var lastFocusTarget: View? = null

    /** Una tarjeta de paso: numero (o visto bueno), titulo, explicacion, estado y botones. */
    private inner class Step(number: Int, title: String, desc: String, val optional: Boolean = false,
                             private val stacked: Boolean = false) {
        val root = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = Ui.dp(context, 14f)
            setPadding(Ui.dp(context, 18f), p, p, p)
        }
        private val optionalStep = optional
        private val badge = FrameLayout(this@MainActivity)
        private val badgeNum = Ui.text(this@MainActivity, 18f, Color.WHITE, bold = true).apply {
            text = number.toString(); gravity = Gravity.CENTER
        }
        private val badgeCheck = ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.ic_check)
            val p = Ui.dp(context, 9f); setPadding(p, p, p, p)
        }
        private val titleView = Ui.text(this@MainActivity, 20f, Ui.TEXT, bold = true).apply { text = title }
        private val descView = Ui.text(this@MainActivity, 14f, Ui.DIM).apply { text = desc }
        val status = Ui.text(this@MainActivity, 14f, Ui.DIM, bold = true)
        val actions = LinearLayout(this@MainActivity).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }

        init {
            val size = Ui.dp(this@MainActivity, 40f)
            badge.addView(badgeNum, FrameLayout.LayoutParams(size, size))
            badge.addView(badgeCheck, FrameLayout.LayoutParams(size, size))
            root.addView(badge, LinearLayout.LayoutParams(size, size).apply {
                marginEnd = Ui.dp(this@MainActivity, 16f)
            })
            val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(titleView)
            texts.addView(descView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 2f) })
            texts.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 4f) })
            root.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            root.addView(actions)
        }

        fun addAction(v: View) {
            if (stacked) {
                // Botones uno debajo del otro, del mismo ancho.
                actions.addView(v, LinearLayout.LayoutParams(-1, -2).apply {
                    marginStart = Ui.dp(this@MainActivity, 12f)
                    if (actions.childCount > 0) topMargin = Ui.dp(this@MainActivity, 8f)
                })
            } else {
                actions.addView(v, LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = Ui.dp(this@MainActivity, 12f)
                })
            }
        }

        /** done: paso cumplido. current: es el paso que toca ahora. */
        fun render(done: Boolean, current: Boolean, statusText: String) {
            // Para no llenar la pantalla: la explicacion solo se ve en el paso que toca
            descView.visibility = if (current) View.VISIBLE else View.GONE
            badgeNum.visibility = if (done) View.GONE else View.VISIBLE
            badgeCheck.visibility = if (done) View.VISIBLE else View.GONE
            badge.background = Ui.circle(
                when {
                    done -> Ui.OK
                    current -> Ui.ACCENT
                    else -> Ui.LINE
                }
            )
            status.text = statusText
            status.setTextColor(
                when {
                    done -> Ui.OK
                    current -> Ui.WARN
                    else -> Ui.DIM
                }
            )
            root.background = if (current) Ui.rounded(this@MainActivity, Ui.CARD_ACTIVE, 20f, Ui.ACCENT, 2f)
                              else Ui.rounded(this@MainActivity, Ui.CARD, 20f)
            titleView.setTextColor(if (done || current) Ui.TEXT else Ui.DIM)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val padH = Ui.dp(this, 44f)
        val padV = Ui.dp(this, 26f)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ui.BG)
            setPadding(padH, padV, padH, padV)
        }

        // ----- Columna izquierda: pasos -----
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(Ui.text(this, 28f, Ui.TEXT, bold = true).apply { text = "TV Espejo" })
        left.addView(Ui.text(this, 15f, Ui.DIM).apply {
            text = "Mira y controla esta TV desde tu iPhone. Sigue los pasos en orden."
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MainActivity, 14f) })

        step1 = Step(1, "Activar el control",
            "Permite manejar la TV desde el iPhone: flechas, OK, atrás, inicio y texto.")
        btnA11y = Ui.button(this, "Abrir Accesibilidad", primary = true) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        step1.addAction(btnA11y)

        step2 = Step(2, "Compartir pantalla",
            "Deja la TV lista. La imagen solo se captura mientras la miras desde el celular.")
        btnStart = Ui.button(this, "Iniciar", primary = true) {
            Hub.start(this)
            handler.postDelayed({ refresh() }, 300)
        }
        btnStop = Ui.button(this, "Detener") {
            Hub.stop(this)
            handler.postDelayed({ refresh() }, 400)
        }
        step2.addAction(btnStart)
        step2.addAction(btnStop)

        step3 = Step(3, "Conectar el iPhone",
            "Escanea el código QR o abre la dirección en Safari. Entra con el PIN o con tu perfil.", stacked = true)
        btnPin = Ui.button(this, "Nuevo PIN") {
            Prefs.newPin(this)
            // Solo salen quienes entraron con el PIN; los que usan su perfil siguen conectados.
            StreamServer.current?.closePinSessions()
            qrFor = null
            refresh()
        }
        btnProfile = Ui.button(this, "Borrar perfil") { confirmDeleteProfile() }
        step3.addAction(btnPin)
        step3.addAction(btnProfile)

        step4 = Step(4, "Usar fuera de casa",
            "Desde cualquier lugar, sin registros: abre la página de TV Espejo en el iPhone y escribe el ID de la TV y tu contraseña.",
            optional = true, stacked = true)
        btnRemote = Ui.button(this, "Tailscale (avanzado)") { onRemoteButton() }
        btnTsLogout = Ui.button(this, "Salir de Tailscale") { confirmTailscaleLogout() }
        step4.addAction(btnRemote)
        step4.addAction(btnTsLogout)

        val gap = Ui.dp(this, 10f)
        for (s in listOf(step1, step2, step3, step4)) {
            left.addView(s.root, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = gap })
        }

        autoStart = Switch(this).apply {
            text = "  Iniciar solo al encender la TV"
            setTextColor(Ui.TEXT)
            textSize = 16f
            isChecked = Prefs.autoStart(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setAutoStart(this@MainActivity, on) }
            val p = Ui.dp(context, 12f); setPadding(p, p, p, p)
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused),
                    Ui.rounded(this@MainActivity, Ui.CARD_ACTIVE, 14f, Ui.ACCENT, 2f))
                addState(intArrayOf(), Ui.rounded(this@MainActivity, Color.TRANSPARENT, 14f))
            }
        }
        left.addView(autoStart, LinearLayout.LayoutParams(-2, -2))

        // Si algo no cabe, la columna se desplaza sola al mover el foco.
        val leftScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            addView(left)
        }
        root.addView(leftScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.45f).apply {
            marginEnd = Ui.dp(this@MainActivity, 32f)
        })

        // ----- Columna derecha: QR, PIN y direcciones -----
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.rounded(this@MainActivity, Ui.CARD, 24f)
            val p = Ui.dp(context, 22f); setPadding(p, p, p, p)
        }
        rightTitle = Ui.text(this, 20f, Ui.TEXT, bold = true).apply {
            text = "Conecta tu iPhone"; gravity = Gravity.CENTER
        }
        right.addView(rightTitle)
        val qrSize = Ui.dp(this, 150f)
        qr = ImageView(this).apply {
            background = Ui.rounded(this@MainActivity, Color.WHITE, 14f)
            val p = Ui.dp(context, 8f); setPadding(p, p, p, p)
        }
        right.addView(qr, LinearLayout.LayoutParams(qrSize, qrSize).apply {
            topMargin = Ui.dp(this@MainActivity, 12f)
        })
        qrHint = Ui.text(this, 14f, Ui.DIM).apply { gravity = Gravity.CENTER }
        right.addView(qrHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })

        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "PIN"; letterSpacing = 0.1f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 12f) })
        pinView = Ui.text(this, 34f, Ui.TEXT, bold = true).apply { letterSpacing = 0.25f }
        right.addView(pinView)
        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "EN CASA"; letterSpacing = 0.1f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })
        urlLocal = Ui.text(this, 18f, Ui.TEXT, bold = true)
        right.addView(urlLocal)
        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "FUERA DE CASA"; letterSpacing = 0.1f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })
        urlRemote = Ui.text(this, 16f, Ui.TEXT)
        right.addView(urlRemote)
        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "PERFIL (USUARIO Y CONTRASEÑA)"; letterSpacing = 0.1f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })
        profileView = Ui.text(this, 16f, Ui.TEXT)
        right.addView(profileView)

        root.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        lastFocusTarget = null
        handler.post(refresher)
        askAudioOnce()
    }

    private var askedAudio = false

    /** Permiso para mandar el sonido de la TV al celular (se pide una vez al abrir). */
    private fun askAudioOnce() {
        if (askedAudio || Build.VERSION.SDK_INT < 29) return
        askedAudio = true
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 7)
        }
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        super.onPause()
    }

    private fun refresh() {
        val control = ControlService.instance != null
        val running = Hub.running
        val clients = StreamServer.clientCount
        val ips = localIps()
        val localIp = ips.firstOrNull { !isTailscaleIp(it) }
        val tsIp = ips.firstOrNull { isTailscaleIp(it) }
        val remote = RemoteAccess.state
        val pin = Prefs.pin(this)

        // Paso que toca ahora: el primero sin cumplir.
        val current = when {
            !control -> 1
            !running -> 2
            clients == 0 -> 3
            else -> 0
        }

        step1.render(control, current == 1,
            if (control) "Listo: el control está activo"
            else "Pendiente: activa «TV Espejo (control remoto)» en Accesibilidad")
        Ui.setUsable(btnA11y, !control)

        step2.render(running, current == 2,
            when {
                CaptureService.capturing -> "Alguien está mirando ahora"
                running -> "Lista: se captura solo cuando miras desde el celular"
                else -> "Detenida"
            })
        Ui.setUsable(btnStart, !running)
        Ui.setUsable(btnStop, running)

        step3.render(clients > 0, current == 3,
            when {
                !running -> "Primero comparte la pantalla (paso 2)"
                clients == 1 -> "1 dispositivo conectado"
                clients > 1 -> "$clients dispositivos conectados"
                else -> "Esperando conexión"
            })
        Ui.setUsable(btnPin, running)
        val account = Auth.accountUser(this)
        Ui.setUsable(btnProfile, account != null)

        val remoteOn = Prefs.remote(this)
        val needsScan = remote.state == "login" || remote.state == "enable"
        val p2p = P2PAccess.state
        val p2pId = Prefs.formatId(Prefs.p2pId(this))
        step4.render(p2p.state == "online" || remote.state == "running", needsScan,
            when {
                // Mientras se configura Tailscale, sus pasos van primero.
                remote.state == "login" -> "Tailscale: escanea el código e inicia sesión"
                remote.state == "enable" -> "Tailscale: escanea el código para activar HTTPS y Funnel"
                remote.state == "starting" -> "Conectando con Tailscale…"
                remote.state == "error" -> "Tailscale: " + (remote.msg ?: "error")
                !running -> "Primero comparte la pantalla (paso 2)"
                account == null -> "Crea tu perfil (paso 3): su contraseña protege la entrada desde fuera"
                Auth.p2pKey(this) == null -> "Vuelve a guardar tu perfil desde el iPhone para activar el ID"
                p2p.state == "online" -> "Listo. ID de esta TV: $p2pId" +
                    (if (p2p.peers > 0) " · conectado ahora" else "")
                p2p.state == "error" -> p2p.msg ?: "Error"
                else -> "Conectando…"
            })
        btnRemote.text = when {
            remote.state == "error" -> "Reintentar Tailscale"
            remoteOn -> "Desactivar Tailscale"
            else -> "Tailscale (avanzado)"
        }
        Ui.setUsable(btnRemote, RemoteAccess.available(this))
        Ui.setUsable(btnTsLogout, remoteOn && remote.state in setOf("running", "enable"))

        // Panel derecho
        pinView.text = pin
        profileView.text = account ?: "Sin perfil: créalo desde el iPhone"
        profileView.setTextColor(if (account != null) Ui.TEXT else Ui.DIM)
        urlLocal.text = localIp?.let { "http://$it:$PORT" } ?: "Sin red"
        val lines = mutableListOf<String>()
        if (p2p.state == "online") {
            lines += "ID $p2pId"
            lines += Prefs.P2P_PAGE.removePrefix("https://").removeSuffix("/")
        }
        remote.url?.let { lines += it }
        if (remote.url == null && tsIp != null) lines += "http://$tsIp:$PORT (app Tailscale)"
        urlRemote.text = if (lines.isEmpty()) "Pendiente (paso 4)" else lines.joinToString("\n")
        urlRemote.setTextColor(if (lines.isEmpty()) Ui.DIM else Ui.TEXT)

        val qrIp = localIp ?: tsIp
        // Mientras Tailscale pide un paso, el codigo de la derecha es para ese paso.
        val scanUrl = if (remote.state == "login") remote.authUrl
                      else if (remote.state == "enable") remote.enableUrl else null
        if (scanUrl != null) {
            if (scanUrl != qrFor) {
                qr.setImageBitmap(makeQr(scanUrl))
                qrFor = scanUrl
            }
            qr.alpha = 1f
            rightTitle.text = if (remote.state == "login") "Inicia sesión en Tailscale" else "Activa HTTPS y Funnel"
            qrHint.text = "Escanéalo con el iPhone (paso 4)"
        } else if (running && qrIp != null) {
            rightTitle.text = "Conecta tu iPhone"
            val url = "http://$qrIp:$PORT/?pin=$pin"
            if (url != qrFor) {
                qr.setImageBitmap(makeQr(url))
                qrFor = url
            }
            qr.alpha = 1f
            qrHint.text = "Apunta la cámara del iPhone a este código"
        } else {
            rightTitle.text = "Conecta tu iPhone"
            qr.setImageDrawable(null)
            qrFor = null
            qr.alpha = 0.25f
            qrHint.text = if (!running) "Comparte la pantalla (paso 2) para ver el código" else "Conecta la TV a la red"
        }

        // Llevar el foco al boton del paso que toca (solo si cambio).
        // Nunca se lleva el foco a "Detener": un OK sin querer cortaria la transmision.
        val target = when {
            current == 1 -> btnA11y
            current == 2 -> btnStart
            current == 3 -> btnPin
            else -> autoStart
        }
        if (target != null && target !== lastFocusTarget) {
            target.requestFocus()
            lastFocusTarget = target
        } else if (currentFocus == null || currentFocus?.isEnabled == false) {
            listOf(btnA11y, btnStart, btnPin, btnRemote, autoStart, btnStop)
                .firstOrNull { it.isEnabled }?.requestFocus()
        }
    }

    private fun confirmDeleteProfile() {
        val user = Auth.accountUser(this) ?: return
        AlertDialog.Builder(this)
            .setTitle("¿Borrar el perfil «$user»?")
            .setMessage("Los iPhone que entraban con usuario y contraseña se desconectarán y tendrán que usar el PIN.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ ->
                Auth.clearAccount(this)
                StreamServer.current?.closeTokenSessions("profile")
                refresh()
            }
            .show()
    }

    private fun onRemoteButton() {
        val st = RemoteAccess.state.state
        when {
            st == "error" -> { RemoteAccess.disable(this); RemoteAccess.enable(this) }
            Prefs.remote(this) -> RemoteAccess.disable(this)
            else -> RemoteAccess.enable(this)
        }
        handler.postDelayed({ refresh() }, 300)
    }

    private fun confirmTailscaleLogout() {
        AlertDialog.Builder(this)
            .setTitle("¿Salir de Tailscale?")
            .setMessage("La TV dejará de estar disponible fuera de casa. Para volver a usarla así, tendrás que iniciar sesión otra vez (puede ser con otra cuenta).")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Salir") { _, _ ->
                RemoteAccess.logout(this)
                refresh()
            }
            .show()
    }

    private fun makeQr(text: String): Bitmap {
        val size = 512
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            px[y * size + x] = if (m[x, y]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565)
    }
}
