package com.tvespejo

/**
 * Limpieza de todo texto que llega desde un celular antes de guardarlo,
 * mostrarlo o decirlo en voz alta. En la TV nada de esto se interpreta como
 * código (se muestra como texto plano y no pasa por ninguna IA), pero se
 * quitan trucos para engañar a quien lo lee:
 *  - caracteres de control y de formato invisibles (por ejemplo los que
 *    invierten el sentido del texto, U+202E, o los de ancho cero),
 *  - saltos de línea en nombres (un nombre no puede fingir ser otra línea
 *    del aviso, como "Aviso de seguridad"),
 *  - textos larguísimos.
 */
object Safe {
    /** Lo más largo que puede ser un mensaje: como un SMS, cabe en un par de líneas. */
    const val MENSAJE = 160

    private fun keep(cp: Int, newlines: Boolean): Boolean {
        if (newlines && cp == '\n'.code) return true
        return when (Character.getType(cp)) {
            Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.PRIVATE_USE.toInt(),
            Character.SURROGATE.toInt(), Character.UNASSIGNED.toInt(),
            Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> false
            else -> true
        }
    }

    // Los emojis compuestos (familia, banderas, tonos de piel) usan U+200D y
    // selectores de variación: se dejan para que se vean bien.
    private fun allowedFormat(cp: Int) = cp == 0x200D || cp in 0xFE00..0xFE0F || cp in 0xE0020..0xE007F

    private fun clean(s: String, max: Int, newlines: Boolean): String {
        val sb = StringBuilder()
        var count = 0
        var i = 0
        while (i < s.length && count < max) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            val c = if (cp == '\t'.code || cp == '\r'.code || (!newlines && cp == '\n'.code)) ' '.code else cp
            if (keep(c, newlines) || allowedFormat(c)) { sb.appendCodePoint(c); count++ }
        }
        var out = sb.toString()
        out = out.replace(Regex("[ \\u00A0]{2,}"), " ")
        if (newlines) out = out.replace(Regex("\n{3,}"), "\n\n")
        return out.trim()
    }

    /** Una sola línea (nombres de equipos, títulos). */
    fun line(s: String?, max: Int = 40): String = clean(s ?: "", max, newlines = false)

    /** Mensajes: se permiten saltos de línea (como mucho uno en blanco seguido). */
    fun text(s: String?, max: Int = MENSAJE): String = clean(s ?: "", max, newlines = true)
}
