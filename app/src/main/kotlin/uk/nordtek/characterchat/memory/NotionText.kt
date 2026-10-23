package uk.nordtek.characterchat.memory

import java.text.Normalizer

/**
 * Neutralizes text the APP itself writes to Notion (titles, summaries, property values) so it is inert
 * markup and passes [NotionScopePolicy] / [NotionMarkup]. Substitutions are VISIBLE characters that are
 * NFKC-stable (the policy scans an NFKC / entity-decoded form, so fullwidth `＜` would fold back to `<`):
 *
 * | input (or any char whose NFKC form contains it)  | output              |
 * |---------------------------------------------------|---------------------|
 * | `<` / `>` / `\`                                   | `‹` / `›` / `∖`     |
 * | `![`, `[^`, `://`, `notion.so`, `notion.site`     | `·` inserted inside |
 * | `&` starting an entity (`&#…`, `&name;`)          | `&·`                |
 * | 24+ hex digits in a row (UUIDs, hashes, ids)      | `·` every 8 digits  |
 * | control chars, format chars (except ZWJ)          | removed (`\t` → space; `\n` kept in summaries only) |
 *
 * Pattern matching runs on a "skeleton" (per-char NFKC, lowercase, whitespace / dashes / ZWJ removed), which is
 * stricter than every form the policy scans, so spacing tricks such as `https : //` or `1429 989f …` are caught.
 * Ordinary Japanese text (including fullwidth punctuation) is left unchanged.
 */
object NotionText {
    const val TITLE_MAX = 100
    const val SUMMARY_MAX = 1000

    private const val MARK = '·'
    private const val ELLIPSIS = "…"
    private const val ZWJ = 0x200D
    private const val HEX_RUN_MIN = 24
    private const val HEX_CHUNK = 8

    private val TITLE_SPACE = Regex("[ \\t\\n]+")
    private val BLANK_RUN = Regex("\\n{4,}")
    /** Each match breaks by inserting [MARK] before skeleton index (match start + offset). */
    private val PATTERNS: List<Pair<Regex, Int>> = listOf(
        Regex("://") to 1,
        Regex("notion\\.(?:so|site)") to 6,
        Regex("!\\[") to 1,
        Regex("\\[\\^") to 1,
        Regex("&(?=#|[a-z][a-z0-9]*;)") to 1,
    )
    private val HEX_RUN = Regex("[0-9a-f]{$HEX_RUN_MIN,}")

    /** Single line, at most [TITLE_MAX] code points (cut with `…`). */
    fun title(raw: String): String =
        truncate(breakPatterns(clean(raw, keepNewlines = false).replace(TITLE_SPACE, " ").trim()), TITLE_MAX)

    /** Multi-line, at most two consecutive blank lines, at most [SUMMARY_MAX] code points (cut with `…`). */
    fun summary(raw: String): String {
        val lines = clean(raw, keepNewlines = true).split('\n').joinToString("\n") { it.trimEnd() }
        return truncate(breakPatterns(lines.replace(BLANK_RUN, "\n\n\n").trim()), SUMMARY_MAX)
    }

    private fun clean(raw: String, keepNewlines: Boolean): String {
        val s = raw.replace("\r\n", "\n").replace('\r', '\n').replace('\u2028', '\n').replace('\u2029', '\n')
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            when {
                cp == '\n'.code -> sb.append(if (keepNewlines) '\n' else ' ')
                cp == '\t'.code -> sb.append(' ')
                cp == ZWJ -> sb.appendCodePoint(cp) // keeps emoji sequences; transparent in the skeleton
                type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() ||
                    type == Character.SURROGATE.toInt() || cp == 0x034F -> Unit
                else -> {
                    val n = nfkc(cp)
                    when {
                        '<' in n -> sb.append('‹')
                        '>' in n -> sb.append('›')
                        '\\' in n -> sb.append('∖')
                        else -> sb.appendCodePoint(cp)
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun breakPatterns(input: String): String {
        var s = input
        repeat(3) {
            val inserts = HashSet<Int>()
            val replaces = HashSet<Int>()
            val (sk, origin) = skeleton(s)
            fun breakBefore(k: Int) {
                if (k > 0 && origin[k] == origin[k - 1]) replaces += origin[k] else inserts += origin[k]
            }
            for ((re, offset) in PATTERNS) re.findAll(sk).forEach { breakBefore(it.range.first + offset) }
            HEX_RUN.findAll(sk).forEach { m ->
                var k = m.range.first + HEX_CHUNK
                while (k <= m.range.last) { breakBefore(k); k += HEX_CHUNK }
            }
            if (inserts.isEmpty() && replaces.isEmpty()) return s
            val sb = StringBuilder(s)
            for (at in (inserts + replaces).sortedDescending()) {
                if (at in replaces) {
                    sb.replace(at, at + Character.charCount(s.codePointAt(at)), MARK.toString())
                } else {
                    sb.insert(at, MARK)
                }
            }
            s = sb.toString()
        }
        return s
    }

    /** Per-char NFKC, lowercased, with whitespace / dashes / ZWJ / format chars dropped; origin[i] = source index. */
    private fun skeleton(s: String): Pair<String, IntArray> {
        val sk = StringBuilder(s.length)
        val origin = ArrayList<Int>(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            for (ch in nfkc(cp)) {
                val t = Character.getType(ch)
                val transparent = ch.isWhitespace() || t == Character.DASH_PUNCTUATION.toInt() ||
                    t == Character.FORMAT.toInt() || t == Character.NON_SPACING_MARK.toInt()
                if (!transparent) { sk.append(ch.lowercaseChar()); origin += i }
            }
            i += Character.charCount(cp)
        }
        return sk.toString() to origin.toIntArray()
    }

    private fun nfkc(cp: Int): String = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKC)

    private fun truncate(s: String, max: Int): String {
        if (s.codePointCount(0, s.length) <= max) return s
        return s.substring(0, s.offsetByCodePoints(0, max - 1)).trimEnd() + ELLIPSIS
    }
}
