package uk.nordtek.characterchat.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Extracts a page's direct parent id from a Notion MCP `notion-fetch` response.
 *
 * Assumed format (NOT verified against a live server, see docs/superpowers/manual-checks.md, Task 15):
 * optionally a JSON object whose `text` field holds the page text; the page text has a header with one
 * `<ancestor-path>` block whose first `<parent-… url="…"/>` tag is the direct parent, followed by
 * `<properties>` and `<content>`. Only the header (text before the first `<properties>` / `<content>`) is
 * read, so page body text cannot forge an ancestor path. Anything unexpected yields null (fail closed).
 */
object NotionFetchParser {
    private const val MAX_INPUT = 4_000_000
    private val BODY_START = Regex("<\\s*(properties|content)\\b", RegexOption.IGNORE_CASE)
    private val OPEN = Regex("<\\s*ancestor-path\\s*>", RegexOption.IGNORE_CASE)
    private val CLOSE = Regex("<\\s*/\\s*ancestor-path\\s*>", RegexOption.IGNORE_CASE)
    /** One ancestor tag with clean `name="value"` attributes (no `<`, `>` or `"` inside values). */
    private val BLOCK_TAG = Regex("\\s*<\\s*([a-z0-9-]+)((?:\\s+[A-Za-z_][-A-Za-z0-9_:.]*\\s*=\\s*\"[^\"<>]*\")*)\\s*/?\\s*>", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("\\s*([A-Za-z_][-A-Za-z0-9_:.]*)\\s*=\\s*\"([^\"]*)\"")
    private val TAG_END = Regex("\\s*/?\\s*")

    /** The direct parent's normalized 32-hex id, or null when it cannot be determined unambiguously. */
    fun directParentId(fetchOutput: String): String? {
        if (fetchOutput.length > MAX_INPUT) return null
        val text = unwrap(fetchOutput) ?: return null
        val header = BODY_START.find(text)?.let { text.substring(0, it.range.first) } ?: text
        val opens = OPEN.findAll(header).toList()
        val closes = CLOSE.findAll(header).toList()
        if (opens.size != 1 || closes.size != 1) return null
        val start = opens[0].range.last + 1
        val end = closes[0].range.first
        if (end < start) return null
        val block = header.substring(start, end)
        // The whole block must be a clean sequence of tags and the first one must be the parent tag.
        val tags = ArrayList<MatchResult>()
        var pos = 0
        while (true) {
            val m = BLOCK_TAG.matchAt(block, pos) ?: break
            tags += m
            pos = m.range.last + 1
        }
        if (tags.isEmpty() || block.substring(pos).isNotBlank()) return null
        val first = tags[0]
        if (!first.groupValues[1].lowercase().startsWith("parent-")) return null
        val url = singleUrlAttribute(first.groupValues[2]) ?: return null
        return NotionIds.normalize(url.replace("&amp;", "&"))
    }

    /**
     * The tag's attributes must be a clean sequence of `name="value"` pairs with exactly one `url`; anything
     * else (stray text from an unescaped quote in a title, duplicate url) means it may be spoofed -> null.
     */
    private fun singleUrlAttribute(attrs: String): String? {
        var pos = 0
        val urls = ArrayList<String>()
        while (true) {
            val m = ATTR.matchAt(attrs, pos) ?: break
            if (m.groupValues[1].equals("url", ignoreCase = true)) urls += m.groupValues[2]
            pos = m.range.last + 1
        }
        if (!TAG_END.matches(attrs.substring(pos))) return null
        return urls.singleOrNull()
    }

    private fun unwrap(raw: String): String? {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return raw
        val obj = try {
            Json.parseToJsonElement(trimmed) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val t = obj["text"] as? JsonPrimitive ?: return null
        return if (t.isString) t.content else null
    }
}
