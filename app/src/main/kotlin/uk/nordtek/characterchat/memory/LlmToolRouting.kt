package uk.nordtek.characterchat.memory

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uk.nordtek.characterchat.llm.ToolDef
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.mcp.ToolResult

/**
 * Which MCP servers the LLM may reach, and how (B2: the Notion policy is attached by server identity).
 *
 * - The ONE wrapped Notion server: among enabled servers whose URL passes [NotionAccess.isNotionMcpUrl] (exact
 *   `https://mcp.notion.com`) and whose id is a valid policy prefix, the one with the lowest id (string order).
 *   It is reachable only through [NotionAccess.llmToolHost] (PolicyToolHost).
 * - Every other enabled server that is "Notion-like" ([isNotionLike]: host or raw authority contains "notion",
 *   case-insensitive, or the URL does not parse) is EXCLUDED from the LLM entirely: second Notion servers, other
 *   ports, `notion.so`, look-alikes such as `notion.evil.com`. Fail closed: such a server cannot be wrapped (the
 *   policy handles one server id), and it must never be reachable unwrapped.
 * - All remaining enabled servers pass through untouched ([unwrappedServers]).
 *
 * Not covered (cannot be detected by URL): a self-hosted proxy on an unrelated host that relays to Notion.
 */
object NotionServers {
    private val POLICY_ID = Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,39}") // PolicyToolHost's accepted ids (leading letter/underscore, like the MCP id rule)

    fun isNotionLike(url: String): Boolean {
        val s = url.trim()
        val parsed = s.toHttpUrlOrNull() ?: return true
        if ("notion" in parsed.host.lowercase()) return true
        val authority = s.substringAfter("://", s).takeWhile { it != '/' && it != '?' && it != '#' }
        return "notion" in authority.lowercase()
    }

    /**
     * True when no route can ever reach [server] from the LLM: it is Notion-like but not the exact Notion MCP URL
     * (such a server is neither policy-wrapped nor in the unwrapped hub). The settings UI uses this same predicate.
     */
    fun isExcludedFromLlm(server: McpServer): Boolean =
        isNotionLike(server.url) && !NotionAccess.isNotionMcpUrl(server.url)

    fun chooseNotionServer(servers: List<McpServer>): McpServer? = servers
        .filter { it.enabled && POLICY_ID.matches(it.id) && NotionAccess.isNotionMcpUrl(it.url) }
        .minByOrNull { it.id }

    /** Enabled servers the LLM reaches without the Notion policy: never anything Notion-like. */
    fun unwrappedServers(servers: List<McpServer>): List<McpServer> =
        servers.filter { it.enabled && !isNotionLike(it.url) }
}

/** A [ToolHost] whose delegate is resolved again on every call, so server-list changes take effect at once. */
class SwitchingToolHost(private val resolve: suspend () -> ToolHost) : ToolHost {
    override suspend fun listTools(): List<ToolDef> = resolve().listTools()
    override suspend fun call(name: String, argsJson: String): ToolResult = resolve().call(name, argsJson)
}

/**
 * Routes `<notionServerId>__…` (prefix matched case-insensitively, like PolicyToolHost) to [notion] — the
 * policy-wrapped host — and everything else to [others], which never contains a Notion-like server. Listings are
 * filtered the same way, so a name can only be offered by the host that will execute it.
 *
 * The chat only reads Notion: of its tools just [CHAT_NOTION_TOOLS] are offered and executable here, with short
 * definitions of our own (the server's are thousands of tokens and are re-sent with every request). The app's
 * writers (memory, backup) do not go through this host.
 */
class NotionRoutedToolHost(
    notionServerId: String,
    private val notion: ToolHost,
    private val others: ToolHost,
) : ToolHost {
    private val prefix = "${notionServerId}__"

    private fun isNotion(name: String) = name.startsWith(prefix, ignoreCase = true)

    override suspend fun listTools(): List<ToolDef> =
        notion.listTools().mapNotNull { compact(it.name) } + others.listTools().filterNot { isNotion(it.name) }

    override suspend fun call(name: String, argsJson: String): ToolResult = when {
        !isNotion(name) -> others.call(name, argsJson)
        compact(name) == null -> ToolResult("この操作は許可されていません", true)
        else -> notion.call(name, argsJson)
    }

    /** Our definition for the Notion tool [name], or null when the chat does not use that tool. */
    private fun compact(name: String): ToolDef? =
        if (!isNotion(name)) null else CHAT_NOTION_TOOLS[name.substring(prefix.length)]?.copy(name = name)

    companion object {
        private val CHAT_NOTION_TOOLS: Map<String, ToolDef> = listOf(
            ToolDef(
                "notion-search", "過去の会話の記録を検索する。",
                """{"type":"object","properties":{"query":{"type":"string","description":"検索する言葉"},"page_size":{"type":"integer","description":"件数（既定10）"}},"required":["query"]}""",
            ),
            ToolDef(
                "notion-fetch", "検索で見つけた記録のページを読む。",
                """{"type":"object","properties":{"id":{"type":"string","description":"ページのIDまたはURL"}},"required":["id"]}""",
            ),
        ).associateBy { it.name }

        /** The bare names of the Notion tools the chat can use. */
        val CHAT_NOTION_TOOL_NAMES: Set<String> get() = CHAT_NOTION_TOOLS.keys
    }
}
