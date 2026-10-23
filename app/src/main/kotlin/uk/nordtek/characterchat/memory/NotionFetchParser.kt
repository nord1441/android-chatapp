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
    private val PARENT_TAG = Regex("<\\s*parent-[a-z-]+\\b([^<>]*)>", RegexOption.IGNORE_CASE)
    private val URL_ATTR = Regex("(?:^|\\s)url\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)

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
        val tag = PARENT_TAG.find(block) ?: return null
        val url = URL_ATTR.find(tag.groupValues[1])?.groupValues?.get(1) ?: return null
        return NotionIds.normalize(url.replace("&amp;", "&"))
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
