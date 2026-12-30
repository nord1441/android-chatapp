package uk.nordtek.characterchat.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import uk.nordtek.characterchat.llm.ToolDef

/** Aggregates the tools of all enabled MCP servers as `<serverId>__<toolName>` and routes calls back. */
class McpHub(
    private val servers: Flow<List<McpServer>>,
    private val clientFactory: (McpServer) -> McpClient,
    private val callTimeoutMs: Long = CALL_TIMEOUT_MS,
    private val listTimeoutMs: Long = LIST_TIMEOUT_MS,
) : ToolHost {
    private class Route(val serverId: String, val tool: String)

    private val lock = Mutex()
    private val clients = HashMap<String, Pair<Pair<String, McpAuth>, McpClient>>()
    @Volatile private var routes: Map<String, Route>? = null
    /** Server id -> what a call to its tools answers because its last listing failed. */
    @Volatile private var failures: Map<String, ToolResult> = emptyMap()

    private class Listing(val tools: List<ToolDef>, val failure: ToolResult? = null)

    private suspend fun clientFor(s: McpServer): McpClient = lock.withLock {
        val key = s.url to s.auth
        val cached = clients[s.id]
        if (cached != null && cached.first == key) cached.second
        else clientFactory(s).also { clients[s.id] = key to it }
    }

    override suspend fun listTools(): List<ToolDef> {
        val enabled = servers.first().filter { it.enabled }
        val perServer = coroutineScope {
            enabled.map { s ->
                async {
                    try {
                        withTimeoutOrNull(listTimeoutMs) { Listing(clientFor(s).listToolsOrThrow()) }
                            ?: Listing(emptyList(), UNREACHABLE)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: McpUnauthorizedException) {
                        Listing(emptyList(), UNAUTHORIZED)
                    } catch (_: Exception) {
                        Listing(emptyList(), UNREACHABLE)
                    }
                }
            }.awaitAll()
        }
        val out = ArrayList<ToolDef>()
        val map = LinkedHashMap<String, Route>()
        enabled.forEachIndexed { i, s ->
            for (t in perServer[i].tools) {
                if (t.name in s.disabledTools) continue
                val exposed = exposedName(s.id, t.name)
                if (exposed in map) continue
                map[exposed] = Route(s.id, t.name)
                out += t.copy(name = exposed)
            }
        }
        routes = map
        failures = enabled.indices.mapNotNull { i -> perServer[i].failure?.let { enabled[i].id to it } }.toMap()
        return out
    }

    override suspend fun call(name: String, argsJson: String): ToolResult {
        // A failed listing is not final: ask again, and if it still fails say why instead of "unknown tool".
        if (routes == null || failureFor(name) != null) listTools()
        val route = routes?.get(name) ?: return failureFor(name) ?: UNKNOWN
        val server = servers.first().firstOrNull { it.id == route.serverId && it.enabled } ?: return UNKNOWN
        if (route.tool in server.disabledTools) return UNKNOWN
        return try {
            withTimeoutOrNull(callTimeoutMs) { clientFor(server).callTool(route.tool, argsJson) }
                ?: ToolResult("ツールがタイムアウトしました", true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ToolResult("ツールの実行に失敗しました", true)
        }
    }

    private fun failureFor(name: String): ToolResult? =
        failures.entries.firstOrNull { name.startsWith(exposedName(it.key, "")) }?.value

    private fun exposedName(serverId: String, tool: String): String {
        val raw = "${serverId}__$tool"
        return if (VALID.matches(raw)) raw else raw.replace(INVALID_CHARS, "_").take(64)
    }

    companion object {
        const val CALL_TIMEOUT_MS = 60_000L
        const val LIST_TIMEOUT_MS = 30_000L
        private val VALID = Regex("[a-zA-Z0-9_-]{1,64}")
        private val INVALID_CHARS = Regex("[^a-zA-Z0-9_-]")
        private val UNKNOWN = ToolResult("未知のツールです", true)
        private val UNAUTHORIZED = ToolResult("認証が必要です。設定からログインし直してください", true)
        private val UNREACHABLE = ToolResult("MCPサーバーとの通信に失敗しました", true)
    }
}
