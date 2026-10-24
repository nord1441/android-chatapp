package uk.nordtek.characterchat.mcp

import uk.nordtek.characterchat.llm.ToolDef

/**
 * Why the Notion policy refused a call (machine-readable, not shown to the LLM): [POLICY] = the call itself is not
 * allowed (retrying never helps); [UNVERIFIED] = the scope could not be checked (offline, internal error), so a
 * later retry may succeed. Writers classify failures by this code, never by the message text.
 */
enum class DenyCode { POLICY, UNVERIFIED }

/** Result of one tool execution; [content] is returned to the LLM verbatim. [denial] is set only by the policy host. */
data class ToolResult(val content: String, val isError: Boolean, val denial: DenyCode? = null)

/** Source of the tools offered to the LLM and their executor (implemented by McpHub). */
interface ToolHost {
    /** Tools to offer, names exactly as the LLM should call them. */
    suspend fun listTools(): List<ToolDef>

    suspend fun call(name: String, argsJson: String): ToolResult
}
