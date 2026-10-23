package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import uk.nordtek.characterchat.mcp.ToolHost

/**
 * Resolves a page's direct parent by calling `notion-fetch` on the RAW (unwrapped) hub; this is the
 * app's own background lookup, never an LLM call. Successful resolutions are cached (bounded LRU).
 * [notionToolPrefix] is the hub prefix of the Notion server, e.g. `"<serverId>__"`.
 */
class FetchParentResolver(
    private val rawHost: ToolHost,
    private val notionToolPrefix: String,
    private val maxEntries: Int = 256,
) {
    private val lock = Mutex()
    private val cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > maxEntries
    }

    /** Normalized 32-hex parent id of [pageId], or null when unresolvable. Never throws (except cancellation). */
    suspend fun parentOf(pageId: String): String? {
        val id = NotionIds.normalize(pageId) ?: return null
        lock.withLock { cache[id] }?.let { return it }
        val parent = try {
            val r = rawHost.call(notionToolPrefix + "notion-fetch", buildJsonObject { put("id", NotionIds.dashed(id)) }.toString())
            if (r.isError) null else NotionFetchParser.directParentId(r.content)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        lock.withLock { cache[id] = parent }
        return parent
    }
}
