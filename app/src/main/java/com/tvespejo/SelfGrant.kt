package com.tvespejo

import android.content.Context
import android.util.Log
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File

/**
 * Deja el permiso de compartir pantalla fijo, para que Android no vuelva a
 * preguntar tras apagar o desenchufar la TV.
 *
 * Usa la depuración de la propia TV (la misma que usa INSTALAR-EN-TV.bat
 * desde un PC): Calco se conecta a sí misma y la TV muestra una sola vez
 * «¿Permitir la depuración?». Quien está frente a la TV decide; si acepta,
 * Calco se da el permiso PROJECT_MEDIA y ya no hace falta nada más. Solo se
 * ejecuta ese comando, sobre la propia app.
 */
object SelfGrant {
    private const val TAG = "TVEspejo"

    sealed class Result {
        object Done : Result()
        object NoDebugging : Result()
        object Refused : Result()
        class Failed(val why: String) : Result()
    }

    @Volatile var working = false
        private set

    private fun keys(ctx: Context): AdbKeyPair {
        val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
        val priv = File(dir, "adbkey"); val pub = File(dir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
        return AdbKeyPair.read(priv, pub)
    }

    /** Se ejecuta en segundo plano; done llega en el hilo principal. */
    fun run(ctx: Context, done: (Result) -> Unit) {
        if (working) return
        working = true
        val app = ctx.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Thread {
            val r = try { grant(app) } catch (e: Exception) {
                Log.w(TAG, "No se pudo dejar el permiso fijo", e)
                Result.Failed(e.message ?: e.javaClass.simpleName)
            }
            working = false
            main.post { done(r) }
        }.start()
    }

    private fun grant(app: Context): Result {
        val port = listOf(5555).firstOrNull { open(it) } ?: return Result.NoDebugging
        // Espera a que acepten el aviso en la TV (hasta 2 minutos).
        val dadb = try {
            Dadb.create("127.0.0.1", port, keys(app), 3_000, 120_000)
        } catch (e: Exception) {
            return Result.Refused
        }
        dadb.use {
            val pkg = app.packageName
            val out = try { it.shell("appops set $pkg PROJECT_MEDIA allow") } catch (e: Exception) {
                return Result.Refused
            }
            Log.i(TAG, "Permiso fijo de pantalla: código ${out.exitCode} ${out.allOutput.trim()}")
        }
        return if (Hub.captureAutoAllowed(app)) Result.Done else Result.Failed("La TV no guardó el permiso")
    }

    private fun open(port: Int): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 800); true }
    } catch (_: Exception) { false }
}
