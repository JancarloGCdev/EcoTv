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
            handler.postDelayed(this, 800)
        }
    }

    private lateinit var step1: Step
    private lateinit var step2: Step
    private lateinit var step3: Step

    private lateinit var btnA11y: View
    private lateinit var btnStart: View
    private lateinit var btnStop: View
    private lateinit var btnForever: android.widget.Button
    private lateinit var btnPin: View
    private lateinit var btnProfile: View
    private lateinit var rightTitle: TextView
    private lateinit var autoStart: Switch
    private lateinit var approveNew: Switch
    private lateinit var intro: View
    private lateinit var shareCard: View
    private lateinit var shareText: TextView
    private lateinit var btnInbox: android.widget.Button
    private lateinit var updateCard: LinearLayout
    private lateinit var updateTitle: TextView
    private lateinit var updateText: TextView
    private lateinit var btnUpdate: android.widget.Button
    private var justUpdated = false

    private lateinit var qr: QrSeguro
    private lateinit var idView: TextView
    private lateinit var rightScroll: ScrollView
    private var sinP2pDesde = 0L
    private lateinit var qrHint: TextView
    private lateinit var urlLocal: TextView
    private lateinit var urlRemote: TextView
    private lateinit var pinView: TextView
    private lateinit var profileView: TextView
    private lateinit var accessList: LinearLayout
    private var accessShown: String? = null
    private var qrFor: String? = null
    private var lastFocusTarget: View? = null

    /**
     * Pantalla con poco espacio (TV con otra densidad o letra grande en Ajustes):
     * los botones de cada paso van debajo del texto y todo se puede desplazar.
     */
    private val compact by lazy {
        val c = resources.configuration
        c.screenWidthDp / maxOf(c.fontScale, 1f) < 900
    }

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
            val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(titleView)
            texts.addView(descView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 2f) })
            texts.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 4f) })
            if (compact) {
                // Poco espacio: número y texto arriba, botones en fila debajo.
                root.orientation = LinearLayout.VERTICAL
                root.gravity = Gravity.START
                actions.orientation = LinearLayout.HORIZONTAL
                val head = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
                head.addView(badge, LinearLayout.LayoutParams(size, size).apply { marginEnd = Ui.dp(this@MainActivity, 14f) })
                head.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                root.addView(head, LinearLayout.LayoutParams(-1, -2))
                root.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 10f) })
            } else {
                root.addView(badge, LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = Ui.dp(this@MainActivity, 16f)
                })
                root.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                root.addView(actions)
            }
        }

        fun addAction(v: View) {
            if (stacked && !compact) {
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
            // Lo que ya está listo ocupa menos.
            val v = Ui.dp(this@MainActivity, if (done) 8f else 14f)
            root.setPadding(root.paddingLeft, v, root.paddingRight, v)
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
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo_calco)
            contentDescription = "Calco"
            adjustViewBounds = true
        }, LinearLayout.LayoutParams(-2, Ui.dp(this, 54f)).apply { bottomMargin = Ui.dp(this@MainActivity, 2f) })
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(Ui.text(this, 14f, Ui.DIM).apply { text = "Versión ${BuildInfo.version(context)}"; isSingleLine = true },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(this@MainActivity, 14f) })
        head.addView(Ui.smallButton(this, "Privacidad y licencias") { startActivity(Intent(this, LegalActivity::class.java)) },
            LinearLayout.LayoutParams(-2, -2))
        left.clipChildren = false
        left.addView(head, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MainActivity, 4f) })
        intro = Ui.text(this, 15f, Ui.DIM).apply {
            text = "Mira y controla esta TV desde tu celular. Sigue los pasos en orden."
        }
        left.addView(intro, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MainActivity, 14f) })

        left.addView(updateRow(), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MainActivity, 10f) })

        shareCard = shareRow()
        left.addView(shareCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = Ui.dp(this@MainActivity, 10f) })

        step1 = Step(1, "Activar el control",
            "Pulsa el botón, baja casi al final de la lista, entra a «Calco (control remoto)» y actívalo. Calco vuelve automáticamente.")
        btnA11y = Ui.button(this, "Abrir Accesibilidad", primary = true) { explainControl() }
        step1.addAction(btnA11y)

        step2 = Step(2, "Ver la TV en el celular",
            "Deja la TV lista. La imagen solo se captura mientras la miras desde el celular.", stacked = true)
        btnStart = Ui.button(this, "Iniciar", primary = true) {
            Hub.start(this)
            handler.postDelayed({ refresh() }, 300)
        }
        btnStop = Ui.button(this, "Detener") {
            Hub.stop(this)
            handler.postDelayed({ refresh() }, 400)
        }
        // Instalada sin PC: deja el permiso fijo para que no vuelva a preguntar al encender.
        btnForever = Ui.button(this, "No preguntar más", primary = true) { askForever() }
        step2.addAction(btnStart)
        step2.addAction(btnForever)
        step2.addAction(btnStop)

        btnPin = Ui.smallButton(this, "Nuevo PIN") {
            Prefs.newPin(this)
            // Solo salen quienes entraron con el PIN; los que usan su perfil siguen conectados.
            StreamServer.current?.closePinSessions()
            qrFor = null
            refresh()
        }
        btnProfile = Ui.smallButton(this, "Borrar") { confirmDeleteProfile() }
            .apply { contentDescription = "Borrar perfil" }

        step3 = Step(3, "Entrar sin el código QR",
            "En casa o fuera, sin registros: abre la página de Calco en el celular y escribe el ID de la TV y tu contraseña.",
            optional = true, stacked = true)

        val gap = Ui.dp(this, 10f)
        for (s in listOf(step1, step2, step3)) {
            left.addView(s.root, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = gap })
        }

        autoStart = Switch(this).apply {
            text = "Iniciar con la TV  "
            setTextColor(Ui.TEXT)
            textSize = 15f
            isSingleLine = true
            Ui.styleSwitch(this)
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
            .apply {
                maxLines = 1; setHorizontallyScrolling(false)
                if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(12, 18, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
        btnInbox.setPadding(Ui.dp(this, 8f), btnInbox.paddingTop, Ui.dp(this, 8f), btnInbox.paddingBottom)
        if (compact) {
            extras.orientation = LinearLayout.VERTICAL
            extras.gravity = Gravity.START
            extras.addView(btnInbox, LinearLayout.LayoutParams(-1, -2))
            extras.addView(autoStart, LinearLayout.LayoutParams(-2, -2).apply { topMargin = Ui.dp(this@MainActivity, 6f) })
        } else {
            extras.addView(btnInbox, LinearLayout.LayoutParams(0, -2, 1f))
            extras.addView(autoStart, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 10f) })
        }
        approveNew = Switch(this).apply {
            Ui.styleSwitch(this)
            text = "Aprobar en la TV cada equipo nuevo"
            setTextColor(Ui.TEXT)
            textSize = 16f
            isChecked = Approvals.requireNew(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Approvals.setRequireNew(this@MainActivity, on) }
            val p = Ui.dp(context, 12f); setPadding(p, p, p, p)
            Ui.focusable(this, Color.TRANSPARENT, 14f)
        }
        left.addView(approveNew, LinearLayout.LayoutParams(-1, -2))

        // Si algo no cabe, la columna se desplaza sola al mover el foco.
        val leftScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            clipToPadding = false
            setPadding(glow, glow, glow, 0)
            left.setPadding(0, 0, 0, glow)
            // Al bajar, lo enfocado queda con aire y los bordes se desvanecen.
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(Ui.dp(context, 28f))
            addView(left)
        }
        root.addView(leftScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.55f).apply {
            marginEnd = Ui.dp(this@MainActivity, 32f) - glow
            topMargin = -glow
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
        qrHint = Ui.text(this, 14f, Ui.DIM).apply { gravity = Gravity.CENTER }
        right.addView(qrHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 2f) })
        val qrSize = Ui.dp(this, if (compact) 108f else 128f)
        qr = QrSeguro(this)
        val qrCaja = android.widget.FrameLayout(this).apply {
            background = Ui.rounded(this@MainActivity, Color.WHITE, 14f)
            val p = Ui.dp(context, 7f); setPadding(p, p, p, p)
            addView(qr, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        // El QR y el ID van lado a lado: deja sitio para la lista de equipos.
        val qrRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        qrRow.addView(qrCaja, LinearLayout.LayoutParams(qrSize, qrSize))
        // Una línea sin desplazamiento horizontal: así el tamaño se ajusta solo si no cabe.
        fun linea(max: Int, min: Int) = Ui.text(this, max.toFloat(), Ui.TEXT, bold = true).apply {
            maxLines = 1; setHorizontallyScrolling(false)
            if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(min, max, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        val idCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        idCol.addView(Ui.text(this, 13f, Ui.DIM).apply { text = if (compact) "ID" else "ID DE ESTA TV"; letterSpacing = 0.1f; maxLines = 1 })
        idView = linea(26, 9)
        idCol.addView(idView, LinearLayout.LayoutParams(-1, Ui.dp(this, 36f)))
        urlRemote = linea(14, 7).apply { typeface = Ui.text(context, 14f, Ui.TEXT).typeface }
        idCol.addView(urlRemote, LinearLayout.LayoutParams(-1, Ui.dp(this, 22f)))
        qrRow.addView(idCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = Ui.dp(this@MainActivity, 16f) })
        right.addView(qrRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 12f) })

        // El respaldo, más discreto: esa dirección va sin cifrar.
        right.addView(Ui.text(this, 13f, Ui.DIM).apply { text = "SIN INTERNET, EN EL MISMO WIFI"; letterSpacing = 0.04f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 12f) })
        val pinRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        urlLocal = linea(16, 8)
        right.addView(urlLocal, LinearLayout.LayoutParams(-1, Ui.dp(this, 24f)))
        pinView = linea(16, 8)
        pinRow.addView(pinView, LinearLayout.LayoutParams(0, Ui.dp(this, 24f), 1f))
        // Con letra grande el botón se corta: menos margen a los lados.
        if (compact) Ui.dp(this, 8f).let { p -> btnPin.setPadding(p, 0, p, 0) }
        pinRow.addView(btnPin, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 10f) })
        right.addView(pinRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 2f) })
        profileView = Ui.text(this, 13f, Ui.DIM).apply {
            letterSpacing = 0.1f; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val profileRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        profileRow.addView(profileView, LinearLayout.LayoutParams(0, -2, 1f))
        profileRow.addView(btnProfile, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 10f) })
        right.addView(profileRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 4f) })
        // El brillo del foco no se recorta dentro de la tarjeta.
        for (g in listOf(right, pinRow)) { g.clipChildren = false; g.clipToPadding = false }
        accessList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        right.addView(accessList, LinearLayout.LayoutParams(-1, -2))

        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; clipChildren = false; gravity = Gravity.CENTER_VERTICAL
        }
        rightCol.addView(right, LinearLayout.LayoutParams(-1, -2))
        rightCol.addView(extras, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 14f) })
        root.clipChildren = false
        // Si no cabe (pantalla pequeña o letra grande), la columna se desplaza con el foco.
        rightScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            clipToPadding = false
            clipChildren = false
            setPadding(glow, 0, glow, glow)
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(Ui.dp(context, 24f))
            addView(rightCol)
        }
        root.setPadding(root.paddingLeft, root.paddingTop, padH - glow, root.paddingBottom)
        root.addView(rightScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)
    }

    /** Aviso de version nueva, con su boton. Solo se ve cuando hace falta. */
    private fun updateRow(): View {
        updateTitle = Ui.text(this, 20f, Ui.TEXT, bold = true)
        updateText = Ui.text(this, 14f, Ui.DIM)
        btnUpdate = Ui.button(this, "Actualizar", primary = true) { startUpdate() }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(updateTitle)
        texts.addView(updateText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(this@MainActivity, 2f) })
        updateCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false; clipToPadding = false
            background = Ui.rounded(context, Ui.CARD_ACTIVE, 20f)
            val p = Ui.dp(context, 14f); setPadding(Ui.dp(context, 18f), p, p, p)
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            addView(btnUpdate, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(this@MainActivity, 12f) })
            visibility = View.GONE
        }
        return updateCard
    }

    private fun renderUpdate() {
        val v = Updater.available(this)
        updateCard.visibility = if (v != null || justUpdated) View.VISIBLE else View.GONE
        btnUpdate.visibility = if (v != null) View.VISIBLE else View.GONE
        updateText.setTextColor(Ui.DIM)
        if (v == null) {
            updateTitle.text = "Calco está al día"
            updateText.text = "Eco ahora se llama Calco. Tienes la versión ${BuildInfo.version(this)}; tu perfil y tus datos siguen igual."
            return
        }
        val error = Updater.error
        when (Updater.step) {
            Updater.Step.DOWNLOADING -> {
                updateTitle.text = "Descargando Calco $v"
                updateText.text = "Al terminar, en el aviso de Android elige «Actualizar»."
                btnUpdate.text = "${Updater.percent} %"
            }
            Updater.Step.INSTALLING -> {
                updateTitle.text = "Instalando Calco $v"
                updateText.text = "En el aviso de Android elige «Actualizar». Se cierra y vuelve automáticamente."
                btnUpdate.text = "Espera…"
            }
            Updater.Step.IDLE -> {
                updateTitle.text = "Hay una versión nueva: Calco $v"
                updateText.text = error ?: "Conservas tu perfil y tus datos."
                if (error != null) updateText.setTextColor(Ui.WARN)
                btnUpdate.text = if (error != null) "Reintentar" else "Actualizar"
            }
        }
    }

    private fun startUpdate() {
        if (Updater.canInstall(this)) {
            Updater.install(this)
            refresh()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Deja que Calco se actualice")
            .setMessage("Android pide un permiso para que Calco pueda instalar su versión nueva. Solo se da una vez:\n\n" +
                "1. Pulsa «Continuar».\n" +
                "2. Activa el interruptor de Calco.\n" +
                "3. Pulsa Atrás para volver: la actualización empieza sola.\n\n" +
                "Calco solo lo usa para actualizarse, y siempre cuando tú lo pides.")
            .setNegativeButton("Ahora no", null)
            .setPositiveButton("Continuar") { _, _ ->
                Updater.setWaitingPermission(this, true)
                val own = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:$packageName"))
                try { startActivity(own) } catch (_: Exception) {
                    try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                    }
                }
            }
            .show()
            .getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        intent = i
    }

    /** Sigue la actualizacion que quedo a medias, o la que se pidio desde el celular. */
    private fun resumeUpdate() {
        justUpdated = Updater.justUpdated(this) || justUpdated
        Updater.check(this, 10 * 60_000L)
        Updater.backFromInstaller()
        val asked = intent?.getBooleanExtra("update", false) == true
        intent?.removeExtra("update")
        val waiting = Updater.waitingPermission(this)
        Updater.setWaitingPermission(this, false)
        if (Updater.available(this) == null) return
        if (asked || (waiting && Updater.canInstall(this))) startUpdate()
    }

    override fun onResume() {
        super.onResume()
        lastFocusTarget = null
        resumeUpdate()
        if (!Hub.running && ControlService.instance != null && Prefs.autoStart(this)) Hub.start(this)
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
        justUpdated = false
        handler.removeCallbacks(refresher)
        P2PAccess.qrFin()
        qr.poner(null); qrFor = null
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

    /** Arriba y a la vista: cómo mostrar en esta TV la pantalla de otro equipo. */
    private fun shareRow() = LinearLayout(this).apply {
        val c = this@MainActivity
        gravity = Gravity.CENTER_VERTICAL
        background = Ui.rounded(c, Color.parseColor("#17336B"), 20f)
        setPadding(Ui.dp(c, 18f), Ui.dp(c, 14f), Ui.dp(c, 10f), Ui.dp(c, 14f))
        addView(ImageView(c).apply {
            setImageResource(R.drawable.ic_duplicar)
            background = Ui.rounded(c, Ui.ACCENT, 13f)
            val p = Ui.dp(c, 9f); setPadding(p, p, p, p)
        }, LinearLayout.LayoutParams(Ui.dp(c, 44f), Ui.dp(c, 44f)).apply { marginEnd = Ui.dp(c, 14f) })
        val t = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        t.addView(Ui.text(c, 20f, Ui.TEXT, bold = true).apply { text = "Muestra tu iPhone, iPad o Mac aquí" })
        shareText = Ui.text(c, 14f, Color.parseColor("#C9D8F5"))
        t.addView(shareText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = Ui.dp(c, 2f) })
        addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        addView(Switch(c).apply {
            Ui.styleSwitch(this)
            contentDescription = "Recibir la pantalla de iPhone, iPad y Mac"
            isChecked = Iphone.encendido(c)
            setOnCheckedChangeListener { _, on -> Iphone.encender(c, on); renderShare() }
            val p = Ui.dp(c, 10f); setPadding(p, p, p, p)
            Ui.focusable(this, Color.TRANSPARENT, 14f)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = Ui.dp(c, 10f) })
    }

    private fun renderShare() {
        shareText.text = if (Iphone.encendido(this)) "En «Duplicar pantalla» elige «${Iphone.nombre.ifEmpty { "Calco " + Messages.tvName(this) }}».\nWindows, fotos y cámara: en ${Prefs.P2P_PAGE.removePrefix("https://").removeSuffix("/").removeSuffix("/entrar")}"
            else "Apagado: esta TV no aparece en «Duplicar pantalla»."
    }

    private fun refresh() {
        renderUpdate()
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
            else -> 0
        }

        step1.render(control, current == 1,
            if (control) "Listo: el control está activo"
            else "Pendiente: activa «Calco (control remoto)» en Accesibilidad")
        Ui.setUsable(btnA11y, !control)
        // Lo que ya está listo ocupa poco: así todo cabe sin desplazarse.
        btnA11y.visibility = if (control) View.GONE else View.VISIBLE
        intro.visibility = if (current == 0) View.GONE else View.VISIBLE
        shareCard.visibility = if (current == 0) View.VISIBLE else View.GONE
        renderShare()

        step2.render(running, current == 2,
            when {
                running && SelfGrant.working -> "Acepta en la TV «Permitir depuración» (marca «Permitir siempre»)"
                running && !Hub.captureAutoAllowed(this) && CaptureService.capturing ->
                    "Lista, pero al apagar la TV pedirá permiso otra vez. Pulsa «No preguntar más»"
                running && !Hub.captureAutoAllowed(this) -> "Acepta en la TV el aviso para compartir la pantalla"
                CaptureService.capturing && Hub.watching() -> "Alguien está mirando ahora"
                running -> "Lista: solo se captura mientras la miras"
                else -> "Detenida"
            })
        Ui.setUsable(btnStart, !running)
        // «Que no pregunte más» ocupa el sitio de «Iniciar» mientras el permiso no sea fijo.
        val needForever = running && !Hub.captureAutoAllowed(this)
        btnForever.visibility = if (needForever) View.VISIBLE else View.GONE
        btnStart.visibility = if (running) View.GONE else View.VISIBLE
        Ui.setUsable(btnForever, !SelfGrant.working)
        Ui.setUsable(btnStop, running)

        Ui.setUsable(btnPin, running)
        val account = Auth.accountUser(this)
        btnProfile.visibility = if (account != null) View.VISIBLE else View.GONE

        val p2p = P2PAccess.state
        val p2pId = Prefs.formatId(Prefs.p2pId(this))
        step3.render(p2p.state == "online", false,
            when {
                !running -> "Primero inicia el paso 2"
                p2p.state == "online" && account == null -> "Listo. Crea tu perfil desde el celular para entrar también con el ID"
                account != null && Auth.p2pKey(this) == null -> "Vuelve a guardar tu perfil desde el celular para activar el ID"
                p2p.state == "online" -> "Listo. ID de esta TV: $p2pId" +
                    (if (p2p.peers > 0) " · conectado ahora" else "")
                p2p.state == "error" -> p2p.msg ?: "Error"
                else -> "Conectando…"
            })

        // Panel derecho
        pinView.text = "PIN  $pin"
        profileView.text = if (account != null) "PERFIL «$account»" else "TIENEN ACCESO"
        renderAccess(account != null)
        urlLocal.text = localIp?.let { "http://$it:$PORT" } ?: "Sin red"
        val page = Prefs.P2P_PAGE.removePrefix("https://").removeSuffix("/")
        val ready = p2p.state == "online"
        idView.text = p2pId
        urlRemote.text = if (ready) page else if (running) "Conectando…" else page
        urlRemote.setTextColor(if (ready) Ui.TEXT else Ui.DIM)

        // El QR abre la página cifrada con un código de un solo uso. Solo si la TV lleva un
        // rato sin internet se muestra el de la dirección de casa, que va sin cifrar.
        if (ready || !running) sinP2pDesde = 0L
        else if (sinP2pDesde == 0L) sinP2pDesde = android.os.SystemClock.elapsedRealtime()
        val sinInternet = sinP2pDesde > 0 && android.os.SystemClock.elapsedRealtime() - sinP2pDesde > 15_000
        val qrIp = localIp ?: tsIp
        val mirado = !qr.protegido && StreamServer.current?.hayConPin() == true
        val url = when {
            !running || qrIp == null -> null
            ready -> if (mirado) null else P2PAccess.qrLink(this)
            sinInternet -> "http://$qrIp:$PORT/?pin=$pin"
            else -> null
        }
        rightTitle.text = "Conecta tu celular"
        if (url != qrFor) {
            qr.poner(url?.let { makeQr(it) })
            qrFor = url
        }
        qrHint.text = when {
            !running -> "Inicia el paso 2 para ver el código"
            qrIp == null -> "Conecta la TV a la red"
            clients == 1 -> "1 dispositivo conectado"
            clients > 1 -> "$clients dispositivos conectados"
            ready && mirado -> "El código se oculta mientras alguien mira la TV con el PIN"
            ready -> "Apunta la cámara del celular al código"
            sinInternet -> "Sin internet: este código sirve en el mismo wifi, sin cifrar"
            else -> "Preparando el código…"
        }
        qrHint.setTextColor(if (url != null && clients > 0) Ui.OK else Ui.DIM)

        // Llevar el foco al boton del paso que toca (solo si cambio).
        // Nunca se lleva el foco a "Detener": un OK sin querer cortaria la transmision.
        val target = when {
            current == 1 -> btnA11y
            current == 2 -> btnStart
            running && !Hub.captureAutoAllowed(this) && !SelfGrant.working -> btnForever
            btnUpdate.isShown -> btnUpdate
            else -> btnInbox
        }
        if (target != null && target !== lastFocusTarget) {
            target.requestFocus()
            lastFocusTarget = target
            // Con letra grande no cabe todo: al abrir, lo primero que se ve es el código QR.
            if (target === btnInbox) handler.postDelayed({ rightScroll.scrollTo(0, 0) }, 400)
        } else if (currentFocus == null || currentFocus?.isEnabled == false) {
            listOf(btnA11y, btnStart, btnInbox, btnStop)
                .firstOrNull { it.isEnabled }?.requestFocus()
        }
    }

    private fun askForever() {
        AlertDialog.Builder(this)
            .setTitle("Que no vuelva a preguntar")
            .setMessage("Android pide «Empezar ahora» cada vez que la TV se apaga o se desenchufa. " +
                "Calco puede dejar el permiso fijo usando la depuración de esta TV.\n\n" +
                "Saldrá el aviso «¿Permitir depuración por USB?»: marca «Permitir siempre» y acepta. Solo se hace una vez.")
            .setNegativeButton("Ahora no", null)
            .setPositiveButton("Continuar") { _, _ ->
                SelfGrant.run(this) { r -> onForever(r) }
                refresh()
            }
            .show()
            .getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    private fun onForever(r: SelfGrant.Result) {
        refresh()
        when (r) {
            is SelfGrant.Result.Done -> AlertDialog.Builder(this)
                .setTitle("Listo")
                .setMessage("Ya no hará falta aceptar nada al encender la TV.\n\n" +
                    "Por seguridad, puedes apagar ahora la «Depuración por USB» en las opciones para desarrolladores: el permiso se queda.")
                .setPositiveButton("Entendido", null).show()
            is SelfGrant.Result.NoDebugging -> AlertDialog.Builder(this)
                .setTitle("Falta activar la depuración")
                .setMessage("Se hace una sola vez:\n\n" +
                    "1. Ajustes › Sistema › Acerca de: pulsa 7 veces «Compilación del SO de Android TV».\n" +
                    "2. Vuelve a Sistema › Opciones para desarrolladores y activa «Depuración por USB».\n" +
                    "3. Regresa a Calco y pulsa otra vez «No preguntar más».")
                .setPositiveButton("Abrir Ajustes") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                }
                .setNegativeButton("Cerrar", null).show()
            is SelfGrant.Result.Refused -> AlertDialog.Builder(this)
                .setTitle("No se aceptó el aviso")
                .setMessage("La TV no dio permiso de depuración. Pulsa otra vez «No preguntar más» y, en el aviso, marca «Permitir siempre» y acepta.")
                .setPositiveButton("Entendido", null).show()
            is SelfGrant.Result.Failed -> AlertDialog.Builder(this)
                .setTitle("No se pudo")
                .setMessage("La TV no dejó guardar el permiso (${r.why}). Puedes hacerlo una vez desde un PC con INSTALAR-EN-TV.bat.")
                .setPositiveButton("Entendido", null).show()
        }
    }

    /** Antes de activar el permiso de accesibilidad se explica para qué se usa, y la persona decide. */
    private fun explainControl() {
        AlertDialog.Builder(this)
            .setTitle("Para qué usa Calco este permiso")
            .setMessage("Calco usa el permiso de accesibilidad para:\n\n" +
                "•  Obedecer el control de tu celular: moverse, pulsar, volver, ir al inicio y apagar la TV.\n" +
                "•  Escribir en la TV el texto que mandes.\n" +
                "•  Mostrar tus mensajes sobre lo que estés viendo.\n\n" +
                "No lo usa para guardar ni enviar lo que aparece en otras apps. " +
                "Quien tenga tu PIN o tu contraseña podrá ver y controlar esta TV: avisa a quienes la usan.\n\n" +
                "Puedes quitarlo cuando quieras en Ajustes → Accesibilidad.")
            .setNegativeButton("Ahora no", null)
            .setPositiveButton("Acepto, continuar") { _, _ -> openAccessibility() }
            .show()
    }

    private fun openAccessibility() {
        ControlService.setupUntil = System.currentTimeMillis() + 10 * 60_000L
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        // La TV no deja abrir directamente el interruptor de Calco: se indica dónde está.
        val hint = "Baja hasta casi el final de la lista y entra a «Calco (control remoto)»"
        android.widget.Toast.makeText(this, hint, android.widget.Toast.LENGTH_LONG).show()
        handler.postDelayed({ android.widget.Toast.makeText(applicationContext, hint, android.widget.Toast.LENGTH_LONG).show() }, 3_600)
    }

    private fun confirmDeleteProfile() {
        val user = Auth.accountUser(this) ?: return
        AlertDialog.Builder(this)
            .setTitle("¿Borrar el perfil «$user»?")
            .setMessage("Los celulares guardados se desconectarán. Para volver, tendrán que escanear el código QR.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ ->
                Auth.clearAccount(this)
                StreamServer.current?.closeTokenSessions("profile")
                refresh()
            }
            .show()
    }



    private fun makeQr(text: String): Bitmap {
        // Un punto por cuadrito; QrSeguro lo agranda.
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
        val size = m.width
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
