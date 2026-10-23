package uk.nordtek.characterchat.ui.settings

/** Input rules for the character form. The persona goes into the LLM system prompt, so it is cleaned strictly. */
object CharacterInput {
    const val NAME_MAX = 40
    const val PERSONA_MAX = 2000
    const val MORPH_NAME_MAX = 100
    const val MAX_MORPH_ROWS = 8
    const val MAX_IDLE_MOTIONS = 20

    const val X_MIN = -1f
    const val X_MAX = 1f
    const val Y_MIN = -1f
    const val Y_MAX = 1f
    const val SCALE_MIN = 0.2f
    const val SCALE_MAX = 3.0f
    const val ROT_MIN = -180f
    const val ROT_MAX = 180f

    private fun isBad(ch: Char): Boolean =
        ch.isISOControl() || ch == ' ' || ch == ' ' || ch in '‪'..'‮' || ch in '⁦'..'⁩' ||
            ch == '​' || ch == '﻿'

    /** Persona: line breaks kept (CRLF / CR become LF), every other control or bidi-override character removed, cut to [PERSONA_MAX]. */
    fun sanitizePersona(raw: String): String {
        val out = StringBuilder(minOf(raw.length, PERSONA_MAX))
        var i = 0
        while (i < raw.length && out.length < PERSONA_MAX) {
            val ch = raw[i]
            when {
                ch == '\r' -> { out.append('\n'); if (i + 1 < raw.length && raw[i + 1] == '\n') i++ }
                ch == '\n' -> out.append('\n')
                isBad(ch) -> Unit
                else -> out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    /** Single-line text (name, morph name): every control character removed, cut to [max]. Not trimmed (typing). */
    fun sanitizeLine(raw: String, max: Int): String = raw.filterNot(::isBad).take(max)

    fun clampWeight(w: Float): Float = if (w.isNaN()) 0f else w.coerceIn(0f, 1f)
}
