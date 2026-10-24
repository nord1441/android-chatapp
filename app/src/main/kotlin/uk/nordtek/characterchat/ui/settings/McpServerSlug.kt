package uk.nordtek.characterchat.ui.settings

import java.text.Normalizer
import java.util.Locale

/**
 * Generates the immutable MCP server id from the display name. The result always matches `[a-z][a-z0-9-]{0,31}`
 * (the repository's id rule): compatibility-decomposed (full-width letters become ASCII, accents drop), lower-cased,
 * every other character (Japanese, emoji, punctuation, whitespace) becomes a hyphen, hyphens collapse and are trimmed.
 * A result starting with a digit gets the prefix `s-` (the id must start with a letter). Empty results fall back to [FALLBACK]. Collisions with [taken] get `-2`, `-3`, ... within the 32-character limit.
 */
object McpServerSlug {
    const val FALLBACK = "server"
    const val MAX_LENGTH = 32

    fun generate(name: String, taken: Collection<String>): String {
        val takenLower = taken.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val base = base(name)
        if (base !in takenLower) return base
        var n = 2
        while (true) {
            val suffix = "-$n"
            val head = base.take(MAX_LENGTH - suffix.length).trimEnd('-')
            val candidate = head.ifEmpty { FALLBACK.take(MAX_LENGTH - suffix.length) } + suffix
            if (candidate !in takenLower) return candidate
            n++
        }
    }

    private fun base(name: String): String {
        val decomposed = Normalizer.normalize(name, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
        val sb = StringBuilder()
        for (ch in decomposed) {
            if (ch in 'a'..'z' || ch in '0'..'9') sb.append(ch)
            else if (ch.category == CharCategory.NON_SPACING_MARK) continue // accent left over from NFKD
            else if (sb.isNotEmpty() && sb.last() != '-') sb.append('-')
        }
        val slug = sb.toString().trim('-').let { if (it.firstOrNull()?.isDigit() == true) "s-$it" else it }
            .take(MAX_LENGTH).trimEnd('-')
        return slug.ifEmpty { FALLBACK }
    }

}
