package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import uk.nordtek.characterchat.llm.ToolDef
import uk.nordtek.characterchat.mcp.DenyCode
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.mcp.ToolResult

/**
 * Wraps the hub so that tools of the Notion server ([notionServerId], exposed by McpHub as
 * `<serverId>__<tool>`) are filtered and audited by [policy]; tools of other servers pass through.
 * A denied call never reaches [inner].
 */
class PolicyToolHost(
    private val inner: ToolHost,
    private val policy: NotionScopePolicy,
    notionServerId: String,
) : ToolHost {
    private val prefix = "${notionServerId}__"

    init {
        // McpHub rewrites ids with other characters, which would make the prefix match fail open.
        require(SERVER_ID.matches(notionServerId)) { "invalid notion server id" }
    }

    override suspend fun listTools(): List<ToolDef> = inner.listTools().filter { t ->
        val bare = bareName(t.name)
        bare == null || policy.isExposed(bare)
    }

    override suspend fun call(name: String, argsJson: String): ToolResult {
        val bare = bareName(name) ?: return inner.call(name, argsJson)
        val verdict = try {
            policy.audit(bare, argsJson)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Verdict.Deny(GENERIC, DenyCode.UNVERIFIED)
        } catch (_: StackOverflowError) {
            Verdict.Deny(GENERIC, DenyCode.UNVERIFIED)
        }
        return when (verdict) {
            is Verdict.Allow -> inner.call(name, verdict.argsJson)
            is Verdict.Deny -> ToolResult("この操作は許可されていません: ${verdict.reason}", true, verdict.code)
        }
    }

    /** Bare Notion tool name, or null when [name] belongs to another server. Prefix match is case-insensitive (fail closed). */
    private fun bareName(name: String): String? =
        if (name.startsWith(prefix, ignoreCase = true)) name.substring(prefix.length) else null

    private companion object {
        val SERVER_ID = Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,39}")
        const val GENERIC = NotionScopePolicy.GENERIC_REASON
    }
}
