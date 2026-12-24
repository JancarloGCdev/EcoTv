package com.calco.pantalla

import com.calco.pantalla.fairplay.FairPlayHandshake
import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSArray
import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.NSObject
import com.dd.plist.NSString
import com.dd.plist.PropertyListParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Lo que el receptor le entrega a la pantalla. */
interface Salida {
    /** Un equipo quiere compartir; con false se le dice que no. */
    fun inicio(nombre: String, equipo: String): Boolean
    fun formato(f: Formato)
    fun video(cuadro: ByteArray, marca: Long)
    fun formatoSonido(tipo: Int, muestras: Int)
    fun sonido(cuadro: ByteArray)
    fun volumen(v: Float)
    fun pausa(si: Boolean)
    fun fin()
    fun aviso(texto: String)
}

/** Lo que esta TV dice de sí misma en la red. */
class Ficha(val nombre: String, val aparato: String, val clavePublica: ByteArray,
            val ancho: Int = 1920, val alto: Int = 1080, val cuadros: Int = 60) {
    private val clave = clavePublica.joinToString("") { "%02x".format(it) }
    val nombreRaop = aparato.replace(":", "") + "@" + nombre

    val airplay = linkedMapOf("deviceid" to aparato, "features" to RASGOS_TXT, "flags" to "0x4", "model" to MODELO,
        "pk" to clave, "pi" to PI, "pw" to "false", "srcvers" to VERSION, "vv" to "2")
    val raop = linkedMapOf("ch" to "2", "cn" to "0,1,2,3", "da" to "true", "et" to "0,3,5", "ft" to RASGOS_TXT,
        "sf" to "0x4", "md" to "0,1,2", "rhd" to "5.6.0.0", "pw" to "false", "sr" to "44100", "ss" to "16",
        "sv" to "false", "tp" to "UDP", "txtvers" to "1", "vn" to "65537", "vs" to VERSION, "am" to MODELO,
        "vv" to "2", "pk" to clave)

    companion object {
        const val MODELO = "AppleTV3,2"
        const val VERSION = "220.68"
        const val RASGOS = 0x5A7FFEE6L
        const val RASGOS_TXT = "0x5A7FFEE6,0x0"
        const val PI = "2e388006-13ba-4041-9a67-25dd4a43d536"
        fun txt(m: Map<String, String>): ByteArray = ByteArrayOutputStream().apply {
            m.forEach { (k, v) -> val b = "$k=$v".toByteArray(); write(b.size); write(b) }
        }.toByteArray()
    }
}

class Pedido(val metodo: String, val ruta: String, val version: String, val cabeceras: Map<String, String>, val cuerpo: ByteArray)

/** Atiende al celular: saludo, claves y apertura del video y el sonido. */
class Receptor(private val ficha: Ficha, private val yo: Identidad, private val salida: Salida, puertoPedido: Int = 0) {
    private val servidor = ServerSocket(puertoPedido)
    val puerto: Int get() = servidor.localPort
    @Volatile private var activo = true
    private val llave = Any()
    private var dueno: Conexion? = null
    private val abiertas = HashSet<Conexion>()

    fun iniciar() = thread(name = "receptor", isDaemon = true) {
        while (activo) {
            val s = try { servidor.accept() } catch (e: Exception) { break }
            val c = Conexion(s)
            val lleno = synchronized(llave) { if (abiertas.size >= 12) true else { abiertas.add(c); false } }
            if (lleno) { s.close(); continue }
            thread(name = "celular", isDaemon = true) { c.atender() }
        }
    }

    val reloj: Reloj? get() = synchronized(llave) { dueno?.reloj }

    /** Suelta al que comparte, sin dejar de atender. */
    fun cortar() { synchronized(llave) { dueno }?.cerrar() }

    fun cerrar() {
        activo = false
        servidor.close()
        synchronized(llave) { abiertas.toList() }.forEach { it.cerrar() }
    }

    private inner class Conexion(private val s: Socket) {
        private val pareja = Emparejamiento(yo)
        private val fair = FairPlayHandshake()
        private var conFair = false
        private var clave: ByteArray? = null
        private var iv: ByteArray? = null
        private var espejo: Espejo? = null
        private var sonido: Sonido? = null
        @Volatile var reloj: Reloj? = null

        fun atender() {
            try {
                s.tcpNoDelay = true
                s.keepAlive = true
                val entra = BufferedInputStream(s.getInputStream())
                while (activo) {
                    val p = leerPedido(entra) ?: break
                    val r = try { responder(p) } catch (e: Exception) { salida.aviso("${p.metodo} ${p.ruta}: $e"); Respuesta(400) }
                    if (r.codigo != 200) salida.aviso("${p.metodo} ${p.ruta} → ${r.codigo}")
                    s.getOutputStream().apply { write(r.bytes(p)); flush() }
                    if (r.adios) break
                }
            } catch (e: Exception) { if (activo) salida.aviso("conexión: $e") }
            finally { cerrar(); synchronized(llave) { abiertas.remove(this) } }
        }

        fun cerrar() {
            soltarTodo()
            try { s.close() } catch (_: Exception) {}
        }

        private fun soltarTodo() {
            val eraDueno = synchronized(llave) { (dueno === this).also { if (it) dueno = null } }
            espejo?.cerrar(); espejo = null
            sonido?.cerrar(); sonido = null
            reloj?.cerrar(); reloj = null
            if (eraDueno) salida.fin()
        }

        private fun responder(p: Pedido): Respuesta {
            val ruta = p.ruta.substringBefore('?')
            return when {
                p.metodo == "GET" && ruta == "/info" -> Respuesta(cuerpo = info(p), tipo = PLIST)
                p.metodo == "POST" && ruta == "/pair-setup" -> Respuesta(cuerpo = yo.publica, tipo = OCTETOS)
                p.metodo == "POST" && ruta == "/pair-verify" ->
                    pareja.verificar(p.cuerpo)?.let { Respuesta(cuerpo = it, tipo = OCTETOS) } ?: Respuesta(470, adios = true)
                p.metodo == "POST" && ruta == "/fp-setup" -> {
                    val r = ByteArrayOutputStream()
                    fair.fairPlaySetup(p.cuerpo, r)
                    if (p.cuerpo.size == 164) conFair = true
                    if (r.size() == 0) Respuesta(421) else Respuesta(cuerpo = r.toByteArray(), tipo = OCTETOS)
                }
                p.metodo == "SETUP" -> abrir(leerPlist(p.cuerpo))
                p.metodo == "TEARDOWN" -> soltar(p)
                p.metodo == "RECORD" -> Respuesta(extra = mapOf("Audio-Latency" to "0", "Audio-Jack-Status" to "connected; type=analog"))
                p.metodo == "GET_PARAMETER" ->
                    if (String(p.cuerpo).contains("volume")) Respuesta(cuerpo = "volume: 0.0\r\n".toByteArray(), tipo = "text/parameters") else Respuesta()
                p.metodo == "SET_PARAMETER" -> { volumen(p); Respuesta() }
                p.metodo == "FLUSH" -> { sonido?.vaciar(); Respuesta() }
                p.metodo == "OPTIONS" -> Respuesta(extra = mapOf("Public" to "SETUP, RECORD, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET"))
                // El celular la manda cada 2 s: si deja de llegar, se fue del wifi y se suelta la TV.
                p.metodo == "POST" && ruta == "/feedback" -> { s.soTimeout = 15_000; Respuesta() }
                p.metodo == "POST" && ruta in setOf("/audioMode", "/command") -> Respuesta()
                else -> Respuesta(404)
            }
        }

        private fun volumen(p: Pedido) {
            if (p.cabeceras["content-type"]?.contains("text/parameters") != true) return
            val db = Regex("volume:\\s*(-?[0-9.]+)").find(String(p.cuerpo))?.groupValues?.get(1)?.toFloatOrNull() ?: return
            salida.volumen(if (db <= -30f) 0f else Math.pow(10.0, db.coerceAtMost(0f) / 20.0).toFloat())
        }

        private fun abrir(d: NSDictionary): Respuesta {
            val r = NSDictionary()
            val ekey = (d["ekey"] as? NSData)?.bytes()
            val eiv = (d["eiv"] as? NSData)?.bytes()
            if (ekey != null && eiv != null) {
                if (ekey.size != 72 || eiv.size != 16 || !conFair) return Respuesta(400)
                // Mientras un celular comparte, otro no puede quitarle la pantalla.
                val ocupado = synchronized(llave) {
                    val otro = dueno
                    if (otro != null && otro !== this && otro.s.inetAddress != s.inetAddress) true
                    else { if (otro != null && otro !== this) thread { otro.cerrar() }; dueno = this; false }
                }
                if (ocupado) return Respuesta(453, adios = true)
                clave = claveSesion(fair.decryptAesKey(ekey), pareja.secreto.takeIf { pareja.verificado })
                iv = eiv
                reloj?.cerrar()
                reloj = Reloj(s.inetAddress, numero(d["timingPort"]).toInt()).also { it.iniciar() }
                r.put("timingPort", reloj!!.puerto)
                r.put("eventPort", 0)
                salida.aviso("reloj ${d["timingProtocol"]} en ${numero(d["timingPort"])}")
                val equipo = (d["deviceID"] ?: d["macAddress"])?.toString().orEmpty().take(80)
                if (!salida.inicio((d["name"] as? NSString)?.content?.take(80).orEmpty(), equipo)) { soltarTodo(); return Respuesta(453, adios = true) }
            }
            val lista = d["streams"] as? NSArray
            if (lista != null) {
                val k = clave ?: return Respuesta(400)
                val abiertos = ArrayList<NSObject>()
                for (x in lista.array) {
                    val st = x as? NSDictionary ?: continue
                    val f = NSDictionary()
                    when (numero(st["type"])) {
                        110L -> {
                            espejo?.cerrar()
                            val e = Espejo(s.inetAddress, k, numero(st["streamConnectionID"]), salida)
                            espejo = e; e.iniciar()
                            f.put("type", 110); f.put("dataPort", e.puerto)
                        }
                        96L -> {
                            sonido?.cerrar()
                            val tipo = numero(st["ct"]).toInt()
                            salida.formatoSonido(tipo, numero(st["spf"]).toInt())
                            val a = Sonido(s.inetAddress, numero(st["controlPort"]).toInt(), k, iv!!, salida)
                            sonido = a; a.iniciar()
                            f.put("type", 96); f.put("dataPort", a.puertoDatos); f.put("controlPort", a.puertoControl)
                        }
                        else -> { salida.aviso("tipo de envío no soportado: ${numero(st["type"])}"); continue }
                    }
                    abiertos.add(f)
                }
                r.put("streams", NSArray(*abiertos.toTypedArray()))
            }
            return Respuesta(cuerpo = BinaryPropertyListWriter.writeToArray(r), tipo = PLIST)
        }

        private fun soltar(p: Pedido): Respuesta {
            val lista = if (p.cuerpo.isEmpty()) null else leerPlist(p.cuerpo)["streams"] as? NSArray
            if (lista == null || lista.count() == 0) { soltarTodo(); return Respuesta(adios = true) }
            for (x in lista.array) when (numero((x as? NSDictionary)?.get("type"))) {
                110L -> { espejo?.cerrar(); espejo = null; if (synchronized(llave) { dueno === this }) salida.pausa(true) }
                96L -> { sonido?.cerrar(); sonido = null }
            }
            return Respuesta()
        }

        private fun info(p: Pedido): ByteArray {
            val r = NSDictionary()
            if (p.cuerpo.isNotEmpty()) {
                val q = (leerPlist(p.cuerpo)["qualifier"] as? NSArray)?.array?.firstOrNull()?.toString()
                if (q == "txtAirPlay") r.put("txtAirPlay", NSData(Ficha.txt(ficha.airplay)))
                if (q == "txtRAOP") r.put("txtRAOP", NSData(Ficha.txt(ficha.raop)))
                return BinaryPropertyListWriter.writeToArray(r)
            }
            r.put("deviceID", ficha.aparato); r.put("macAddress", ficha.aparato)
            r.put("pk", NSData(ficha.clavePublica)); r.put("features", Ficha.RASGOS)
            r.put("name", ficha.nombre); r.put("pi", Ficha.PI); r.put("vv", 2L); r.put("statusFlags", 68L)
            r.put("keepAliveLowPower", true); r.put("keepAliveSendStatsAsBody", true)
            r.put("sourceVersion", Ficha.VERSION); r.put("model", Ficha.MODELO); r.put("initialVolume", 0.0)
            r.put("audioLatencies", NSArray(*listOf(100L, 101L).map { t -> NSDictionary().apply {
                put("type", t); put("audioType", "default"); put("inputLatencyMicros", 0L); put("outputLatencyMicros", false) } }.toTypedArray<NSObject>()))
            r.put("audioFormats", NSArray(*listOf(100L, 101L).map { t -> NSDictionary().apply {
                put("type", t); put("audioInputFormats", 0x3fffffcL); put("audioOutputFormats", 0x3fffffcL) } }.toTypedArray<NSObject>()))
            r.put("displays", NSArray(NSDictionary().apply {
                put("uuid", "e0ff8a27-6738-3d56-8a16-cc53aacee925"); put("widthPhysical", 0L); put("heightPhysical", 0L)
                put("width", ficha.ancho.toLong()); put("height", ficha.alto.toLong())
                put("widthPixels", ficha.ancho.toLong()); put("heightPixels", ficha.alto.toLong())
                put("rotation", false); put("refreshRate", 1.0 / ficha.cuadros); put("maxFPS", ficha.cuadros.toLong())
                put("overscanned", false); put("features", 14L)
            }))
            return BinaryPropertyListWriter.writeToArray(r)
        }
    }

    private class Respuesta(val codigo: Int = 200, val cuerpo: ByteArray = ByteArray(0), val tipo: String? = null,
                            val extra: Map<String, String> = emptyMap(), val adios: Boolean = false) {
        fun bytes(p: Pedido): ByteArray {
            val t = StringBuilder("${p.version} $codigo ${if (codigo == 200) "OK" else "Error"}\r\n")
            p.cabeceras["cseq"]?.let { t.append("CSeq: $it\r\n") }
            t.append("Server: AirTunes/${Ficha.VERSION}\r\n")
            extra.forEach { (k, v) -> t.append("$k: $v\r\n") }
            if (adios) t.append("Connection: close\r\n")
            if (tipo != null && cuerpo.isNotEmpty()) t.append("Content-Type: $tipo\r\n")
            t.append("Content-Length: ${cuerpo.size}\r\n\r\n")
            return t.toString().toByteArray(Charsets.ISO_8859_1) + cuerpo
        }
    }

    companion object {
        private const val PLIST = "application/x-apple-binary-plist"
        private const val OCTETOS = "application/octet-stream"
        private const val MAX_CUERPO = 1024 * 1024

        fun numero(o: NSObject?): Long = (o as? NSNumber)?.longValue() ?: 0L

        fun leerPlist(b: ByteArray): NSDictionary {
            // Solo el formato binario de Apple: así no se procesa XML que venga de la red.
            require(b.size > 8 && String(b, 0, 6, Charsets.ISO_8859_1) == "bplist") { "no es un plist binario" }
            return PropertyListParser.parse(b) as NSDictionary
        }

        fun leerPedido(e: InputStream): Pedido? {
            val primera = linea(e) ?: return null
            val t = primera.split(' ')
            if (t.size != 3) throw IllegalStateException("pedido inválido")
            val c = HashMap<String, String>()
            while (true) {
                val l = linea(e) ?: return null
                if (l.isEmpty()) break
                if (c.size > 60) throw IllegalStateException("demasiadas cabeceras")
                val i = l.indexOf(':')
                if (i > 0) c[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val n = c["content-length"]?.toIntOrNull() ?: 0
            if (n < 0 || n > MAX_CUERPO) throw IllegalStateException("cuerpo demasiado grande")
            val cuerpo = ByteArray(n)
            var i = 0
            while (i < n) { val k = e.read(cuerpo, i, n - i); if (k < 0) return null; i += k }
            return Pedido(t[0], t[1], t[2], c, cuerpo)
        }

        private fun linea(e: InputStream): String? {
            val b = StringBuilder()
            while (true) {
                val c = e.read()
                if (c < 0) return null
                if (c == 10) return b.toString().trimEnd('\r')
                if (b.length > 8192) throw IllegalStateException("línea demasiado larga")
                b.append(c.toChar())
            }
        }
    }
}
