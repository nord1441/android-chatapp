package uk.nordtek.characterchat.mcp

/** One tool of an MCP server as the settings screen sees it. Name and description come from the (untrusted) server. */
data class McpToolInfo(val name: String, val description: String)

/** Outcome of listing a server's tools for the settings screen. Never carries exception text. */
sealed interface McpToolListing {
    enum class Kind { UNAUTHORIZED, TIMEOUT, FAILED }

    /** Tools reported by the server (may be empty). */
    data class Loaded(val tools: List<McpToolInfo>) : McpToolListing

    /** The Notion server: its tool set is fixed by the app's policy, the server is not asked. */
    data class Fixed(val toolNames: List<String>) : McpToolListing

    data class Failed(val kind: Kind) : McpToolListing
}
