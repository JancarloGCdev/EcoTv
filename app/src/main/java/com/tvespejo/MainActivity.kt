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
    private lateinit var rightTitle: TextView
    private lateinit var autoStart: Switch
    private lateinit var approveNew: Switch
    private lateinit var btnInbox: android.widget.Button

    private lateinit var qr: ImageView
    private lateinit var qrHint: TextView
    private lateinit var urlLocal: TextView
    private lateinit var urlRemote: TextView
    private lateinit var pinView: TextView
    private lateinit var profileView: TextView
    private lateinit var accessList: LinearLayout
    private var accessShown: String? = null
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
        val glow = Ui.dp(this, Glow.SPREAD_DP)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Ui.BG)
            // La columna izquierda pone su propio margen, para que quepa la luz del foco.
            setPadding(padH - glow, padV, padH, padV)
        }

        // ----- Columna izquierda: pasos -----
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo_eco)
            contentDescription = "Eco"
            adjustViewBounds = true
        }, LinearLayout.LayoutParams(-2, Ui.dp(this, 32f)).apply { bottomMargin = Ui.dp(this@MainActivity, 8f) })
        left.addView(Ui.text(this, 15f, Ui.DIM).apply {
            text = "Mira y controla esta TV desde tu celular. Sigue los pasos en orden."
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MainActivity, 14f) })

        step1 = Step(1, "Activar el control",
            "Pulsa el botón, baja casi al final de la lista, entra a «Eco (control remoto)» y actívalo. Eco vuelve sola.")
        btnA11y = Ui.button(this, "Abrir Accesibilidad", primary = true) {
            ControlService.setupUntil = System.currentTimeMillis() + 10 * 60_000L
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

        step3 = Step(3, "Conectar el celular",
            "Escanea el código QR o abre la dirección en el navegador. Entra con el PIN o con tu perfil.", stacked = true)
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
            "Desde cualquier lugar, sin registros: abre la página de Eco en el celular y escribe el ID de la TV y tu contraseña.",
            optional = true, stacked = true)

        val gap = Ui.dp(this, 10f)
        for (s in listOf(step1, step2, step3, step4)) {
            left.addView(s.root, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = gap })
        }

        autoStart = Switch(this).apply {
            text = "Iniciar con la TV  "
            setTextColor(Ui.TEXT)
            textSize = 15f
            isSingleLine = true
            isChecked = Prefs.autoStart(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setAutoStart(this@MainActivity, on) }
            val p = Ui.dp(context, 12f); setPadding(p, p, p, p)
            Ui.focusable(this, Color.TRANSPARENT, 14f)
        }
        // Bandeja de mensajes e inicio automático: a la derecha, siempre a la vista.
        val extras = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        btnInbox = Ui.button(this, "Mensajes") { startActivity(Intent(this, InboxActivity::class.java)) }
            .apply { isSingleLine = true }
        btnInbox.setPadding(Ui.dp(this, 8f), btnInbox.paddingTop, Ui.dp(this, 8f), btnInbox.paddingBottom)
        extras.addView(btnInbox, LinearLayout.LayoutParams(0, -2, 1f))
        extras.addView(autoStart, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 10f) })
        approveNew = Switch(this).apply {
            text = "  Aprobar en la TV los equipos nuevos (aunque sepan la contraseña)"
            setTextColor(Ui.TEXT)
            textSize = 16f
            isChecked = Approvals.requireNew(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Approvals.setRequireNew(this@MainActivity, on) }
            val p = Ui.dp(context, 12f); setPadding(p, p, p, p)
            Ui.focusable(this, Color.TRANSPARENT, 14f)
        }
        left.addView(approveNew, LinearLayout.LayoutParams(-2, -2))

        // Si algo no cabe, la columna se desplaza sola al mover el foco.
        val leftScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            clipToPadding = false
            setPadding(glow, 0, glow, 0)
            left.setPadding(0, 0, 0, glow)
            // Al bajar, lo enfocado queda con aire y los bordes se desvanecen.
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(Ui.dp(context, 28f))
            addView(left)
        }
        root.addView(leftScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.55f).apply {
            marginEnd = Ui.dp(this@MainActivity, 32f) - glow
        })

        // ----- Columna derecha: QR, PIN y direcciones -----
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.rounded(this@MainActivity, Ui.CARD, 24f)
            val p = Ui.dp(context, 20f); setPadding(p, Ui.dp(context, 16f), p, Ui.dp(context, 16f))
        }
        rightTitle = Ui.text(this, 20f, Ui.TEXT, bold = true).apply {
            text = "Conecta tu celular"; gravity = Gravity.CENTER
        }
        right.addView(rightTitle)
        val qrSize = Ui.dp(this, 112f)
        qr = ImageView(this).apply {
            background = Ui.rounded(this@MainActivity, Color.WHITE, 14f)
            val p = Ui.dp(context, 8f); setPadding(p, p, p, p)
        }
        // El QR y el PIN van lado a lado: deja sitio para la lista de equipos.
        val qrRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        qrRow.addView(qr, LinearLayout.LayoutParams(qrSize, qrSize))
        val pinCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pinCol.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "PIN"; letterSpacing = 0.1f })
        pinView = Ui.text(this, 32f, Ui.TEXT, bold = true).apply { letterSpacing = 0.1f; isSingleLine = true }
        pinCol.addView(pinView)
        qrHint = Ui.text(this, 14f, Ui.DIM)
        pinCol.addView(qrHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 4f) })
        qrRow.addView(pinCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = Ui.dp(this@MainActivity, 18f) })
        right.addView(qrRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 12f) })

        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "EN CASA"; letterSpacing = 0.1f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })
        urlLocal = Ui.text(this, 18f, Ui.TEXT, bold = true)
        right.addView(urlLocal)
        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "FUERA DE CASA"; letterSpacing = 0.1f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })
        urlRemote = Ui.text(this, 16f, Ui.TEXT)
        right.addView(urlRemote)
        profileView = Ui.text(this, 13f, Ui.DIM).apply { letterSpacing = 0.1f; isSingleLine = true }
        right.addView(profileView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 8f) })
        accessList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        right.addView(accessList, LinearLayout.LayoutParams(-1, -2))

        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        rightCol.addView(right, LinearLayout.LayoutParams(-1, -2))
        rightCol.addView(extras, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 14f) })
        root.clipChildren = false
        root.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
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

    private class Access(val name: String, var count: Int, var online: Boolean, var last: Long)

    /** Equipos que pueden entrar (los guardados con el perfil) y los que están dentro ahora con el PIN. */
    private fun renderAccess(hasProfile: Boolean) {
        val now = StreamServer.current?.onlineNow().orEmpty()
        val onlineIds = now.mapNotNull { it.first }.toSet()
        val byName = LinkedHashMap<String, Access>()
        fun add(name: String, online: Boolean, last: Long) {
            val a = byName.getOrPut(name.ifEmpty { "Equipo sin nombre" }) { Access(name.ifEmpty { "Equipo sin nombre" }, 0, false, 0) }
            a.count++; a.online = a.online || online; a.last = maxOf(a.last, last)
        }
        for (d in Auth.devices(this)) add(d.optString("n"), d.optString("id") in onlineIds, d.optLong("l"))
        for ((id, name) in now) if (id == null) add("$name (con PIN)", true, System.currentTimeMillis())
        val all = byName.values.sortedWith(compareByDescending<Access> { it.online }.thenByDescending { it.last })
        val rows = all.take(if (all.size > MAX_ACCESS) MAX_ACCESS - 1 else MAX_ACCESS)
            .map { Triple(if (it.count > 1) "${it.name}  ×${it.count}" else it.name, it.online, if (it.online) "ahora" else ago(it.last)) }
        val rest = all.size - rows.size

        val key = "$hasProfile|$rest|$rows"
        if (key == accessShown) return
        accessShown = key
        accessList.removeAllViews()
        fun line(text: String, online: Boolean?, right: String) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(context, 4f), 0, 0) }
            if (online != null) row.addView(View(this).apply { background = Ui.circle(if (online) Ui.OK else Ui.LINE) },
                LinearLayout.LayoutParams(Ui.dp(this, 8f), Ui.dp(this, 8f)).apply { marginEnd = Ui.dp(this@MainActivity, 9f) })
            row.addView(Ui.text(this, 15f, if (online == null) Ui.DIM else Ui.TEXT).apply {
                this.text = text; maxLines = if (online == null) 2 else 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (right.isNotEmpty()) row.addView(Ui.text(this, 13f, if (online == true) Ui.OK else Ui.DIM).apply { this.text = right },
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 8f) })
            accessList.addView(row)
        }
        for ((n, on, t) in rows) line(n, on, t)
        if (rest > 0) line("y $rest más: míralos todos desde el celular", null, "")
        if (all.isEmpty()) line(if (hasProfile) "Todavía ningún equipo guardado" else "Sin perfil: créalo desde el celular", null, "")
    }

    private fun ago(at: Long): String {
        val m = (System.currentTimeMillis() - at) / 60_000
        return when {
            m < 2 -> "hace un momento"
            m < 60 -> "hace $m min"
            m < 60 * 24 -> "hace ${m / 60} h"
            m < 60 * 24 * 2 -> "ayer"
            else -> "hace ${m / (60 * 24)} días"
        }
    }

    private fun refresh() {
        val unread = Inbox.unread(this)
        btnInbox.text = if (unread == 0) "Mensajes" else "Mensajes · $unread"
        val req = Approvals.requireNew(this)
        if (approveNew.isChecked != req) approveNew.isChecked = req
        val control = ControlService.instance != null
        val running = Hub.running
        val clients = StreamServer.clientCount
        val ips = localIps()
        val localIp = ips.firstOrNull { !isTailscaleIp(it) }
        val tsIp = ips.firstOrNull { isTailscaleIp(it) }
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
            else "Pendiente: activa «Eco (control remoto)» en Accesibilidad")
        Ui.setUsable(btnA11y, !control)

        step2.render(running, current == 2,
            when {
                CaptureService.capturing && Hub.watching() -> "Alguien está mirando ahora"
                CaptureService.capturing -> "Lista: la captura queda activa para no pedir permiso cada vez"
                running && Hub.captureAutoAllowed(this) -> "Lista: se captura solo cuando miras desde el celular"
                running -> "Acepta en la TV el aviso para compartir la pantalla"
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

        val p2p = P2PAccess.state
        val p2pId = Prefs.formatId(Prefs.p2pId(this))
        step4.render(p2p.state == "online", false,
            when {
                !running -> "Primero comparte la pantalla (paso 2)"
                account == null -> "Crea tu perfil (paso 3): su contraseña protege la entrada desde fuera"
                Auth.p2pKey(this) == null -> "Vuelve a guardar tu perfil desde el celular para activar el ID"
                p2p.state == "online" -> "Listo. ID de esta TV: $p2pId" +
                    (if (p2p.peers > 0) " · conectado ahora" else "")
                p2p.state == "error" -> p2p.msg ?: "Error"
                else -> "Conectando…"
            })

        // Panel derecho
        pinView.text = pin
        profileView.text = if (account != null) "TIENEN ACCESO · PERFIL «$account»" else "TIENEN ACCESO"
        renderAccess(account != null)
        urlLocal.text = localIp?.let { "http://$it:$PORT" } ?: "Sin red"
        val page = Prefs.P2P_PAGE.removePrefix("https://").removeSuffix("/")
        val ready = p2p.state == "online"
        urlRemote.text = when {
            ready -> "ID $p2pId\n$page"
            account == null -> "ID $p2pId · crea tu perfil (paso 3)"
            else -> "ID $p2pId · conectando…"
        }
        urlRemote.setTextColor(if (ready) Ui.TEXT else Ui.DIM)

        val qrIp = localIp ?: tsIp
        if (running && qrIp != null) {
            rightTitle.text = "Conecta tu celular"
            val url = "http://$qrIp:$PORT/?pin=$pin"
            if (url != qrFor) {
                qr.setImageBitmap(makeQr(url))
                qrFor = url
            }
            qr.alpha = 1f
            qrHint.text = "Apunta la cámara del celular a este código"
        } else {
            rightTitle.text = "Conecta tu celular"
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
            listOf(btnA11y, btnStart, btnPin, autoStart, btnStop)
                .firstOrNull { it.isEnabled }?.requestFocus()
        }
    }

    private fun confirmDeleteProfile() {
        val user = Auth.accountUser(this) ?: return
        AlertDialog.Builder(this)
            .setTitle("¿Borrar el perfil «$user»?")
            .setMessage("Los celulares que entraban con usuario y contraseña se desconectarán y tendrán que usar el PIN.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ ->
                Auth.clearAccount(this)
                StreamServer.current?.closeTokenSessions("profile")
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

    private companion object {
        /** Renglones de la lista de equipos que caben en la tarjeta. */
        const val MAX_ACCESS = 4
    }
}
