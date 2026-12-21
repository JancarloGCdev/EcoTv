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
 * - Al entrar con la contrasena, el iPhone recibe un "token" de dispositivo para
 *   reconectarse solo, aunque la TV cambie el PIN. En la TV solo se guarda el
 *   hash SHA-256 de cada token.
 * - Tras 5 intentos fallidos desde una misma direccion se bloquea 60 segundos.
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
        pass.length < 6 -> "La contraseña debe tener al menos 6 caracteres."
        pass.length > 128 -> "La contraseña es demasiado larga."
        else -> null
    }

    /** Crea o reemplaza el perfil. Invalida todos los tokens anteriores. */
    @Synchronized
    fun setAccount(ctx: Context, user: String, pass: String) {
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val alg = pickAlg()
        val hash = pbkdf2(alg, pass, salt, ITERATIONS)
        sp(ctx).edit()
            .putString("user", user)
            .putString("salt", b64(salt))
            .putString("hash", b64(hash))
            .putString("alg", alg)
            .putInt("iter", ITERATIONS)
            .putString("tokens", "[]")
            .putString("p2pk", p2pDerive(ctx, pass))
            .commit()
        P2PAccess.onAccountChanged(ctx)
    }

    /**
     * Clave del acceso con ID (ver tsnet/p2p.go): PBKDF2-SHA256 de la
     * contrasena con el ID como sal. La pagina del iPhone calcula la misma a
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

    /** Borra el perfil y desconecta para siempre a los iPhone que entraban con el. */
    @Synchronized
    fun clearAccount(ctx: Context) {
        sp(ctx).edit().clear().commit()
        P2PAccess.onAccountChanged(ctx)
    }

    // ---------------- Tokens de dispositivo ----------------

    private fun tokens(ctx: Context): JSONArray =
        try { JSONArray(sp(ctx).getString("tokens", "[]")) } catch (_: Exception) { JSONArray() }

    @Synchronized
    fun newToken(ctx: Context): String {
        val raw = ByteArray(32).also { rnd.nextBytes(it) }
        val token = b64(raw)
        val list = tokens(ctx)
        list.put(JSONObject().put("h", b64(sha256(token))).put("t", System.currentTimeMillis()))
        // Se conservan solo los mas recientes.
        val trimmed = JSONArray()
        for (i in maxOf(0, list.length() - MAX_TOKENS) until list.length()) trimmed.put(list.get(i))
        sp(ctx).edit().putString("tokens", trimmed.toString()).commit()
        return token
    }

    @Synchronized
    fun tokenOk(ctx: Context, token: String): Boolean {
        if (!hasAccount(ctx) || token.length < 20) return false
        val h = sha256(token)
        val list = tokens(ctx)
        for (i in 0 until list.length()) {
            val stored = list.optJSONObject(i)?.optString("h") ?: continue
            if (MessageDigest.isEqual(h, unb64(stored))) return true
        }
        return false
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
        sp(ctx).edit().putString("tokens", kept.toString()).commit()
    }

    // ---------------- Limite de intentos ----------------

    private class Tries(var count: Int = 0, var first: Long = 0, var lockedUntil: Long = 0)
    private val tries = HashMap<String, Tries>()

    /** Las visitas desde internet llegan con este prefijo (ver StreamServer). */
    const val INTERNET = "internet:"
    // Ademas del limite por direccion, desde internet hay un limite para todos
    // juntos: quien pruebe claves desde muchas direcciones tambien se frena.
    private const val ALL_INTERNET = "internet:*"
    private const val MAX_FAILS_INTERNET = 20
    private const val LOCK_MS_INTERNET = 5 * 60_000L
    private const val WINDOW_MS = 10 * 60_000L

    private fun left(key: String): Int {
        val t = tries[key] ?: return 0
        val left = t.lockedUntil - System.currentTimeMillis()
        return if (left > 0) ((left + 999) / 1000).toInt() else 0
    }

    /** Segundos que faltan de bloqueo para esa direccion (0 = puede intentar). */
    @Synchronized
    fun lockedSeconds(ip: String): Int =
        maxOf(left(ip), if (ip.startsWith(INTERNET)) left(ALL_INTERNET) else 0)

    private fun bump(key: String, max: Int, lockMs: Long) {
        val now = System.currentTimeMillis()
        val t = tries.getOrPut(key) { Tries() }
        if (now - t.first > WINDOW_MS) { t.count = 0; t.first = now }
        t.count++
        if (t.count >= max) {
            t.count = 0
            t.first = now
            t.lockedUntil = now + lockMs
        }
    }

    @Synchronized
    fun failed(ip: String) {
        bump(ip, MAX_FAILS, LOCK_MS)
        if (ip.startsWith(INTERNET)) bump(ALL_INTERNET, MAX_FAILS_INTERNET, LOCK_MS_INTERNET)
    }

    @Synchronized
    fun succeeded(ip: String) {
        tries.remove(ip)
    }
}
