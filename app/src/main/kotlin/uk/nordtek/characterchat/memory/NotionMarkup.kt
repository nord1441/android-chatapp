package uk.nordtek.characterchat.memory

import java.text.Normalizer

/**
 * Allowlist check for LLM-authored Notion-flavored Markdown. Plain text and a vetted set of layout tags
 * pass; anything that can reference existing Notion objects (synced blocks, pages, folders, custom
 * blocks, meeting notes, page/database mentions) or make Notion / a reader fetch an external URL
 * (images, embeds, files, bookmarks, citations, url-bearing attributes) is a violation. Unknown tags are
 * violations (fail closed). Both the original text and an NFKC / zero-width-stripped / entity-decoded
 * form are scanned.
 */
object NotionMarkup {
    private val DENIED_TAGS = setOf(
        "synced-block", "synced-block-reference", "folder", "custom-block", "meeting-notes", "image", "embed", "pdf",
        "file", "video", "audio", "bookmark", "external_object_instance", "mail", "page", "database", "data-source",
    )
    private val VETTED_TAGS = setOf(
        "br", "empty-block", "callout", "details", "summary", "columns", "column",
        "table", "colgroup", "col", "tr", "td", "th", "span",
    )
    private val ALLOWED_MENTIONS = setOf("mention-date", "mention-user")

    /** Quote-aware: a quoted attribute value may not contain `<` or `>`; the tag must then end with `>`. */
    private val TAG = Regex("<\\s*/?\\s*([A-Za-z][A-Za-z0-9_:.-]*)((?:[^<>\"']|\"[^\"<>]*\"|'[^'<>]*')*)")
    /** `<` that does not start a tag, a space-separated comparison or a number (`<_x`, `<!--`, `</_`): assembly bait. */
    private val NON_TAG_ANGLE = Regex("<(?![\\s\\p{L}\\p{N}/])|<\\s*/\\s*(?![A-Za-z])")
    private val ATTR = Regex("([A-Za-z_][-A-Za-z0-9_:.]*)\\s*(?:=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'<>]+)))?")
    private val IMAGE = Regex("!\\[")
    private val CITATION = Regex("\\[\\s*\\^")
    private val USER_URL = Regex("user://[A-Za-z0-9-]{1,64}")
    private val INVISIBLE = Regex("[\\u00AD\\u034F\\u180E\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\uFEFF]")
    private val ENTITY = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|lt|gt|quot|apos|amp);")

    /** A short Japanese reason naming the category (and ≤60 chars of the tag name), or null when allowed. */
    fun violation(text: String): String? {
        violationIn(text)?.let { return it }
        return violationIn(normalized(text))
    }

    /** NFKC, invisible characters stripped, HTML entities decoded (up to 3 levels), NFKC again. */
    internal fun normalized(text: String): String {
        var n = INVISIBLE.replace(Normalizer.normalize(text, Normalizer.Form.NFKC), "")
        repeat(3) { n = decodeEntities(n) }
        return INVISIBLE.replace(Normalizer.normalize(n, Normalizer.Form.NFKC), "")
    }

    private fun violationIn(s: String): String? {
        if (IMAGE.containsMatchIn(s)) return "本文に画像は使用できません"
        if (CITATION.containsMatchIn(s)) return "本文に引用（脚注）は使用できません"
        if (NON_TAG_ANGLE.containsMatchIn(s)) return "本文に「<」で始まる不正な記法があります"
        for (m in TAG.findAll(s)) {
            val name = m.groupValues[1].lowercase()
            val shown = name.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(60)
            val next = s.getOrNull(m.range.last + 1)
            // A tag left open at the end of the string is a violation too: a later insert could supply its attributes.
            if (next != '>') return "本文のタグの形式が正しくありません（$shown）"
            when {
                name in DENIED_TAGS -> return "本文に同期ブロック・埋め込み・外部参照は使用できません（$shown）"
                name.startsWith("mention-") && name !in ALLOWED_MENTIONS -> return "日付・ユーザー以外のメンションは使用できません（$shown）"
                name !in ALLOWED_MENTIONS && name !in VETTED_TAGS -> return "本文に未対応のタグがあります（$shown）"
            }
            if (!attributesSafe(name, m.groupValues[2])) return "本文のタグにURL等の属性は使用できません（$shown）"
        }
        return null
    }

    private fun attributesSafe(tag: String, attrs: String): Boolean {
        for (a in ATTR.findAll(attrs)) {
            val key = a.groupValues[1].lowercase()
            val value = a.groupValues[2].ifEmpty { a.groupValues[3] }.ifEmpty { a.groupValues[4] }
            if (tag == "mention-user" && key == "url" && USER_URL.matches(value)) continue
            if (URLISH_KEYS.any { key.contains(it) } || key == "style") return false
            if (looksLikeUrl(value)) return false
        }
        // Any remaining text that is not attribute syntax (stray quotes etc.) must not hide a URL either.
        return !looksLikeUrl(ATTR.replace(attrs, " "))
    }

    private val URLISH_KEYS = listOf("url", "src", "href", "source", "definition")

    private fun looksLikeUrl(v: String): Boolean {
        val l = v.lowercase()
        return "://" in l || "//" in l || "data:" in l || "www." in l || "url(" in l
    }

    private fun decodeEntities(s: String): String = ENTITY.replace(s) { m ->
        val e = m.groupValues[1]
        when {
            e == "lt" -> "<"
            e == "gt" -> ">"
            e == "quot" -> "\""
            e == "apos" -> "'"
            e == "amp" -> "&"
            e.startsWith("#x") || e.startsWith("#X") -> codePoint(e.drop(2).toIntOrNull(16))
            else -> codePoint(e.drop(1).toIntOrNull())
        }
    }

    private fun codePoint(cp: Int?): String =
        if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else "\uFFFD"
}
