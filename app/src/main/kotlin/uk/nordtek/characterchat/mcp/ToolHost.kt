package uk.nordtek.characterchat.mcp

import uk.nordtek.characterchat.llm.ToolDef

/** Result of one tool execution; [content] is returned to the LLM verbatim. */
data class ToolResult(val content: String, val isError: Boolean)

/** Source of the tools offered to the LLM and their executor (implemented by McpHub). */
interface ToolHost {
    /** Tools to offer, names exactly as the LLM should call them. */
    suspend fun listTools(): List<ToolDef>

    suspend fun call(name: String, argsJson: String): ToolResult
}
