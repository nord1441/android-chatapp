package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.Flow
import okhttp3.Response

data class ToolDef(val name: String, val description: String, val inputSchemaJson: String)

data class LlmCapabilities(val streaming: Boolean, val tools: Boolean, val images: Boolean = false)

data class LlmImage(val mimeType: String, val base64: String)

sealed interface LlmMessage {
    data class User(val text: String, val images: List<LlmImage> = emptyList()) : LlmMessage
    data class Assistant(val text: String, val toolCalls: List<LlmEvent.ToolCall>) : LlmMessage
    data class ToolResult(val callId: String, val name: String, val content: String, val isError: Boolean) : LlmMessage
}

data class LlmRequest(val model: String, val system: String, val messages: List<LlmMessage>, val tools: List<ToolDef>)

sealed interface LlmEvent {
    data class TextDelta(val text: String) : LlmEvent
    /**
     * [signature] is an opaque provider token (Gemini `thoughtSignature`) that must be replayed unchanged with the call
     * in later requests; other providers ignore it.
     */
    data class ToolCall(val id: String, val name: String, val argsJson: String, val signature: String? = null) : LlmEvent
    data class Done(val stopReason: String?) : LlmEvent
}

enum class LlmErrorKind { INVALID_KEY, RATE_LIMIT, NETWORK, OTHER }

class LlmException(val kind: LlmErrorKind, message: String, cause: Throwable? = null, val httpCode: Int? = null) :
    Exception(message, cause)

interface LlmClient {
    val capabilities: LlmCapabilities
    fun stream(request: LlmRequest): Flow<LlmEvent>
    /** Model ids; empty on any failure (the chat falls back to a typed model name). */
    suspend fun listModels(): List<String>

    /** Like [listModels] but failures are thrown as [LlmException] (settings: connection test). Default = [listModels]. */
    suspend fun listModelsOrThrow(): List<String> = listModels()
}

/** Shared HTTP-error to [LlmException] mapping for all provider clients. Never includes request headers. */
internal object LlmErrors {
    private const val MAX_SERVER_MESSAGE = 300
    const val REDIRECT_MESSAGE = "サーバーがリダイレクトを返しました（対応していません）"

    fun fromResponse(response: Response): LlmException {
        val code = response.code
        if (code in 300..399) return LlmException(LlmErrorKind.OTHER, REDIRECT_MESSAGE, httpCode = code)
        val raw = try { response.peekBody(4096).string() } catch (_: Exception) { null } // up to 4 KB, UTF-8 decoded leniently
        val detail = raw?.let(::extractMessage)?.take(MAX_SERVER_MESSAGE)?.takeIf { it.isNotBlank() }
        val kind = when (code) {
            401, 403 -> LlmErrorKind.INVALID_KEY
            // Gemini reports an invalid API key as HTTP 400 INVALID_ARGUMENT / API_KEY_INVALID
            400 -> if (raw != null && (raw.contains("API_KEY_INVALID") || raw.contains("API key not valid"))) LlmErrorKind.INVALID_KEY else LlmErrorKind.OTHER
            429 -> LlmErrorKind.RATE_LIMIT
            else -> LlmErrorKind.OTHER
        }
        val label = when (kind) {
            LlmErrorKind.INVALID_KEY -> "APIキーが無効です"
            LlmErrorKind.RATE_LIMIT -> "リクエストが多すぎます"
            else -> "サーバーエラー"
        }
        return LlmException(kind, "$label (HTTP $code)" + (detail?.let { ": $it" } ?: ""), httpCode = code)
    }

    fun network(e: java.io.IOException) =
        LlmException(LlmErrorKind.NETWORK, "ネットワークエラー: ${e.javaClass.simpleName}", e)

    private fun extractMessage(body: String): String = try {
        val el = kotlinx.serialization.json.Json.parseToJsonElement(body)
        val obj = el as? kotlinx.serialization.json.JsonObject
        val err = obj?.get("error")
        val msg = ((err as? kotlinx.serialization.json.JsonObject)?.get("message")
            ?: err ?: obj?.get("message")) as? kotlinx.serialization.json.JsonPrimitive
        msg?.content ?: body
    } catch (_: Exception) { body }
}
