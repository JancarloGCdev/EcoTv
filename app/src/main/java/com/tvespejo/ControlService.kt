package com.tvespejo

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Servicio de accesibilidad: ejecuta el control remoto.
 * Android lo vuelve a conectar solo cada vez que la TV arranca; por eso
 * tambien es el que deja lista la TV al encender (igual que RustDesk), sin
 * depuracion inalambrica ni PC. La captura de pantalla solo empieza cuando
 * alguien mira (ver Hub).
 */
class ControlService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Primera instalación: se acaba de activar desde el paso 1. Se vuelve a
        // Calco y se sigue con el paso 2, sin que haya que buscar la app otra vez.
        val setup = System.currentTimeMillis() < setupUntil
        setupUntil = 0
        if (setup) {
            try {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            } catch (_: Exception) {}
            Handler(Looper.getMainLooper()).postDelayed({ Hub.start(this) }, 1200)
        } else if (Prefs.autoStart(this)) Hub.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun key(k: String): Boolean {
        val global = when (k) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> null
        }
        if (global != null) return performGlobalAction(global)

        if (Build.VERSION.SDK_INT >= 33) {
            val dpad = when (k) {
                "up" -> GLOBAL_ACTION_DPAD_UP
                "down" -> GLOBAL_ACTION_DPAD_DOWN
                "left" -> GLOBAL_ACTION_DPAD_LEFT
                "right" -> GLOBAL_ACTION_DPAD_RIGHT
                "ok" -> GLOBAL_ACTION_DPAD_CENTER
                else -> null
            }
            if (dpad != null) return performGlobalAction(dpad)
        }
        if (k == "enter") return imeEnter()
        return dpadFallback(k)
    }

    /** Android 12 o menor: mueve el foco a mano buscando el siguiente elemento. */
    private fun dpadFallback(k: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        if (k == "ok") {
            var n = focused
            while (n != null && !n.isClickable) n = n.parent
            return n?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        val dir = when (k) {
            "up" -> View.FOCUS_UP
            "down" -> View.FOCUS_DOWN
            "left" -> View.FOCUS_LEFT
            "right" -> View.FOCUS_RIGHT
            else -> return false
        }
        if (focused == null) {
            return firstFocusable(root)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
        }
        val next = focused.focusSearch(dir) ?: return false
        return next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private fun firstFocusable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocusable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            firstFocusable(c)?.let { return it }
        }
        return null
    }

    private fun imeEnter(): Boolean {
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (Build.VERSION.SDK_INT >= 30) {
            return node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return false
    }

    /** El campo de texto elegido en la TV, o null. Con el teclado abierto puede no ser la ventana activa. */
    private fun campo(): AccessibilityNodeInfo? = try {
        fun de(r: AccessibilityNodeInfo?) = r?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable && it.isEnabled }
        de(rootInActiveWindow) ?: windows.asSequence()
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .firstNotNullOfOrNull { de(it.root) }
    } catch (_: Exception) { null }

    /** ¿La TV está pidiendo texto? Solo se mira si hay un campo elegido, nunca lo que dice. */
    fun pideTexto(): Boolean = campo() != null

    fun setText(s: String): Boolean {
        val node = campo() ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** x, y entre 0 y 1 (proporcion de la pantalla). */
    fun tap(x: Float, y: Float): Boolean {
        val p = screenSize()
        val path = Path().apply { moveTo(x * p.x, y * p.y) }
        return gesture(path, 60)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val p = screenSize()
        val path = Path().apply {
            moveTo(x1 * p.x, y1 * p.y)
            lineTo(x2 * p.x, y2 * p.y)
        }
        return gesture(path, ms)
    }

    private fun gesture(path: Path, ms: Long): Boolean = dispatchGesture(
        GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
            .build(),
        null, null,
    )

    private fun screenSize(): Point {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val p = Point()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    companion object {
        /** Hasta cuándo volver a Calco al activarse (lo pone el paso 1). */
        @Volatile var setupUntil = 0L
        @Volatile
        var instance: ControlService? = null
            private set
    }
}
