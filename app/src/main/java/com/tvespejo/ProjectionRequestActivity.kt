package com.tvespejo

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Actividad invisible que pide el permiso de captura de pantalla y arranca
 * CaptureService. La abre Hub cuando un celular quiere mirar. Si el permiso
 * PROJECT_MEDIA quedo concedido con adb (INSTALAR-EN-TV.bat), Android
 * responde sin mostrar el dialogo y la captura empieza sola.
 */
class ProjectionRequestActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (CaptureService.capturing) {
            finish()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            // Desde Android 14 se pide la pantalla completa, sin elegir "una sola app".
            val ask = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
            @Suppress("DEPRECATION")
            startActivityForResult(ask, REQ)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo pedir la captura", e)
            finish()
        }
    }

    @Deprecated("API de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc) else startService(svc)
        } else {
            Log.w(TAG, "Captura rechazada (resultCode=$resultCode)")
        }
        finish()
    }

    companion object {
        private const val REQ = 1
        private const val TAG = "TVEspejo"

        fun launch(ctx: Context) {
            if (CaptureService.capturing) return
            try {
                ctx.startActivity(
                    Intent(ctx, ProjectionRequestActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo abrir ProjectionRequestActivity", e)
            }
        }
    }
}
