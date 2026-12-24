package com.tvespejo

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import org.json.JSONObject

/**
 * Lo que un equipo comparte en la TV: su pantalla, su cámara, fotos o videos.
 * Solo uno a la vez: el último reemplaza al anterior. Nada se guarda en la TV;
 * al terminar, lo recibido se pierde con la memoria.
 *
 *  - En vivo (pantalla, cámara): llegan cuadros y sonido por el ayudante (tsnet/emision.go).
 *  - Fotos y videos: la TV pide los trozos que necesita y el equipo se los manda.
 */
object Emision {
    private const val TAG = "TVEspejo"

    /** El equipo que comparte (una conexión con role=emitir). */
    interface Emisor {
        val quien: String
        fun decir(o: JSONObject)
        /** Termina: le dice por qué (si hay algo que decir) y cierra la conexión. */
        fun despedir(msg: String?)
    }

    enum class Modo(val titulo: String, val enVivo: Boolean) {
        PANTALLA("Pantalla compartida", true),
        CAMARA("Cámara en vivo", true),
        FOTO("Foto", false),
        VIDEO("Video", false),
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile var emisor: Emisor? = null; private set
    @Volatile var modo = Modo.FOTO; private set
    @Volatile var fuente: Fuente? = null; private set
    @Volatile var posicion = ""; private set
    @Volatile var ultimoDato = 0L; private set
    @Volatile private var ventana: EmisionActivity? = null

    private var video: EmisionVideo? = null
    private var sonido: EmisionSonido? = null
    private var superficie: Surface? = null

    /** El equipo empieza a compartir. */
    @Synchronized fun empezar(ctx: Context, e: Emisor, m: Modo) {
        val antes = emisor
        if (antes != null && antes !== e) antes.despedir("Ahora comparte ${e.quien}.")
        soltarMedios()
        emisor = e
        modo = m
        posicion = ""
        ultimoDato = System.currentTimeMillis()
        if (m.enVivo) {
            video = EmisionVideo({ w, h -> main.post { ventana?.tamano(w, h) } }) { e.decir(JSONObject().put("t", "clave")) }
                .also { it.superficie(superficie) }
        }
        val v = ventana
        if (v != null) {
            main.post { v.mostrar() }
            e.decir(JSONObject().put("t", "listo"))
            return
        }
        val c = ControlService.instance ?: ctx.applicationContext
        TvPower.despertar {
            if (emisor === e) try {
                c.startActivity(Intent(c, EmisionActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            } catch (x: Exception) {
                Log.w(TAG, "No se pudo abrir la ventana para compartir", x)
            }
        }
        // Sin el control activo (accesibilidad), Android puede impedir abrirla.
        main.postDelayed({
            if (emisor === e && ventana == null) terminar("La TV no dejó abrir la ventana. Activa el control de Calco en la TV (paso 1) e inténtalo de nuevo.")
        }, 7_000)
    }

    /** La página avisa la foto o el video que sigue. */
    @Synchronized fun medio(e: Emisor, o: JSONObject) {
        if (emisor !== e || modo.enVivo) return
        val tam = o.optLong("tam")
        val esVideo = o.optString("tipo") == "video"
        if (tam <= 0 || (!esVideo && tam > 24L shl 20)) return
        fuente?.close()
        val id = o.optInt("id")
        fuente = Fuente(id, tam,
            pedir = { b -> e.decir(JSONObject().put("t", "leer").put("id", id).put("b", b)) },
            olvidar = { e.decir(JSONObject().put("t", "olvida").put("id", id)) })
        modo = if (esVideo) Modo.VIDEO else Modo.FOTO
        val n = o.optInt("n", 1)
        posicion = if (n > 1) "${o.optInt("i") + 1} de $n" else ""
        main.post { ventana?.mostrar() }
    }

    fun datos(e: Emisor, d: ByteArray) {
        if (emisor !== e || d.size < 7) return
        ultimoDato = System.currentTimeMillis()
        if (!modo.enVivo) { fuente?.llego(d); return }
        when (d[0].toInt()) {
            1, 2 -> video?.poner(d[0].toInt() == 2, d[1].toInt() == 1, d)
            3 -> {
                val s = sonido ?: synchronized(this) {
                    if (emisor !== e) return
                    sonido ?: EmisionSonido().also { sonido = it; main.post { ventana?.pedirSonido() } }
                }
                s.poner(d)
            }
        }
    }

    /** Pausa, seguir, ir a un punto. */
    fun mando(e: Emisor, o: JSONObject) {
        if (emisor === e) main.post { ventana?.mando(o.optString("a"), o.optInt("ms")) }
    }

    fun zoom(e: Emisor, z: Float) { if (emisor === e) main.post { ventana?.zoom(z) } }

    /** El equipo dejó de compartir o se desconectó. */
    @Synchronized fun soltar(e: Emisor) {
        if (emisor !== e) return
        emisor = null
        soltarMedios()
        main.post { cerrarVentana() }
    }

    /** Se termina desde la TV (o por un problema). */
    @Synchronized fun terminar(msg: String?) {
        val e = emisor ?: return
        emisor = null
        soltarMedios()
        e.despedir(msg)
        main.post { cerrarVentana() }
    }

    /** Se olvida enseguida: si alguien comparte mientras se cierra, se abre una nueva. */
    @Synchronized private fun cerrarVentana() {
        if (emisor != null) return
        val v = ventana ?: return
        ventana = null
        v.finish()
    }

    private fun soltarMedios() {
        video?.cerrar(); video = null
        sonido?.cerrar(); sonido = null
        fuente?.close(); fuente = null
    }

    // ---- Lo que avisa la ventana ----

    @Synchronized fun abierta(v: EmisionActivity) {
        ventana = v
        val e = emisor
        if (e == null) { v.finish(); return }
        e.decir(JSONObject().put("t", "listo"))
    }

    @Synchronized fun cerrada(v: EmisionActivity) { if (ventana === v) ventana = null }

    /** Una ventana vieja que termina de cerrarse no le quita la superficie a la nueva. */
    @Synchronized fun superficie(v: EmisionActivity, s: Surface?) {
        if (ventana != null && ventana !== v) return
        superficie = s; video?.superficie(s)
    }

    fun decir(o: JSONObject) { emisor?.decir(o) }

    fun cuadros(): Int = video?.mostrados?.getAndSet(0) ?: 0
    fun saltados(): Int = video?.saltados?.get() ?: 0
    fun demora(): Int = video?.demora ?: 0
}
