package uk.nordtek.characterchat.character

/** Cleaning of text that ends up in the LLM system prompt (persona). Shared by the editor and the prompt builder. */
object PersonaText {
    const val MAX = 2000

    internal fun isBad(ch: Char): Boolean =
        ch.isISOControl() || ch == '\u2028' || ch == '\u2029' || ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
            ch == '\u200B' || ch == '\uFEFF'

    /** Line breaks kept (CR / CRLF become LF), every other control or bidi-override character removed, cut to [MAX]. */
    fun sanitize(raw: String): String {
        val out = StringBuilder(minOf(raw.length, MAX))
        var i = 0
        while (i < raw.length && out.length < MAX) {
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
}
