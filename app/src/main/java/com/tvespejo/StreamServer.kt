package com.tvespejo

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Servidor web en la TV:
 *  GET  /            pagina del control (assets/web/index.html)
 *  GET  /info        {"account":true|false, "remote":true|false}
 *
 * Desde internet (Tailscale Funnel) las visitas llegan por el ayudante en
 * 127.0.0.1 con la cabecera X-Tvespejo-Remote. Desde alli el PIN no sirve:
 * solo se entra con usuario y contrasena.
 *  GET  /check?pin=  o ?token=   200 si es valido, 403 si no, 429 si esta bloqueado
 *  POST /login       {"user","pass"} -> {"token","user"}  (nunca por la direccion de casa)
 *  WS   /ws?pin=|token=&mode=h264|jpeg&res=720|1080   video (binario) y comandos (JSON)
 *  WS   /ws?pin=|token=&role=emitir   lo que un equipo comparte en la TV (ver Emision)
 */
class StreamServer(
    private val ctx: Context,
    port: Int,
    private val streamer: ScreenStreamer,
) : NanoWSD(port) {

    private val sessions = java.util.concurrent.CopyOnWriteArrayList<Client>()
    @Volatile private var cerrado = false
    /** Hay un campo de texto elegido en la TV: la pagina habilita «Escribir en la TV». */
    @Volatile private var pideTexto = false
    private fun escribeJson() = JSONObject().put("t", "escribe").put("on", pideTexto).toString()

    init {
        // Respuestas y cambios en los programados: a todos los celulares conectados.
        Messages.broadcast = { text -> for (c in sessions) c.sendText(text) }
        Iphone.cambio = { o -> val t = o.toString(); for (c in sessions) c.sendText(t) }
        thread(name = "pide-texto", isDaemon = true) {
            while (!cerrado) {
                try {
                    Thread.sleep(if (sessions.isEmpty()) 1500 else 600)
                    val pide = sessions.isNotEmpty() && TvPower.on && ControlService.instance?.pideTexto() == true
                    if (pide != pideTexto) { pideTexto = pide; for (c in sessions) c.sendText(escribeJson()) }
                } catch (_: InterruptedException) { break } catch (_: Exception) {}
            }
        }
        Schedules.changed = { val t = schedJson(); for (c in sessions) c.sendText(t) }
    }

    /** Nombre de la TV (el que tiene en Ajustes), para la lista de TVs del celular. */
    private fun tvName(): String = Messages.tvName(ctx)

    private fun schedJson(): String = JSONObject().put("t", "sched").put("items", Schedules.list(ctx)).toString()

    /** La TV se apagó o se encendió: se avisa a los celulares conectados. */
    fun tellPower(on: Boolean) {
        val t = JSONObject().put("t", "tv").put("on", on).toString()
        for (c in sessions) c.sendText(t)
    }

    /** Hay (o ya no hay) una version nueva de Calco: se avisa a los celulares conectados. */
    fun tellUpdate() {
        val t = Updater.json(ctx)
        for (c in sessions) c.sendText(t)
    }

    /** Saca a quienes entraron con el PIN (al poner un PIN nuevo). Los perfiles siguen. */
    fun closePinSessions() {
        for (c in sessions) if (c.authKind == AUTH_PIN) c.kick("pin")
        revisarEmisores()
    }

    /** Saca a quienes entraron con el perfil (al borrarlo o cambiar la contrasena). */
    fun closeTokenSessions(reason: String, except: Any? = null) {
        for (c in sessions) if (c.authKind == AUTH_TOKEN && c !== except) c.kick(reason)
        revisarEmisores()
    }

    override fun start(timeout: Int, daemon: Boolean) {
        super.start(timeout, daemon)
        current = this
    }

    private fun param(session: IHTTPSession, name: String): String? =
        session.parameters[name]?.firstOrNull()?.takeIf { it.isNotEmpty() }

    /** La visita llega desde internet a traves del ayudante de Tailscale. */
    private fun isRemote(session: IHTTPSession): Boolean {
        val from = session.remoteIpAddress ?: return false
        val loopback = from == "127.0.0.1" || from == "::1" || from == "0:0:0:0:0:0:0:1"
        // Solo se cree la cabecera si viene del propio equipo (el ayudante).
        return loopback && session.headers["x-tvespejo-remote"] == "1"
    }

    private fun ipOf(session: IHTTPSession): String =
        if (isRemote(session)) Auth.INTERNET + (session.headers["x-tvespejo-client"] ?: "?")
        else session.remoteIpAddress ?: "?"

    /** Lo que cuenta el ayudante de esta visita (como entro, si esta cerca). Null si no viene de el. */
    private fun dePuente(session: IHTTPSession, cabecera: String): String? =
        if (isRemote(session) && P2PAccess.secretOk(session.headers["x-tvespejo-bridge"])) session.headers[cabecera] else null

    /** El celular esta en el mismo wifi que la TV, aunque entre por la pagina cifrada. */
    private fun cerca(session: IHTTPSession) = !isRemote(session) || dePuente(session, "x-tvespejo-cerca") == "1"

    /** Como entra esta peticion: con token de perfil, con PIN, o null si no vale. Sin efectos. */
    private fun authKindOf(session: IHTTPSession): String? {
        // La direccion de casa (http) va sin cifrar: alguien en el mismo wifi podria leerla.
        // Por ahi solo vale el PIN; la contrasena y los tokens, solo por las entradas cifradas.
        val token = param(session, "token")
        if (token != null && isRemote(session) && Auth.tokenOk(ctx, token)) return AUTH_TOKEN
        val pin = param(session, "pin")
        // El PIN es para casa: desde internet solo vale el perfil.
        if (pin != null && !isRemote(session) && pin == Prefs.pin(ctx)) return AUTH_PIN
        return null
    }

    /** Igual que authKindOf, pero cuenta los fallos para bloquear a quien prueba claves. */
    private fun authenticate(session: IHTTPSession): Response? {
        val ip = ipOf(session)
        val locked = Auth.lockedSeconds(ip)
        if (locked > 0) return tooMany(locked)
        return if (authKindOf(session) != null) {
            Auth.succeeded(ip); null
        } else {
            Auth.failed(ctx, ip)
            if (isRemote(session) && param(session, "token") == null)
                text(Response.Status.FORBIDDEN, "Desde fuera de casa se entra con usuario y contraseña.")
            else text(Response.Status.FORBIDDEN, "Acceso no válido")
        }
    }

    private fun tooMany(seconds: Int) =
        text(Response.Status.TOO_MANY_REQUESTS, "Demasiados intentos. Espera $seconds segundos.")

    override fun serve(session: IHTTPSession): Response {
        if (isWebsocketRequested(session)) {
            authenticate(session)?.let { return it }
            return super.serve(session)
        }
        return when (session.uri) {
            "/", "/index.html" -> asset("web/index.html", "text/html; charset=utf-8")
            "/manifest.webmanifest" -> asset("web/manifest.webmanifest", "application/manifest+json")
            "/legal.html" -> asset("web/legal.html", "text/html; charset=utf-8")
            "/licencias.txt" -> asset("web/licencias.txt", "text/plain; charset=utf-8")
            "/letra.woff2" -> asset("web/letra.woff2", "font/woff2")
            "/icon-192.png" -> asset("web/icon-192.png", "image/png")
            "/info" -> json(Response.Status.OK, JSONObject()
                .put("name", tvName())
                .put("on", TvPower.on)
                .put("account", Auth.hasAccount(ctx))
                .put("remote", isRemote(session))
                .put("p2p", if (P2PAccess.state.key != null)
                    JSONObject().put("id", Prefs.p2pId(ctx)).put("link", P2PAccess.link(ctx))
                    else JSONObject.NULL))
            "/p2p-token" -> p2pToken(session)
            // «off»: el celular no abre el video de una TV apagada, espera a que se encienda.
            "/check" -> authenticate(session) ?: text(Response.Status.OK, if (TvPower.on) "ok" else "off")
            "/login" -> login(session)
            "/login-wait" -> loginWait(session)
            else -> text(Response.Status.NOT_FOUND, "No encontrado")
        }
    }

    /**
     * Entrada cifrada: el ayudante p2p ya comprobo la contrasena o el codigo QR
     * (sin ellos no se puede descifrar la oferta), asi que aqui solo se
     * verifica que la peticion venga de el y se entrega un token de dispositivo.
     */
    private fun p2pToken(session: IHTTPSession): Response {
        val from = session.remoteIpAddress ?: ""
        val loopback = from == "127.0.0.1" || from == "::1" || from == "0:0:0:0:0:0:0:1"
        if (!loopback || !P2PAccess.secretOk(session.headers["x-tvespejo-bridge"])) {
            return text(Response.Status.FORBIDDEN, "Acceso no válido")
        }
        val body = readJson(session) ?: JSONObject()
        val didh = Approvals.didHash(body.optString("did"))
        val dev = cleanName(body.optString("dev"))
        val cerca = cerca(session)
        when (dePuente(session, "x-tvespejo-modo")) {
            "clave" -> {}
            "qr" -> {
                if (!P2PAccess.primerToken(session.headers["x-tvespejo-visita"].orEmpty()))
                    return text(Response.Status.FORBIDDEN, "Ese código ya se usó. Escanea el que se ve ahora en la TV.")
                body.optString("old").takeIf { it.isNotEmpty() }?.let { Auth.revokeToken(ctx, it) } // el mismo equipo no sale dos veces
                // En el wifi de la TV y con su codigo en la mano: esta frente a ella.
                if (cerca) return equipoDelQr(didh, dev)
                // De lejos (alguien le mando una foto del codigo): que lo acepten en la TV.
                return pedirPermiso(didh, dev, "qr", "", "Falta que te acepten en la TV.")
            }
            else -> return text(Response.Status.FORBIDDEN, "Este equipo ya no tiene permiso. Escanea el código QR de la TV o entra con la contraseña.")
        }
        // Por el canal P2P todos llegan desde 127.0.0.1: la espera tras un rechazo va por equipo.
        return grant(didh, dev, if (cerca) "casa" else "internet", "")
    }

    private fun equipoDelQr(didh: String, dev: String): Response {
        Approvals.trust(ctx, didh)
        val t = Auth.newToken(ctx, dev, didh, qr = true)
        Auth.marcarFrente(t)
        return tokenJson(t)
    }

    private fun tokenJson(token: String) = json(Response.Status.OK, JSONObject()
        .put("token", token).put("user", Auth.accountUser(ctx) ?: JSONObject.NULL))

    private fun pedirPermiso(didh: String, dev: String, via: String, ipKey: String, msg: String): Response =
        when (val r = Approvals.request(ctx, didh, dev, via, ipKey)) {
            is Approvals.Result.Refused -> text(Response.Status.TOO_MANY_REQUESTS, r.msg)
            is Approvals.Result.Pending -> json(Response.Status.ACCEPTED, JSONObject()
                .put("pending", r.req.id).put("key", r.req.key).put("msg", msg))
        }

    private fun readJson(session: IHTTPSession): JSONObject? = try {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val raw = files["postData"] ?: "{}"
        if (raw.length > 4096) null else JSONObject(raw)
    } catch (_: Exception) { null }

    /**
     * La contraseña ya es correcta: entrega el token, o, si este equipo necesita
     * que lo acepten en la TV, crea la solicitud y devuelve 202 con una clave
     * para preguntar en /login-wait.
     */
    private fun grant(didh: String, dev: String, via: String, ipKey: String): Response {
        if (!Approvals.needs(ctx, didh)) {
            Approvals.trust(ctx, didh)
            return tokenJson(Auth.newToken(ctx, dev, didh))
        }
        return pedirPermiso(didh, dev, via, ipKey, "La contraseña es correcta. Falta que alguien te acepte en la TV.")
    }

    /** El celular pregunta si ya lo aceptaron en la TV. */
    private fun loginWait(session: IHTTPSession): Response {
        val r = Approvals.poll(param(session, "id") ?: "", param(session, "key") ?: "")
            ?: return text(Response.Status.GONE, "La solicitud ya no existe. Vuelve a entrar.")
        return when (r.state) {
            "ok" -> tokenJson(Auth.newToken(ctx, r.name, r.didh, qr = r.via == "qr"))
            "denied" -> text(Response.Status.FORBIDDEN, "La TV rechazó la entrada.")
            "expired" -> text(Response.Status.GONE, "Nadie contestó en la TV. Vuelve a intentarlo en un rato.")
            else -> json(Response.Status.ACCEPTED, JSONObject().put("wait", true))
        }
    }

    private fun login(session: IHTTPSession): Response {
        if (session.method != Method.POST) return text(Response.Status.METHOD_NOT_ALLOWED, "Usa POST")
        if (!isRemote(session)) return text(Response.Status.FORBIDDEN, SOLO_CIFRADA)
        val ip = ipOf(session)
        val locked = Auth.lockedSeconds(ip)
        if (locked > 0) return tooMany(locked)
        val body = readJson(session) ?: return text(Response.Status.BAD_REQUEST, "Datos no válidos")
        val user = body.optString("user").trim()
        val pass = body.optString("pass")
        val dev = cleanName(body.optString("dev"))
        if (!Auth.hasAccount(ctx)) {
            return text(Response.Status.FORBIDDEN, "Todavía no hay un perfil. Entra con el PIN y créalo.")
        }
        if (!Auth.checkPassword(ctx, user, pass)) {
            Auth.failed(ctx, ip)
            return text(Response.Status.FORBIDDEN, "Usuario o contraseña incorrectos.")
        }
        Auth.succeeded(ip)
        return grant(Approvals.didHash(body.optString("did")), dev, if (isRemote(session)) "internet" else "casa", ip)
    }

    /** Nombre del equipo que manda la pagina ("iPhone · Safari"): solo para mostrarlo. */
    private fun cleanName(s: String?): String = Safe.line(s, 40)

    /** Lista para la pagina: quienes estan conectados ahora y que equipos quedaron recordados. */
    private fun devicesJson(me: Client): String {
        val online = JSONArray()
        for (c in sessions) online.put(JSONObject()
            .put("sid", c.sid)
            .put("n", c.devName)
            .put("via", c.via)
            .put("kind", c.authKind)
            .put("since", c.since)
            .put("tid", c.tokenId() ?: JSONObject.NULL))
        val saved = JSONArray()
        for (d in Auth.devices(ctx)) {
            d.put("online", sessions.any { it.tokenId() == d.optString("id") })
            saved.put(d)
        }
        return JSONObject().put("t", "devices").put("me", me.sid)
            .put("online", online).put("saved", saved).toString()
    }

    /** Hay alguien mirando con el PIN, por la direccion sin cifrar. */
    fun hayConPin() = sessions.any { it.authKind == AUTH_PIN }

    /** Equipos conectados ahora, para la pantalla de la TV: id guardado (o null si entró con PIN) y nombre. */
    fun onlineNow(): List<Pair<String?, String>> = sessions.map { it.tokenId() to it.devName }

    private fun json(status: Response.Status, o: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())
            .apply { addHeader("Cache-Control", "no-store") }

    private fun text(status: Response.Status, msg: String): Response =
        NanoHTTPD.newFixedLengthResponse(status, NanoHTTPD.MIME_PLAINTEXT, msg)

    private fun asset(path: String, mime: String): Response = try {
        val bytes = ctx.assets.open(path).use { it.readBytes() }
        NanoHTTPD.newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong())
            .apply { addHeader("Cache-Control", "no-cache") }
    } catch (e: IOException) {
        text(Response.Status.NOT_FOUND, "No encontrado")
    }

    /** Sin el algoritmo de Nagle: cada cuadro y cada trozo de sonido sale apenas esta listo. */
    override fun createClientHandler(finalAccept: Socket, inputStream: InputStream): ClientHandler {
        try { finalAccept.tcpNoDelay = true } catch (_: Exception) {}
        return super.createClientHandler(finalAccept, inputStream)
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket =
        if (param(handshake, "role") == "emitir") EmisorClient(handshake) else Client(handshake)

    private val emisores = java.util.concurrent.CopyOnWriteArrayList<EmisorClient>()

    /** Tras quitar un equipo o cambiar una clave: quien ya no tiene permiso deja de compartir. */
    private fun revisarEmisores() {
        for (e in emisores) if (authKindOf(e.entrada) == null) e.despedir("Este equipo ya no tiene permiso en la TV.")
    }

    /** Un equipo que comparte su pantalla, su camara, fotos o videos en la TV (ver Emision). */
    private inner class EmisorClient(val entrada: IHTTPSession) : WebSocket(entrada), Emision.Emisor {
        override val quien: String = cleanName(param(entrada, "dev")).ifEmpty { "Equipo sin nombre" }
        private val salida = LinkedBlockingQueue<String>()
        @Volatile private var abierto = false

        override fun onOpen() {
            abierto = true
            emisores.add(this)
            Thread({
                try {
                    while (abierto) {
                        val t = salida.poll(1, TimeUnit.SECONDS) ?: continue
                        if (t.isEmpty()) break
                        send(t)
                    }
                } catch (_: Exception) {}
                try { close(WebSocketFrame.CloseCode.NormalClosure, "", false) } catch (_: Exception) {}
            }, "emisor-ws").start()
        }

        override fun decir(o: JSONObject) { if (abierto) salida.offer(o.toString()) }

        override fun despedir(msg: String?) {
            decir(JSONObject().put("t", "fin").put("msg", msg ?: ""))
            salida.offer("") // despues de avisar, se cierra
        }

        override fun onMessage(message: WebSocketFrame) {
            if (message.opCode == WebSocketFrame.OpCode.Binary) { message.binaryPayload?.let { Emision.datos(this, it) }; return }
            val raw = message.textPayload ?: return
            if (raw.length > 4096) return
            val m = try { JSONObject(raw) } catch (_: Exception) { return }
            when (m.optString("t")) {
                "inicio" -> when (m.optString("modo")) {
                    "pantalla" -> Emision.empezar(ctx, this, Emision.Modo.PANTALLA)
                    "camara" -> Emision.empezar(ctx, this, Emision.Modo.CAMARA)
                    "medios" -> Emision.empezar(ctx, this, Emision.Modo.FOTO)
                }
                "medio" -> Emision.medio(this, m)
                "mando" -> Emision.mando(this, m)
                "zoom" -> Emision.zoom(this, m.optDouble("z", 1.0).toFloat())
                "fin" -> Emision.soltar(this)
            }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = acabo()
        override fun onException(exception: IOException?) = acabo()
        override fun onPong(pong: WebSocketFrame?) {}

        private fun acabo() {
            abierto = false
            emisores.remove(this)
            Emision.soltar(this)
        }
    }

    private inner class Client(handshake: IHTTPSession) : WebSocket(handshake), FrameSink {

        override val wantsJpeg = handshake.parameters["mode"]?.firstOrNull() == ScreenStreamer.MODE_JPEG
        override val wantsHd = handshake.parameters["res"]?.firstOrNull() == "1080"

        /** AUTH_PIN o AUTH_TOKEN. Cambia a token si crea su perfil desde aqui. */
        @Volatile var authKind: String = authKindOf(handshake) ?: AUTH_PIN
        @Volatile private var token: String? =
            if (authKind == AUTH_TOKEN) param(handshake, "token") else null
        private val ip = ipOf(handshake)

        @Volatile override var wantsAudio = handshake.parameters["audio"]?.firstOrNull() == "1"

        /** Para la lista de dispositivos. */
        val sid: String = java.util.UUID.randomUUID().toString().take(8)
        val devName: String = cleanName(param(handshake, "dev")).ifEmpty { "Equipo sin nombre" }
        private val cerca = cerca(handshake)
        /** Por la direccion de casa nada va cifrado: ni contrasenas ni perfiles por ahi. */
        private val cifrada = isRemote(handshake)
        val via: String = if (cerca) "casa" else "internet"
        val since: Long = System.currentTimeMillis()
        /** Conexion solo para el microfono del karaoke: no recibe imagen ni aparece en la lista. */
        val micOnly: Boolean = param(handshake, "role") == "mic"
        fun tokenId(): String? = token?.let { Auth.tokenId(it) }
        /** Huella del identificador del equipo que manda la página. */
        val didh: String = Approvals.didHash(param(handshake, "did"))

        // Mensaje de voz: llega en trozos de texto (base64) para pasar igual por
        // la red de casa y por el canal P2P; aqui se vuelve a armar.
        private var voiceId = ""
        private var voiceN = 0
        private val voiceParts = ArrayList<String>()

        /** ¿Puede mandar otro mensaje ya? Si no, se le avisa cuanto falta. */
        private fun turno(ms: Long): Boolean {
            val falta = Turnos.pedir(didh.ifEmpty { devName }, ms)
            if (falta > 0) sendText(JSONObject().put("t", "espera").put("s", falta).toString())
            return falta == 0
        }

        private fun receiveVoice(msg: JSONObject) {
            val id = msg.optString("id")
            val i = msg.optInt("i", -1)
            val n = msg.optInt("n")
            if (id.isEmpty() || n !in 1..400) return
            if (i == 0) { voiceId = id; voiceN = n; voiceParts.clear() }
            if (id != voiceId || i != voiceParts.size) { voiceId = ""; voiceParts.clear(); return }
            voiceParts.add(msg.optString("d"))
            if (voiceParts.size < voiceN) return
            val b64 = voiceParts.joinToString("")
            voiceParts.clear(); voiceId = ""
            val data = try { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) } catch (_: Exception) { null }
            val reply = JSONObject().put("t", "voice")
            if (data == null || data.isEmpty() || data.size > 3_000_000) {
                sendText(reply.put("ok", false).put("msg", "El mensaje de voz no llegó completo. Inténtalo de nuevo.").toString())
                return
            }
            if (!turno(3_000L + msg.optInt("secs").coerceIn(0, 60) * 1_000L)) return
            VoicePlayer.play(ctx, data, msg.optString("mime"), msg.optInt("secs"), devName)
            sendText(reply.put("ok", true).toString())
        }

        /*
         * Cola de salida pensada para poco retraso: si la red se atrasa, se
         * descarta en vez de acumular. JPEG: solo la imagen mas reciente.
         * H.264: como mucho MAX_VIDEO cuadros (~0,3 s); si no, se salta al
         * proximo cuadro clave. Sonido: como mucho MAX_AUDIO trozos (~0,2 s).
         */
        private val queue = LinkedBlockingQueue<Any>()
        private val latestJpeg = AtomicReference<ByteArray?>(null)
        private val videoQueued = AtomicInteger(0)
        private val audioQueued = AtomicInteger(0)
        @Volatile private var open = false
        @Volatile private var needKey = true
        private var sender: Thread? = null

        override fun onOpen() {
            open = true
            if (!micOnly) {
                token?.let { Auth.touchToken(ctx, it, devName) }
                sessions.add(this)
                clientCount = sessions.size
            }
            sender = Thread({
                try {
                    while (open) {
                        val item = queue.poll(1, TimeUnit.SECONDS) ?: continue
                        val p: ByteArray = when (item) {
                            JPEG_MARK -> latestJpeg.getAndSet(null) ?: continue
                            is AudioPacket -> { audioQueued.decrementAndGet(); item.data }
                            is ByteArray -> { videoQueued.updateAndGet { maxOf(0, it - 1) }; item }
                            is TextPacket -> { send(item.text); continue }
                            CLOSE_MARK -> { closeQuietly(); break }
                            else -> continue
                        }
                        send(p)
                    }
                } catch (_: Exception) {
                    closeQuietly()
                }
            }, "ws-send").apply { start() }
            if (micOnly) return
            streamer.addClient(this)
            sendAuth()
            sendText(escribeJson())
            sendText(Updater.json(ctx))
        }

        private fun sendAuth() {
            sendText(JSONObject().put("t", "auth")
                .put("auth", authKind)
                .put("iphone", Iphone.nombre) // como sale en «Duplicar pantalla»; vacio si esta apagado
                .apply { Iphone.estado()?.let { put("duplica", it) } } // un iPhone, iPad o Mac ya esta en la TV
                .put("cerca", cerca) // en el mismo wifi, aunque la pagina sea la de internet
                .put("sinclave", cerca && Auth.enFrente(token)) // acaba de escanear el QR
                .put("emitir", 2) // esta TV sabe mostrar pantalla, camara, fotos y videos; 2: y acercar la camara
                .put("account", Auth.accountUser(ctx) ?: JSONObject.NULL)
                .toString())
        }

        /**
         * Crear el perfil, o cambiarlo: solo por la conexion cifrada. Para cambiarlo hace
         * falta la contrasena actual, salvo si acaba de escanear el codigo QR en el wifi de
         * la TV: esta frente a ella (y puede haber olvidado la contrasena).
         */
        private fun saveAccount(msg: JSONObject) {
            val user = msg.optString("user").trim()
            val pass = msg.optString("pass")
            val reply = JSONObject().put("t", "account")
            fun fail(m: String) = sendText(reply.put("ok", false).put("msg", m).toString())

            if (!cifrada) return fail(SOLO_CIFRADA)
            Auth.validate(user, pass)?.let { return fail(it) }
            val existing = Auth.accountUser(ctx)
            if (existing != null && !(cerca && Auth.enFrente(token))) {
                val locked = Auth.lockedSeconds(ip)
                if (locked > 0) return fail("Demasiados intentos. Espera $locked segundos.")
                if (!Auth.checkPassword(ctx, existing, msg.optString("old"))) {
                    Auth.failed(ctx, ip)
                    return fail("La contraseña actual no es correcta.")
                }
                Auth.succeeded(ip)
            }
            Auth.setAccount(ctx, user, pass)          // si ya habia, invalida los tokens anteriores
            token?.let { Auth.revokeToken(ctx, it) }
            val newToken = Auth.newToken(ctx, devName, didh)
            token = newToken
            authKind = AUTH_TOKEN
            // Los demas equipos que entraban con la contrasena anterior deben entrar de nuevo.
            if (existing != null) closeTokenSessions("password", except = this)
            sendText(reply.put("ok", true).put("user", user).put("token", newToken).toString())
            sendAuth()
        }

        override fun resetForNewStream() {
            synchronized(queue) {
                queue.removeIf { it is ByteArray || it === JPEG_MARK }
                videoQueued.set(0)
                latestJpeg.set(null)
            }
            needKey = true
        }

        override fun offerFrame(type: Int, packet: ByteArray) {
            if (!open) return
            if (type == ScreenStreamer.TYPE_JPEG) {
                // Solo interesa la imagen mas reciente: reemplaza la que no alcanzo a salir.
                if (latestJpeg.getAndSet(packet) == null) queue.offer(JPEG_MARK)
                return
            }
            if (needKey) {
                if (type != ScreenStreamer.TYPE_KEY) return
                needKey = false
            }
            if (videoQueued.get() >= MAX_VIDEO) {
                // La red no da abasto: se descarta lo acumulado y se espera un cuadro clave.
                synchronized(queue) {
                    queue.removeIf { it is ByteArray }
                    videoQueued.set(0)
                }
                needKey = true
                streamer.requestKeyFrame()
                return
            }
            videoQueued.incrementAndGet()
            queue.offer(packet)
        }

        override fun offerAudio(packet: ByteArray) {
            if (!open) return
            // Mejor un corte breve que un sonido cada vez mas atrasado.
            if (audioQueued.get() >= MAX_AUDIO) return
            audioQueued.incrementAndGet()
            queue.offer(AudioPacket(packet))
        }

        /**
         * Todo lo que se manda al celular sale por el hilo "ws-send" de esta
         * conexion: puede llamarse desde cualquier hilo, tambien el principal
         * (Android cierra la app si se usa la red desde el hilo principal).
         */
        override fun sendText(text: String) {
            if (!open) return
            queue.offer(TextPacket(text))
        }

        override fun onMessage(message: WebSocketFrame) {
            // La voz del karaoke llega en binario; lo demás es texto.
            if (message.opCode == WebSocketFrame.OpCode.Binary) { message.binaryPayload?.let { Karaoke.feed(this, it) }; return }
            val raw = message.textPayload ?: return
            // Ningún mensaje de la página es tan grande (la voz va en trozos de 12 KB).
            if (raw.length > 256 * 1024) return
            val msg = try { JSONObject(raw) } catch (_: Exception) { return }
            when (msg.optString("t")) {
                "ping" -> sendText(JSONObject().put("t", "pong").put("on", TvPower.on).toString())
                "keyframe" -> streamer.requestKeyFrame()
                "audio" -> {
                    wantsAudio = msg.optBoolean("on")
                    streamer.audioChanged()
                }
                "account" -> saveAccount(msg)
                // Cerrar sesion en el celular: este dispositivo deja de quedar recordado.
                "forget" -> token?.let { Auth.revokeToken(ctx, it); token = null }
                "devices" -> sendText(devicesJson(this))
                "voice" -> receiveVoice(msg)
                "duplica" -> if (msg.optString("op") == "quitar") Iphone.cortar()
                "msg" -> {
                    val text = msg.optString("s").trim().take(Safe.MENSAJE)
                    if (text.isNotEmpty() && !turno(MessageOverlay.dura(text))) return
                    val err = if (text.isEmpty()) "Escribe un mensaje primero."
                        else Messages.deliver(ctx, text, devName, msg.optBoolean("speak"), msg.optBoolean("ask"))
                    if (err != null) sendText(JSONObject().put("t", "error").put("msg", err).toString())
                    else if (msg.optBoolean("ask")) sendText(JSONObject().put("t", "asked").toString())
                }
                // «Actualizar» desde el celular: abre Calco en la TV; la instalacion se confirma alla.
                "update" -> if (Updater.available(ctx) != null) Updater.open(ctx, begin = true) else sendText(Updater.json(ctx))
                // Mensajes programados.
                "sched" -> when (msg.optString("op")) {
                    "add" -> {
                        val err = Schedules.add(ctx, msg.optJSONObject("item") ?: JSONObject(), devName)
                        sendText(JSONObject().put("t", "schedok").put("ok", err == null).apply { if (err != null) put("msg", err) }.toString())
                        if (err == null) sendText(schedJson())
                    }
                    "del" -> { Schedules.remove(ctx, msg.optString("id")); sendText(schedJson()) }
                    else -> sendText(schedJson())
                }
                // Respuestas que llegaron desde la TV.
                "replies" -> {
                    if (msg.optString("op") == "clear") Messages.clearReplies(ctx)
                    sendText(JSONObject().put("t", "replies").put("items", Messages.replies(ctx)).toString())
                }
                // Avisos en el celular aunque la pagina este cerrada (Web Push).
                "push" -> {
                    val r = JSONObject().put("t", "push")
                    when (msg.optString("op")) {
                        "sub" -> {
                            val err = Messages.subscribe(ctx, msg.optJSONObject("sub") ?: JSONObject(), devName)
                            r.put("ok", err == null).put("on", err == null); if (err != null) r.put("msg", err)
                        }
                        "unsub" -> { Messages.unsubscribe(ctx, msg.optString("endpoint")); r.put("ok", true).put("on", false) }
                        else -> r.put("key", Messages.vapidPublic(ctx)).put("on", Messages.isSubscribed(ctx, msg.optString("endpoint")))
                    }
                    sendText(r.toString())
                }
                // Karaoke: la voz del celular suena en vivo en la TV.
                "kara" -> when {
                    msg.has("d") -> Karaoke.feed(this, msg.optString("d"), msg.optLong("s", -1))
                    msg.optBoolean("on") -> {
                        // Solo se avisa a quien estaba cantando, y no si es el mismo equipo
                        // (una conexion vieja del mismo celular que aun no se cerro).
                        val prev = Karaoke.current as? Client
                        if (prev != null && prev !== this && prev.devName != devName)
                            prev.sendText(JSONObject().put("t", "kara").put("on", false)
                                .put("msg", "Ahora canta $devName").toString())
                        val ok = Karaoke.start(ctx, this, devName, msg.optDouble("vol", 1.0))
                        sendText(JSONObject().put("t", "kara").put("on", ok).put("v", 2)
                            .apply { if (!ok) put("msg", "La TV no pudo abrir el audio del karaoke.") }.toString())
                    }
                    msg.has("vol") -> Karaoke.setVolume(msg.optDouble("vol", 1.0))
                    else -> Karaoke.stop(this)
                }
                // Quitar un equipo: se desconecta y, si entraba con el perfil, se olvida.
                "removedev" -> {
                    var tid = msg.optString("id")
                    val target = sessions.firstOrNull { it.sid == msg.optString("sid") }
                    var removed = false
                    if (target != null && target !== this) {
                        target.tokenId()?.let { tid = it }
                        // No se bloquea al propio equipo (otra pestaña del mismo celular).
                        if (target.didh.isEmpty() || target.didh != didh) Approvals.block(ctx, target.didh, target.devName)
                        target.kick("removed")
                        removed = true
                    }
                    if (tid.isNotEmpty() && tid != tokenId()) {
                        Auth.deviceOf(ctx, tid)?.let { (h, n) -> if (h != didh) Approvals.block(ctx, h, n) }
                        Auth.revokeById(ctx, tid)
                        for (c in sessions) if (c !== this && c.tokenId() == tid) c.kick("removed")
                        removed = true
                    }
                    if (removed) {
                        // El equipo quitado pudo guardar el PIN (va en el enlace del QR): se cambia.
                        Prefs.newPin(ctx)
                        for (c in sessions) if (c !== this && c.authKind == AUTH_PIN) c.kick("pin")
                        revisarEmisores()
                    }
                    sendText(devicesJson(this))
                }
                else -> Controller.handle(ctx, msg)?.let { err ->
                    if (err.startsWith("power:")) sendText(JSONObject().put("t", "power").put("s", err.removePrefix("power:")).toString())
                    else sendText(JSONObject().put("t", "error").put("msg", err).toString())
                }
            }
        }

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = finish()

        override fun onException(exception: IOException?) = finish()

        override fun onPong(pong: WebSocketFrame?) {}

        private fun finish() {
            if (!open) return
            open = false
            Karaoke.stop(this)
            sessions.remove(this)
            clientCount = sessions.size
            queue.clear()
            latestJpeg.set(null)
            streamer.removeClient(this)
        }

        /** Avisa al celular y cierra la conexion cuando el aviso ya salio. */
        fun kick(reason: String) {
            if (!open) return
            sendText(JSONObject().put("t", "logout").put("reason", reason).toString())
            queue.offer(CLOSE_MARK)
        }

        fun closeQuietly() {
            finish()
            val close = { try { close(WebSocketFrame.CloseCode.GoingAway, "", false) } catch (_: Exception) {} }
            if (Thread.currentThread() === android.os.Looper.getMainLooper().thread) Thread(close, "ws-close").start()
            else close()
        }
    }

    override fun stop() {
        // Al detener la transmision no se cierra la sesion del celular: solo se corta,
        // y el celular vuelve a conectarse cuando la TV transmita otra vez.
        for (c in sessions) c.closeQuietly()
        cerrado = true
        if (current === this) current = null
        clientCount = 0
        try { super.stop() } catch (e: Exception) { Log.w("TVEspejo", "stop", e) }
    }

    private class AudioPacket(val data: ByteArray)
    private class TextPacket(val text: String)

    companion object {
        private val JPEG_MARK = Any()
        private val CLOSE_MARK = Any()
        /** ~0,3 s de video a 30 cuadros por segundo. */
        private const val MAX_VIDEO = 10
        /** ~0,2 s de sonido en trozos de 20 ms. */
        private const val MAX_AUDIO = 10
        const val SOLO_CIFRADA = "Por seguridad, la contraseña solo se usa en la página cifrada. Escanea el código QR de la TV o abre calcotv.netlify.app."
        const val AUTH_PIN = "pin"
        const val AUTH_TOKEN = "token"

        @Volatile var current: StreamServer? = null
            private set

        /** Celulares conectados ahora mismo. */
        @Volatile var clientCount = 0
            private set
    }
}
