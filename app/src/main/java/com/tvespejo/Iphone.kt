package com.tvespejo

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Surface
import com.calco.pantalla.Anuncio
import com.calco.pantalla.Ficha
import com.calco.pantalla.Formato
import com.calco.pantalla.Identidad
import com.calco.pantalla.Imagen
import com.calco.pantalla.Parlante
import com.calco.pantalla.Receptor
import com.calco.pantalla.Salida
import com.calco.pantalla.nanosANtp
import com.calco.pantalla.ntpANanos
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * La TV aparece en «Duplicar pantalla» del iPhone, el iPad y el Mac, siempre que
 * Calco esté encendido y en el mismo wifi. No hay que abrir nada en la TV.
 *
 * Quien está en el wifi puede intentarlo, así que la primera vez de cada equipo
 * alguien frente a la TV tiene que permitirlo; mientras tanto no se ve ni se oye
 * nada. Contra el abuso: un equipo rechazado espera 10 minutos y como mucho se
 * pregunta 6 veces cada 10 minutos.
 */
object Iphone : Salida {
    private const val TAG = "TVEspejo"
    private const val ESPERA_MS = 10 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var activo = false
    private var receptor: Receptor? = null
    private var anuncio: Anuncio? = null

    /** Con este nombre sale en la lista del iPhone; vacío si no se está ofreciendo. */
    @Volatile var nombre = ""; private set

    @Volatile var viva = false; private set
    @Volatile var permitido = false; private set
    @Volatile var quien = ""; private set
    @Volatile var suena = false; private set
    @Volatile var retraso = -1L; private set
    private var id = ""
    private var nivel = 1f
    @Volatile private var ventana: IphoneActivity? = null
    @Volatile private var viendose = false
    /** Se cuenta a las páginas conectadas: falta permitirlo, ya se ve o terminó. */
    @Volatile var cambio: ((JSONObject) -> Unit)? = null
    fun estado(): JSONObject? = if (!viva || (permitido && !viendose)) null
        else JSONObject().put("t", "duplica").put("on", true).put("quien", quien).put("pregunta", !permitido)
    private fun contar() { cambio?.invoke(estado() ?: JSONObject().put("t", "duplica").put("on", false)) }
    fun seVe() { if (viva && permitido) { viendose = true; contar() } }
    private val rechazados = HashMap<String, Long>()
    private val preguntas = ArrayList<Long>()

    private val parlante = Parlante(::aviso)
    val imagen = Imagen({ w, h -> main.post { ventana?.tamano(w, h) } }, ::aviso)

    private fun sp(c: Context) = c.getSharedPreferences("iphone", Context.MODE_PRIVATE)
    fun encendido(c: Context) = sp(c).getBoolean("encendido", true)

    /** Al apagarlo también se olvidan los equipos permitidos. */
    fun encender(c: Context, si: Boolean) {
        sp(c).edit().putBoolean("encendido", si).apply { if (!si) remove("permitidos") }.apply()
        if (si) { if (Hub.running) start(c) } else stop()
    }

    @Synchronized fun start(ctx: Context) {
        val c = ctx.applicationContext
        app = c
        if (activo || !encendido(c)) return
        activo = true
        thread(name = "iphone-inicio", isDaemon = true) { try { abrir(c) } catch (e: Exception) { Log.w(TAG, "iphone: no se pudo iniciar", e); stop() } }
    }

    @Synchronized private fun abrir(c: Context) {
        if (!activo || receptor != null) return
        val p = sp(c)
        val yo = p.getString("semilla", null)?.let { Identidad(Base64.decode(it, Base64.NO_WRAP)) }
            ?: Identidad.nueva().also { p.edit().putString("semilla", Base64.encodeToString(it.semilla, Base64.NO_WRAP)).apply() }
        // Android no deja leer la dirección real del aparato: se inventa una local y se guarda.
        val aparato = p.getString("aparato", null) ?: ByteArray(6).also { SecureRandom().nextBytes(it); it[0] = 0x02 }
            .joinToString(":") { "%02X".format(it) }.also { p.edit().putString("aparato", it).apply() }
        // La TV puede traer su propio receptor con su nombre: el de Calco se distingue.
        val n = "Calco " + Messages.tvName(c)
        val ficha = Ficha(n, aparato, yo.publica)
        val r = Receptor(ficha, yo, this).also { it.iniciar() }
        receptor = r
        nombre = n
        anunciar(c, ficha, r)
    }

    private fun anunciar(c: Context, f: Ficha, r: Receptor) {
        val a = Anuncio(c) { t ->
            aviso(t)
            // Sin red todavía (la TV acaba de encender): se intenta otra vez.
            if (t.startsWith("no se")) main.postDelayed({ synchronized(this) { if (receptor === r) { anuncio?.quitar(); anunciar(c, f, r) } } }, 30_000)
        }
        anuncio = a
        a.publicar(f, r.puerto)
    }

    @Synchronized fun stop() {
        activo = false
        nombre = ""
        anuncio?.quitar(); anuncio = null
        receptor?.let { r -> thread(isDaemon = true) { r.cerrar() } }; receptor = null
    }

    /** Se quita desde la TV. */
    @Synchronized fun cortar() { receptor?.let { r -> thread(isDaemon = true) { r.cortar() } } }

    // ---- Permiso ----

    private fun huella(s: String) = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()), Base64.NO_WRAP).take(24)
    private fun permitidos(c: Context) = sp(c).getStringSet("permitidos", null).orEmpty()

    @Synchronized fun permitir() {
        val c = app ?: return
        if (!viva || permitido) return
        // Los 20 más recientes bastan; el resto vuelve a preguntar.
        if (id.isNotEmpty()) sp(c).edit().putStringSet("permitidos", (permitidos(c).toList().takeLast(19) + id).toSet()).apply()
        permitido = true
        parlante.volumen(nivel)
        main.post { ventana?.mostrar() }
    }

    @Synchronized fun negar() {
        if (!viva) return
        rechazados[id] = System.currentTimeMillis() + ESPERA_MS
        cortar()
    }

    // ---- Lo que llega del iPhone ----

    @Synchronized override fun inicio(nombre: String, equipo: String): Boolean {
        val c = app ?: return false
        if (!activo || !TvPower.on) return false
        val h = if (equipo.isEmpty()) "" else huella(equipo)
        val conocido = h.isNotEmpty() && h in permitidos(c)
        val ahora = System.currentTimeMillis()
        if (!conocido) {
            if ((rechazados[h] ?: 0) > ahora) return false
            rechazados.values.removeAll { it <= ahora }
            preguntas.removeAll { ahora - it > ESPERA_MS }
            if (preguntas.size >= 6) return false
            preguntas.add(ahora)
        }
        id = h
        quien = Safe.line(nombre, 40).ifEmpty { "Un equipo Apple" }
        permitido = conocido; viendose = false; suena = false; retraso = -1; nivel = 1f; viva = true
        parlante.volumen(if (conocido) 1f else 0f)
        Log.i(TAG, "iphone: empieza (${if (conocido) "conocido" else "pregunta"})")
        if (!conocido) contar()
        val v = ventana
        if (v != null) { main.post { v.mostrar() }; return true }
        val x = ControlService.instance ?: c
        TvPower.despertar {
            if (viva) try {
                x.startActivity(Intent(x, IphoneActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            } catch (e: Exception) { Log.w(TAG, "iphone: no se pudo abrir la ventana", e); cortar() }
        }
        main.postDelayed({ if (viva && ventana == null) { aviso("la TV no dejó abrir la ventana"); cortar() } }, 7_000)
        return true
    }

    override fun formato(f: Formato) = imagen.formato(f)
    override fun video(cuadro: ByteArray, marca: Long) {
        imagen.cuadro(cuadro, ntpANanos(marca) / 1000)
        val u = imagen.ultimaMarca
        if (u > 0) receptor?.reloj?.retrasoMs(nanosANtp(u * 1000))?.let { retraso = it }
    }
    override fun formatoSonido(tipo: Int, muestras: Int) {
        aviso("sonido tipo $tipo, $muestras muestras")
        suena = true; parlante.iniciar(tipo)
        main.post { ventana?.pedirSonido() }
    }
    override fun sonido(cuadro: ByteArray) = parlante.poner(cuadro)
    @Synchronized override fun volumen(v: Float) { nivel = v; if (permitido) parlante.volumen(v) }
    override fun pausa(si: Boolean) {}

    @Synchronized override fun fin() {
        viva = false; permitido = false; suena = false; viendose = false
        contar()
        parlante.parar(); imagen.cerrar()
        aviso("terminó")
        main.post { cerrarVentana() }
    }

    override fun aviso(texto: String) { Log.i(TAG, "iphone: $texto") }

    // ---- Lo que avisa la ventana ----

    @Synchronized private fun cerrarVentana() {
        if (viva) return
        val v = ventana ?: return
        ventana = null
        v.finish()
    }

    @Synchronized fun abierta(v: IphoneActivity) { ventana = v; if (!viva) v.finish() }
    @Synchronized fun cerrada(v: IphoneActivity) { if (ventana === v) ventana = null }
    fun superficie(v: IphoneActivity, s: Surface?) { if (ventana == null || ventana === v) imagen.superficie(s) }
}
