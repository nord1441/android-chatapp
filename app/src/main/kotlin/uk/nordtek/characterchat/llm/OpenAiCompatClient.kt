package uk.nordtek.characterchat.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Client for OpenAI-compatible `/v1/chat/completions` APIs (OpenAI, Sakana, ...).
 * [baseUrl] has no path (e.g. `https://api.openai.com`); a trailing slash is tolerated.
 *
 * `LlmMessage.ToolResult.isError` has no field in this API; when true the content is prefixed with "Error: ".
 */
class OpenAiCompatClient(
    baseUrl: String,
    private val apiKey: String,
    private val http: OkHttpClient,
    override val capabilities: LlmCapabilities,
) : LlmClient {
    internal val base = baseUrl.trimEnd('/')

    private fun newRequest(path: String): Request.Builder =
        Request.Builder().url(base + path).header("Authorization", "Bearer $apiKey")

    override fun stream(request: LlmRequest): Flow<LlmEvent> = streamCall(
        http,
        { newRequest("/v1/chat/completions").post(buildBody(request).toString().toRequestBody(JSON_MEDIA)).build() },
    ) { src, emit ->
        if (capabilities.streaming) readStream(src, emit) else readSingle(src.readUtf8(), emit)
    }

    private suspend fun readStream(src: okio.BufferedSource, emit: suspend (LlmEvent) -> Unit) {
        val calls = sortedMapOf<Int, PartialCall>()
        var stopReason: String? = null
        var chars = 0
        var sawDone = false
        for (data in SseReader.dataLines(src)) {
            val payload = data.trim()
            if (payload == "[DONE]") { sawDone = true; break }
            if (payload.isEmpty()) continue
            val choice = try {
                Json.parseToJsonElement(payload).jsonObject["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            } catch (_: Exception) { null } ?: continue
            val delta = choice["delta"] as? JsonObject
            delta?.get("content")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                ?.let { chars += it.length; emit(LlmEvent.TextDelta(it)) }
            (delta?.get("tool_calls") as? JsonArray)?.forEach { el ->
                val tc = el.jsonObject
                val index = tc["index"]?.jsonPrimitive?.intOrNull ?: 0
                val p = calls.getOrPut(index) { PartialCall() }
                tc["id"]?.jsonPrimitive?.contentOrNull?.let { p.id = it }
                val fn = tc["function"] as? JsonObject
                fn?.get("name")?.jsonPrimitive?.contentOrNull?.let { p.name = it }
                fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { p.args.append(it) }
            }
            (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.let { stopReason = it }
        }
        diag("stream end: finish_reason=$stopReason done=$sawDone chars=$chars toolCalls=${calls.size}")
        for ((index, p) in calls) emit(LlmEvent.ToolCall(p.id ?: "call_$index", p.name ?: "", p.args.toString().ifEmpty { "{}" }))
        emit(LlmEvent.Done(stopReason))
    }

    private fun diag(message: String) {
        try { android.util.Log.i("LlmStream", message) } catch (_: Throwable) { }
    }

    private suspend fun readSingle(text: String, emit: suspend (LlmEvent) -> Unit) {
        val choice = try {
            Json.parseToJsonElement(text).jsonObject["choices"]!!.jsonArray[0].jsonObject
        } catch (e: Exception) {
            throw LlmException(LlmErrorKind.OTHER, "レスポンスを解析できません", e)
        }
        val message = choice["message"] as? JsonObject
        message?.get("content")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?.let { emit(LlmEvent.TextDelta(it)) }
        (message?.get("tool_calls") as? JsonArray)?.forEachIndexed { i, el ->
            val tc = el.jsonObject
            val fn = tc["function"]?.jsonObject
            emit(LlmEvent.ToolCall(
                tc["id"]?.jsonPrimitive?.contentOrNull ?: "call_$i",
                fn?.get("name")?.jsonPrimitive?.contentOrNull ?: "",
                fn?.get("arguments")?.jsonPrimitive?.contentOrNull ?: "{}",
            ))
        }
        emit(LlmEvent.Done((choice["finish_reason"] as? JsonPrimitive)?.contentOrNull))
    }

    override suspend fun listModels(): List<String> = try {
        listModelsOrThrow()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    override suspend fun listModelsOrThrow(): List<String> {
        val text = http.fetchTextOrThrow(newRequest("/v1/models").get().build())
        return try {
            Json.parseToJsonElement(text).jsonObject["data"]!!.jsonArray
                .mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
        } catch (e: Exception) {
            throw modelListUnreadable(e)
        }
    }

    private fun buildBody(r: LlmRequest): JsonObject = buildJsonObject {
        put("model", r.model)
        put("stream", capabilities.streaming)
        putJsonArray("messages") {
            add(buildJsonObject { put("role", "system"); put("content", r.system) })
            r.messages.forEach { add(messageJson(it)) }
        }
        if (r.tools.isNotEmpty()) {
            putJsonArray("tools") {
                r.tools.forEach { t ->
                    add(buildJsonObject {
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", Json.parseToJsonElement(t.inputSchemaJson))
                        }
                    })
                }
            }
        }
    }

    private fun messageJson(m: LlmMessage): JsonElement = when (m) {
        is LlmMessage.User -> buildJsonObject {
            put("role", "user")
            if (m.images.isEmpty()) put("content", m.text) else putJsonArray("content") {
                m.images.forEach { img ->
                    add(buildJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") { put("url", "data:${img.mimeType};base64,${img.base64}") }
                    })
                }
                if (m.text.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", m.text) })
            }
        }
        is LlmMessage.Assistant -> buildJsonObject {
            put("role", "assistant")
            if (m.text.isEmpty() && m.toolCalls.isNotEmpty()) put("content", JsonNull) else put("content", m.text)
            if (m.toolCalls.isNotEmpty()) putJsonArray("tool_calls") {
                m.toolCalls.forEach { c ->
                    add(buildJsonObject {
                        put("id", c.id)
                        put("type", "function")
                        putJsonObject("function") { put("name", c.name); put("arguments", c.argsJson) }
                    })
                }
            }
        }
        is LlmMessage.ToolResult -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", m.callId)
            put("content", if (m.isError) "Error: ${m.content}" else m.content)
        }
    }

    private class PartialCall { var id: String? = null; var name: String? = null; val args = StringBuilder() }

    private companion object { val JSON_MEDIA = "application/json".toMediaType() }
}
