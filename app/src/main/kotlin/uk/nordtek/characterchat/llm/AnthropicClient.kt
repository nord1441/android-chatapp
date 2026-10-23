package uk.nordtek.characterchat.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException

/**
 * Client for the Anthropic Messages API (`/v1/messages`, streaming). [baseUrl] has no path; a trailing slash is tolerated.
 *
 * Message mapping: consecutive messages that map to the same role are merged into one message (Anthropic requires
 * alternating roles, and all `tool_result` blocks answering one assistant turn must share a single user message).
 * So `ToolResult`s (and plain `User` messages) following each other become blocks of one `user` message.
 */
class AnthropicClient(
    private val apiKey: String,
    private val http: OkHttpClient,
    baseUrl: String = "https://api.anthropic.com",
) : LlmClient {
    override val capabilities = LlmCapabilities(streaming = true, tools = true)
    private val base = baseUrl.trimEnd('/')

    private fun newRequest(path: String): Request.Builder =
        Request.Builder().url(base + path).header("x-api-key", apiKey).header("anthropic-version", API_VERSION)

    override fun stream(request: LlmRequest): Flow<LlmEvent> = channelFlow {
        val body = buildBody(request).toString().toRequestBody(JSON_MEDIA)
        val call = http.newCall(newRequest("/v1/messages").post(body).build())
        val reader = launch(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw LlmErrors.fromResponse(response)
                    val src = response.body?.source() ?: throw LlmException(LlmErrorKind.OTHER, "空のレスポンス")
                    readStream(src) { send(it) }
                }
            } catch (e: IOException) {
                if (call.isCanceled()) throw CancellationException("cancelled")
                throw LlmErrors.network(e)
            }
        }
        try { reader.join() } finally { call.cancel() } // collector cancellation cancels the call
    }

    private suspend fun readStream(src: okio.BufferedSource, emit: suspend (LlmEvent) -> Unit) {
        val tools = HashMap<Int, PartialTool>()
        var stopReason: String? = null
        var finished = false
        for (data in SseReader.dataLines(src)) {
            val ev = try { Json.parseToJsonElement(data.trim()).jsonObject } catch (_: Exception) { continue }
            val index = ev["index"]?.jsonPrimitive?.intOrNull ?: 0
            when (ev["type"]?.jsonPrimitive?.contentOrNull) {
                "content_block_start" -> (ev["content_block"] as? JsonObject)?.let { b ->
                    if (b["type"]?.jsonPrimitive?.contentOrNull == "tool_use") {
                        tools[index] = PartialTool(
                            b["id"]?.jsonPrimitive?.contentOrNull ?: "toolu_$index",
                            b["name"]?.jsonPrimitive?.contentOrNull ?: "",
                        )
                    }
                }
                "content_block_delta" -> (ev["delta"] as? JsonObject)?.let { d ->
                    when (d["type"]?.jsonPrimitive?.contentOrNull) {
                        "text_delta" -> d["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                            ?.let { emit(LlmEvent.TextDelta(it)) }
                        "input_json_delta" -> d["partial_json"]?.jsonPrimitive?.contentOrNull
                            ?.let { tools[index]?.args?.append(it) }
                    }
                }
                "content_block_stop" -> tools.remove(index)?.let {
                    emit(LlmEvent.ToolCall(it.id, it.name, it.args.toString().ifBlank { "{}" }))
                }
                "message_delta" -> (ev["delta"] as? JsonObject)?.get("stop_reason")?.jsonPrimitive?.contentOrNull
                    ?.let { stopReason = it }
                "message_stop" -> { finished = true }
                "error" -> throw streamError(ev["error"] as? JsonObject)
            }
            if (finished) break
        }
        emit(LlmEvent.Done(stopReason))
    }

    private fun streamError(err: JsonObject?): LlmException {
        val kind = when (err?.get("type")?.jsonPrimitive?.contentOrNull) {
            "authentication_error", "permission_error" -> LlmErrorKind.INVALID_KEY
            "rate_limit_error" -> LlmErrorKind.RATE_LIMIT
            else -> LlmErrorKind.OTHER
        }
        val msg = err?.get("message")?.jsonPrimitive?.contentOrNull?.take(MAX_ERROR_MESSAGE)
        return LlmException(kind, "サーバーエラー" + (msg?.let { ": $it" } ?: ""))
    }

    override suspend fun listModels(): List<String> = try {
        val call = http.newCall(newRequest("/v1/models").get().build())
        val text = suspendCancellableCoroutine<String?> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { cont.resumeWith(Result.success(null)) }
                override fun onResponse(call: Call, response: Response) {
                    val result = response.use { r ->
                        try { if (r.isSuccessful) r.body?.string() else null } catch (_: IOException) { null }
                    }
                    cont.resumeWith(Result.success(result))
                }
            })
        }
        if (text == null) emptyList()
        else Json.parseToJsonElement(text).jsonObject["data"]!!.jsonArray
            .mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun buildBody(r: LlmRequest): JsonObject = buildJsonObject {
        put("model", r.model)
        put("max_tokens", MAX_TOKENS)
        put("stream", true)
        put("system", r.system)
        put("messages", JsonArray(mergedMessages(r.messages)))
        if (r.tools.isNotEmpty()) {
            putJsonArray("tools") {
                r.tools.forEach { t ->
                    add(buildJsonObject {
                        put("name", t.name)
                        put("description", t.description)
                        put("input_schema", Json.parseToJsonElement(t.inputSchemaJson))
                    })
                }
            }
        }
    }

    private fun mergedMessages(messages: List<LlmMessage>): List<JsonElement> {
        val out = ArrayList<Pair<String, MutableList<JsonElement>>>()
        fun add(role: String, blocks: List<JsonElement>) {
            if (blocks.isEmpty()) return
            if (out.lastOrNull()?.first == role) out.last().second.addAll(blocks) else out.add(role to blocks.toMutableList())
        }
        for (m in messages) when (m) {
            is LlmMessage.User -> add("user", listOf(buildJsonObject { put("type", "text"); put("text", m.text) }))
            is LlmMessage.Assistant -> add("assistant", buildList {
                if (m.text.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", m.text) })
                m.toolCalls.forEach { c ->
                    add(buildJsonObject {
                        put("type", "tool_use")
                        put("id", c.id)
                        put("name", c.name)
                        put("input", parseObject(c.argsJson))
                    })
                }
            })
            is LlmMessage.ToolResult -> add("user", listOf(buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", m.callId)
                put("content", m.content)
                put("is_error", m.isError)
            }))
        }
        return out.map { (role, blocks) -> buildJsonObject { put("role", role); put("content", JsonArray(blocks)) } }
    }

    private fun parseObject(json: String): JsonObject =
        try { Json.parseToJsonElement(json) as? JsonObject } catch (_: Exception) { null } ?: JsonObject(emptyMap())

    private class PartialTool(val id: String, val name: String) { val args = StringBuilder() }

    private companion object {
        val JSON_MEDIA = "application/json".toMediaType()
        const val API_VERSION = "2023-06-01"
        const val MAX_TOKENS = 4096
        const val MAX_ERROR_MESSAGE = 300
    }
}
