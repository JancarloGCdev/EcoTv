package com.tvespejo

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Perfil con usuario y contrasena (como la "contrasena permanente" de RustDesk).
 *
 * - La contrasena nunca se guarda: solo un hash PBKDF2 con sal aleatoria.
 * - Al entrar con la contrasena, el celular recibe un "token" de dispositivo para
 *   reconectarse solo, aunque la TV cambie el PIN. En la TV solo se guarda el
 *   hash SHA-256 de cada token.
 * - La contrasena y los tokens solo se aceptan por la conexion cifrada; por la
 *   direccion de casa, que va sin cifrar, solo vale el PIN (ver StreamServer).
 * - Tras 5 intentos fallidos desde una misma direccion se bloquea 1 minuto; si
 *   sigue fallando, cada bloqueo dura el doble (hasta 1 hora). La TV avisa en
 *   pantalla cada vez que bloquea.
 * - Las contrasenas nuevas deben tener 8 caracteres o mas y no ser de las
 *   faciles de adivinar.
 */
object Auth {
    private const val FILE = "tvespejo_auth"
    private const val ITERATIONS = 20_000
    private const val MAX_TOKENS = 20
    private const val MAX_FAILS = 5
    private const val LOCK_MS = 60_000L

    private val rnd = SecureRandom()

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)

    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())

    private fun pickAlg(): String = try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256"); "PBKDF2WithHmacSHA256"
    } catch (_: Exception) {
        "PBKDF2WithHmacSHA1"
    }

    private fun pbkdf2(alg: String, pass: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pass.toCharArray(), salt, iterations, 256)
        try {
            return SecretKeyFactory.getInstance(alg).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    // ---------------- Perfil ----------------

    fun accountUser(ctx: Context): String? = sp(ctx).getString("user", null)

    fun hasAccount(ctx: Context) = accountUser(ctx) != null

    /** Devuelve un mensaje de error, o null si los datos son validos. */
    fun validate(user: String, pass: String): String? = when {
        user.length < 2 || user.length > 32 -> "El usuario debe tener entre 2 y 32 caracteres."
        !user.all { it.isLetterOrDigit() || it in "._-" } -> "El usuario solo puede tener letras, números, punto, guion y guion bajo."
        pass.length < 8 -> "La contraseña debe tener al menos 8 caracteres."
        pass.length > 128 -> "La contraseña es demasiado larga."
        pass.all { it.isDigit() } -> "La contraseña no puede ser solo números. Mezcla letras y números."
        isWeak(user, pass) -> "Esa contraseña es muy fácil de adivinar. Prueba con dos o tres palabras y un número."
        else -> null
    }

    // Las mas usadas (sin numeros ni simbolos): "Password123" o "p@ssw0rd" tambien cuentan.
    private val COMMON = setOf(
        "password", "passwd", "contrasena", "contraseña", "clave", "secreto", "secret",
        "qwerty", "qwertyuiop", "asdfgh", "asdfghjkl", "zxcvbnm", "qazwsx", "abc", "abcd", "abcde",
        "iloveyou", "teamo", "teamomucho", "amor", "amorcito", "miamor", "admin", "administrador",
        "administrator", "root", "user", "usuario", "welcome", "bienvenido", "letmein", "hola",
        "holamundo", "holahola", "test", "monkey", "dragon", "football", "futbol", "soccer",
        "baseball", "master", "superman", "batman", "sunshine", "princess", "princesa", "shadow",
        "michael", "jordan", "familia", "jesus", "dios", "diosesamor", "colombia", "mexico",
        "argentina", "america", "nacional", "millonarios", "barcelona", "realmadrid", "google",
        "googletv", "android", "samsung", "kalley", "netflix", "tvespejo", "television", "pass",
    )

    private fun lettersOf(s: String) = s.filter { it.isLetter() }

    private fun leet(s: String) = s.map {
        when (it) { '0' -> 'o'; '1', '!' -> 'i'; '3' -> 'e'; '4', '@' -> 'a'; '5', '$' -> 's'; '7' -> 't'; else -> it }
    }.joinToString("")

    private fun isWeak(user: String, pass: String): Boolean {
        val p = pass.lowercase()
        if (p.toSet().size <= 3) return true // aaaaaaaa, abababab, 11112222
        if (lettersOf(p) in COMMON) return true
        // Una palabra comun con poco mas alrededor: "Password123!", "P@ssw0rd", "@dm1n2024"
        // (tambien cambiando 0->o, @->a, 1->i, etc.).
        for (c in listOf(p, leet(p))) {
            if (COMMON.any { c.contains(it) && c.replace(it, "").length < 6 }) return true
        }
        // Secuencias: 12345678, abcdefgh, 87654321
        val steps = p.zipWithNext { a, b -> b - a }.toSet()
        if (steps == setOf(1) || steps == setOf(-1)) return true
        // El usuario con poco mas: "juan2024" para el usuario "juan"
        val u = user.lowercase()
        if (u.length >= 2 && p.contains(u) && p.replace(u, "").length < 6) return true
        return false
    }

    /** Crea el perfil o lo reemplaza; al reemplazarlo invalida todos los tokens anteriores. */
    @Synchronized
    fun setAccount(ctx: Context, user: String, pass: String) {
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val alg = pickAlg()
        val hash = pbkdf2(alg, pass, salt, ITERATIONS)
        // La primera vez no se saca a quien ya entro con el codigo QR.
        val siguen = if (hasAccount(ctx)) "[]" else tokens(ctx).toString()
        sp(ctx).edit()
            .putString("user", user)
            .putString("salt", b64(salt))
            .putString("hash", b64(hash))
            .putString("alg", alg)
            .putInt("iter", ITERATIONS)
            .putString("tokens", siguen)
            .putString("p2pk", p2pDerive(ctx, pass))
            .commit()
        synchronized(frente) { frente.clear() }
        P2PAccess.llavesCambiaron(ctx)
    }

    /**
     * Clave del acceso con ID (ver tsnet/p2p.go): PBKDF2-SHA256 de la
     * contrasena con el ID como sal. La pagina del celular calcula la misma a
     * partir del ID y la contrasena que escribe la persona.
     */
    private const val P2P_ITERATIONS = 100_000

    private fun p2pDerive(ctx: Context, pass: String): String? = try {
        val salt = ("tvespejo-p2p:" + Prefs.p2pId(ctx)).toByteArray()
        pbkdf2("PBKDF2WithHmacSHA256", pass, salt, P2P_ITERATIONS).joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        null // Android muy antiguo sin PBKDF2-SHA256: sin acceso con ID
    }

    /** null si no hay perfil (o se creo con una version anterior: hay que guardarlo de nuevo). */
    fun p2pKey(ctx: Context): String? = if (hasAccount(ctx)) sp(ctx).getString("p2pk", null) else null

    fun checkPassword(ctx: Context, user: String, pass: String): Boolean {
        val p = sp(ctx)
        val stored = p.getString("user", null) ?: return false
        val salt = p.getString("salt", null) ?: return false
        val hash = p.getString("hash", null) ?: return false
        val alg = p.getString("alg", null) ?: return false
        val iter = p.getInt("iter", ITERATIONS)
        // Se calcula siempre el hash para que la respuesta tarde lo mismo.
        val calc = pbkdf2(alg, pass, unb64(salt), iter)
        val sameUser = stored.equals(user.trim(), ignoreCase = true)
        return MessageDigest.isEqual(calc, unb64(hash)) && sameUser
    }

    /** Borra el perfil y desconecta para siempre a los celulares que entraban con el. */
    @Synchronized
    fun clearAccount(ctx: Context) {
        sp(ctx).edit().clear().commit()
        P2PAccess.llavesCambiaron(ctx)
    }

    // ---------------- Tokens de dispositivo ----------------

    private fun tokens(ctx: Context): JSONArray =
        try { JSONArray(sp(ctx).getString("tokens", "[]")) } catch (_: Exception) { JSONArray() }

    private fun guardar(ctx: Context, list: JSONArray) {
        sp(ctx).edit().putString("tokens", list.toString()).commit()
        P2PAccess.llavesCambiaron(ctx)
    }

    /**
     * Llaves de los equipos que entraron con el codigo QR (no saben la contrasena).
     * Salen del token, que aqui no se guarda; solo abren el canal cifrado.
     */
    fun llavesDeEquipos(ctx: Context): List<String> {
        val list = tokens(ctx)
        return (0 until list.length()).mapNotNull { list.optJSONObject(it)?.optString("k")?.takeIf { k -> k.length == 64 } }
    }

    // Quien acaba de escanear el QR esta frente a la TV: por un rato puede poner una
    // contrasena nueva aunque haya olvidado la anterior.
    private const val FRENTE_MS = 15 * 60_000L
    private val frente = HashMap<String, Long>()
    fun marcarFrente(token: String) { synchronized(frente) { frente[tokenId(token)] = System.currentTimeMillis() + FRENTE_MS } }
    fun enFrente(token: String?): Boolean =
        token != null && synchronized(frente) { (frente[tokenId(token)] ?: 0L) > System.currentTimeMillis() }

    @Synchronized
    fun newToken(ctx: Context, name: String = "", didh: String = "", qr: Boolean = false): String {
        val raw = ByteArray(32).also { rnd.nextBytes(it) }
        val token = b64(raw)
        val list = tokens(ctx)
        val now = System.currentTimeMillis()
        list.put(JSONObject().put("h", b64(sha256(token))).put("t", now).put("l", now).put("n", Safe.line(name)).put("d", didh)
            .apply { if (qr) put("k", P2PAccess.sha256Hex("calco-equipo:$token")) })
        // Se conservan solo los mas recientes.
        val trimmed = JSONArray()
        for (i in maxOf(0, list.length() - MAX_TOKENS) until list.length()) trimmed.put(list.get(i))
        guardar(ctx, trimmed)
        return token
    }

    @Synchronized
    fun tokenOk(ctx: Context, token: String): Boolean {
        if (token.length < 20) return false // sin perfil tambien hay: los del codigo QR
        val h = sha256(token)
        val list = tokens(ctx)
        for (i in 0 until list.length()) {
            val stored = list.optJSONObject(i)?.optString("h") ?: continue
            if (MessageDigest.isEqual(h, unb64(stored))) return true
        }
        return false
    }

    // ---------------- Dispositivos recordados ----------------

    /** Identificador corto y publico de un token (parte de su hash): sirve para listarlo y quitarlo. */
    fun tokenId(token: String): String = b64(sha256(token)).take(10)

    /** Al conectarse con un token: guarda el nombre del equipo y la ultima vez que entro. */
    @Synchronized
    fun touchToken(ctx: Context, token: String, name: String) {
        val h = b64(sha256(token))
        val list = tokens(ctx)
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("h") != h) continue
            o.put("l", System.currentTimeMillis())
            if (name.isNotEmpty()) o.put("n", Safe.line(name))
            sp(ctx).edit().putString("tokens", list.toString()).commit()
            return
        }
    }

    /** Equipos que entran solos con el perfil: id, nombre, desde cuando y ultima vez. */
    @Synchronized
    fun devices(ctx: Context): List<JSONObject> {
        val list = tokens(ctx)
        val out = ArrayList<JSONObject>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            out.add(JSONObject()
                .put("id", o.optString("h").take(10))
                .put("n", o.optString("n"))
                .put("t", o.optLong("t"))
                .put("l", o.optLong("l", o.optLong("t"))))
        }
        return out
    }

    /** Huella del equipo al que se le dio ese token (para no dejarlo volver sin aprobación). */
    @Synchronized
    fun deviceOf(ctx: Context, id: String): Pair<String, String>? {
        if (id.length < 6) return null
        val list = tokens(ctx)
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("h").startsWith(id)) return Pair(o.optString("d"), o.optString("n"))
        }
        return null
    }

    /** Olvida un equipo recordado: tendra que volver a entrar con la contrasena. */
    @Synchronized
    fun revokeById(ctx: Context, id: String): Boolean {
        if (id.length < 6) return false
        val list = tokens(ctx)
        val kept = JSONArray()
        var removed = false
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("h").startsWith(id)) removed = true else kept.put(o)
        }
        if (removed) guardar(ctx, kept)
        return removed
    }

    @Synchronized
    fun revokeToken(ctx: Context, token: String) {
        val h = b64(sha256(token))
        val list = tokens(ctx)
        val kept = JSONArray()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("h") != h) kept.put(o)
        }
        if (kept.length() != list.length()) guardar(ctx, kept)
    }

    // ---------------- Limite de intentos ----------------

    private class Tries(
        var count: Int = 0, var first: Long = 0, var lockedUntil: Long = 0,
        var rounds: Int = 0, var last: Long = 0,
    )
    private val tries = HashMap<String, Tries>()

    /** Las visitas desde internet llegan con este prefijo (ver StreamServer). */
    const val INTERNET = "internet:"
    // Ademas del limite por direccion, desde internet hay un limite para todos
    // juntos: quien pruebe claves desde muchas direcciones tambien se frena.
    private const val ALL_INTERNET = "internet:*"
    private const val MAX_FAILS_INTERNET = 20
    private const val LOCK_MS_INTERNET = 5 * 60_000L
    private const val WINDOW_MS = 10 * 60_000L
    private const val MAX_LOCK_MS = 60 * 60_000L
    // Tras 1 hora sin fallos se olvida la escalada y el siguiente bloqueo vuelve a ser corto.
    private const val FORGET_MS = 60 * 60_000L

    private fun left(key: String): Int {
        val t = tries[key] ?: return 0
        val left = t.lockedUntil - System.currentTimeMillis()
        return if (left > 0) ((left + 999) / 1000).toInt() else 0
    }

    /** Segundos que faltan de bloqueo para esa direccion (0 = puede intentar). */
    @Synchronized
    fun lockedSeconds(ip: String): Int =
        maxOf(left(ip), if (ip.startsWith(INTERNET)) left(ALL_INTERNET) else 0)

    /** Cuenta un fallo; devuelve cuanto dura el bloqueo si este fallo lo provoca (0 si no). */
    private fun bump(key: String, max: Int, lockMs: Long): Long {
        val now = System.currentTimeMillis()
        if (tries.size > 500) tries.entries.removeAll { now - it.value.last > FORGET_MS && it.value.lockedUntil < now }
        val t = tries.getOrPut(key) { Tries() }
        if (now - t.last > FORGET_MS) t.rounds = 0
        t.last = now
        if (now - t.first > WINDOW_MS) { t.count = 0; t.first = now }
        t.count++
        if (t.count < max) return 0
        // Cada bloqueo seguido dura el doble: 1, 2, 4, 8… minutos, hasta 1 hora.
        val ms = minOf(lockMs shl minOf(t.rounds, 12), MAX_LOCK_MS)
        t.rounds++
        t.count = 0
        t.first = now
        t.lockedUntil = now + ms
        return ms
    }

    @Synchronized
    fun failed(ctx: Context, ip: String) {
        var ms = bump(ip, MAX_FAILS, LOCK_MS)
        if (ip.startsWith(INTERNET)) ms = maxOf(ms, bump(ALL_INTERNET, MAX_FAILS_INTERNET, LOCK_MS_INTERNET))
        if (ms > 0) alertTv(ctx, ms)
    }

    /** Aviso en la pantalla de la TV: alguien fallo muchas veces y se bloqueo el acceso. */
    fun alertTv(ctx: Context, ms: Long) {
        val min = (ms + 59_999) / 60_000
        MessageOverlay.show(
            ctx.applicationContext,
            "Varios intentos con contraseña o PIN equivocados. Acceso bloqueado $min min.",
            title = "Aviso de seguridad",
            showMs = 15_000L,
        )
    }

    @Synchronized
    fun succeeded(ip: String) {
        tries.remove(ip)
    }
}
