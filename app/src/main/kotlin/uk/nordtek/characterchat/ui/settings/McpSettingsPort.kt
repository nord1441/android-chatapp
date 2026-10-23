package uk.nordtek.characterchat.ui.settings

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.McpToolListing
import uk.nordtek.characterchat.mcp.SaveResult

/**
 * What the MCP settings view model needs from the app (implemented by AppContainer, faked in tests). Everything goes
 * through container operations, which keep the Notion caches in sync; no repository or OAuth object is exposed.
 */
interface McpSettingsPort {
    val servers: Flow<List<McpServer>>

    /** Saves [server]; [bearerToken] null keeps the stored token. Throws on invalid input or storage failure. */
    suspend fun save(server: McpServer, bearerToken: String?): SaveResult
    suspend fun delete(serverId: String)
    suspend fun setEnabled(serverId: String, enabled: Boolean)
    suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean)

    /** Fail-soft: never throws except for cancellation. */
    suspend fun listTools(server: McpServer): McpToolListing

    /** Starts the OAuth login and returns the URL for a Custom Tab. */
    suspend fun beginLogin(server: McpServer): Uri
    suspend fun isLoggedIn(server: McpServer): Boolean
    suspend fun hasBearerToken(server: McpServer): Boolean
    suspend fun logout(serverId: String)

    /** The container's rule for servers the LLM can never reach (Notion-like URL that is not the exact Notion MCP URL). */
    fun isExcludedFromLlm(server: McpServer): Boolean
}
