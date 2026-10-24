package uk.nordtek.characterchat.memory

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Canonicalisation of Notion page / database / data source identifiers. */
object NotionIds {
    private val HEX32 = Regex("[0-9a-f]{32}")
    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val SEGMENT_TAIL = Regex("(?:^|-)([0-9a-f]{32})$")
    private const val COLLECTION = "collection://"

    /**
     * Returns the id as 32 lowercase hex characters, or null when [raw] is not exactly one of:
     * a UUID (dashed or not), `collection://<uuid>`, or an `https` notion.so / notion.site URL whose
     * last path segment ends in the id. Query strings and fragments are never consulted.
     */
    fun normalize(raw: String): String? {
        val s = raw.trim().lowercase()
        if (s.isEmpty() || s.length > 2048) return null
        bare(s)?.let { return it }
        if (s.startsWith(COLLECTION)) return bare(s.removePrefix(COLLECTION))
        if (s.startsWith("https://")) return fromUrl(s)
        return null
    }

    /** 32-hex id -> canonical dashed UUID form. */
    fun dashed(id32: String): String {
        require(HEX32.matches(id32))
        return "${id32.substring(0, 8)}-${id32.substring(8, 12)}-${id32.substring(12, 16)}-${id32.substring(16, 20)}-${id32.substring(20)}"
    }

    private fun bare(s: String): String? = when {
        HEX32.matches(s) -> s
        UUID.matches(s) -> s.replace("-", "")
        else -> null
    }

    private fun fromUrl(s: String): String? {
        if (s.contains("..") || s.contains("%2e") || s.contains('\\')) return null
        val url = s.toHttpUrlOrNull() ?: return null
        if (url.scheme != "https" || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (!isNotionHost(url.host)) return null
        val last = url.encodedPathSegments.lastOrNull { it.isNotEmpty() } ?: return null
        bare(last)?.let { return it }
        return SEGMENT_TAIL.find(last)?.groupValues?.get(1)
    }

    private fun isNotionHost(host: String): Boolean =
        host == "notion.so" || host.endsWith(".notion.so") || host == "notion.site" || host.endsWith(".notion.site") ||
            host == "notion.com" || host.endsWith(".notion.com")
}
