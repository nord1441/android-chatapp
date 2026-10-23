package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import uk.nordtek.characterchat.mcp.ToolHost

/**
 * Resolves a page's direct parent by calling `notion-fetch` on the RAW (unwrapped) hub; this is the
 * app's own background lookup, never an LLM call. Successful resolutions are cached (bounded LRU).
 * [notionToolPrefix] is the hub prefix of the Notion server, e.g. `"<serverId>__"`.
 *
 * [clear] / [invalidate] (B3: database change, logout, a page known to have moved) drop cached parents; a lookup
 * that was in flight when [clear] ran does not write its (possibly stale) answer back.
 */
class FetchParentResolver(
    private val rawHost: ToolHost,
    private val notionToolPrefix: String,
    private val maxEntries: Int = 256,
) {
    private val cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > maxEntries
    }
    private var generation = 0L

    /** Normalized 32-hex parent id of [pageId], or null when unresolvable. Never throws (except cancellation). */
    suspend fun parentOf(pageId: String): String? {
        val id = NotionIds.normalize(pageId) ?: return null
        val gen = synchronized(cache) { cache[id]?.let { return it }; generation }
        val parent = try {
            val r = rawHost.call(notionToolPrefix + "notion-fetch", buildJsonObject { put("id", NotionIds.dashed(id)) }.toString())
            if (r.isError) null else NotionFetchParser.directParentId(r.content)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        synchronized(cache) { if (gen == generation) cache[id] = parent }
        return parent
    }

    /** Forgets every cached parent. */
    fun clear() = synchronized(cache) {
        generation++
        cache.clear()
    }

    /** Forgets the cached parent of [pageId] (any accepted id form; others are ignored). */
    fun invalidate(pageId: String) {
        val id = NotionIds.normalize(pageId) ?: return
        synchronized(cache) {
            generation++
            cache.remove(id)
        }
    }
}
