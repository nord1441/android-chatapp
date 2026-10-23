package uk.nordtek.characterchat.mcp

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Credentials are bound to the server URL's origin, so editing a server to point elsewhere never leaks them. */
object McpOrigin {
    /** `scheme://host:port` (host lowercased, default port explicit), or null when [url] does not parse. */
    fun of(url: String): String? {
        val u = url.trim().toHttpUrlOrNull() ?: return null
        return "${u.scheme}://${u.host}:${u.port}"
    }
}
