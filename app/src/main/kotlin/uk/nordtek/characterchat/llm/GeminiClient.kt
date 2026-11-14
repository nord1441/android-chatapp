package uk.nordtek.characterchat.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Client for the Gemini API (`streamGenerateContent?alt=sse`). [baseUrl] has no path; a trailing slash is tolerated.
 * The API key is sent only in the `x-goog-api-key` header, never in the URL.
 *
 * Message mapping: `User` -> role `user` text part; `Assistant` -> role `model` (text part if non-empty, then one
 * `functionCall` part per call); `ToolResult` -> role `user` with a `functionResponse` part named after
 * [LlmMessage.ToolResult.name] (Gemini has no call ids) whose response is `{"result": content}` or, for errors,
 * `{"error": content}`. Consecutive messages that map to the same role are merged into one content with several
 * parts (Gemini expects alternating roles, and all responses to parallel calls belong in one `user` content).
 *
 * `thoughtSignature`: read from the part that carries a `functionCall` and stored on [LlmEvent.ToolCall.signature];
 * a signature on a non-call part is attached to the next call without its own (dropped when no call follows).
 * It is echoed back as `thoughtSignature` next to `functionCall` in the replayed model message. Parallel calls
 * keep their own signature (Gemini only signs the first).
 *
 * Gemini sends no call ids, so emitted [LlmEvent.ToolCall]s get the id `<name>_<n>`, `n` being the running index of
 * function calls within the response.
 *
 * Tool parameter schemas are sanitized by [sanitizeSchema] because Gemini accepts only an OpenAPI subset.
 */
class GeminiClient(
    private val apiKey: String,
    private val http: OkHttpClient,
    baseUrl: String = "https://generativelanguage.googleapis.com",
) : LlmClient {
    override val capabilities = LlmCapabilities(streaming = true, tools = true, images = true)
    internal val base = baseUrl.trimEnd('/')

    private fun newRequest(url: HttpUrl): Request.Builder = Request.Builder().url(url).header("x-goog-api-key", apiKey)

    private fun streamUrl(model: String): HttpUrl = base.toHttpUrl().newBuilder()
        .addPathSegments("v1beta/models")
        .addPathSegment(model.removePrefix("models/") + ":streamGenerateContent")
        .addQueryParameter("alt", "sse")
        .build()

    override fun stream(request: LlmRequest): Flow<LlmEvent> = streamCall(
        http,
        { newRequest(streamUrl(request.model)).post(buildBody(request).toString().toRequestBody(JSON_MEDIA)).build() },
    ) { src, emit -> readStream(src, emit) }

    private suspend fun readStream(src: okio.BufferedSource, emit: suspend (LlmEvent) -> Unit) {
        var stopReason: String? = null
        var callIndex = 0
        // A signature carried by a non-call part (text/empty part) is kept for the next call lacking its own.
        var pendingSignature: String? = null
        for (data in SseReader.dataLines(src)) {
            val ev = try { Json.parseToJsonElement(data.trim()).jsonObject } catch (_: Exception) { continue }
            (ev["error"] as? JsonObject)?.let { throw streamError(it) }
            ev["promptFeedback"]?.let { (it as? JsonObject)?.get("blockReason")?.str()?.let { r -> stopReason = r } }
            val cand = (ev["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
            val parts = (cand["content"] as? JsonObject)?.get("parts") as? JsonArray
            for (part in parts.orEmpty()) {
                val p = part as? JsonObject ?: continue
                if ((p["thought"] as? JsonPrimitive)?.booleanOrNull == true) continue
                p["text"].str()?.takeIf { it.isNotEmpty() }?.let { emit(LlmEvent.TextDelta(it)) }
                val partSignature = p["thoughtSignature"].str()?.takeIf { it.isNotEmpty() }
                val fc = p["functionCall"] as? JsonObject
                val callName = fc?.get("name").str()
                if (fc != null && callName != null) {
                    val args = (fc["args"] as? JsonObject) ?: JsonObject(emptyMap())
                    val sig = partSignature ?: pendingSignature
                    pendingSignature = null
                    emit(LlmEvent.ToolCall("${callName}_${callIndex++}", callName, args.toString(), sig))
                } else if (partSignature != null) {
                    pendingSignature = partSignature
                }
            }
            cand["finishReason"].str()?.let { stopReason = it }
        }
        emit(LlmEvent.Done(stopReason))
    }

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun streamError(err: JsonObject): LlmException {
        val status = err["status"].str()
        val code = (err["code"] as? JsonPrimitive)?.intOrNull
        val msg = err["message"].str()
        val kind = when {
            status == "UNAUTHENTICATED" || status == "PERMISSION_DENIED" || code == 401 || code == 403 -> LlmErrorKind.INVALID_KEY
            msg?.contains("API key not valid") == true -> LlmErrorKind.INVALID_KEY
            status == "RESOURCE_EXHAUSTED" || code == 429 -> LlmErrorKind.RATE_LIMIT
            else -> LlmErrorKind.OTHER
        }
        return LlmException(kind, "サーバーエラー" + (msg?.take(MAX_ERROR_MESSAGE)?.let { ": $it" } ?: ""))
    }

    /** Lists models supporting `generateContent` (ids without the `models/` prefix); empty on any failure. */
    override suspend fun listModels(): List<String> = try {
        listModelsOrThrow()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    override suspend fun listModelsOrThrow(): List<String> {
        val out = ArrayList<String>()
        var token: String? = null
        for (page in 0 until MAX_PAGES) {
            val url = base.toHttpUrl().newBuilder().addPathSegments("v1beta/models").addQueryParameter("pageSize", "1000")
                .apply { token?.let { addQueryParameter("pageToken", it) } }.build()
            val text = http.fetchTextOrThrow(newRequest(url).get().build())
            try {
                val root = Json.parseToJsonElement(text).jsonObject
                root["models"]!!.jsonArray.forEach { m ->
                    val o = m.jsonObject
                    val methods = (o["supportedGenerationMethods"] as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
                    if ("generateContent" in methods) o["name"].str()?.let { out.add(it.removePrefix("models/")) }
                }
                token = root["nextPageToken"].str()?.takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                throw modelListUnreadable(e)
            }
            if (token == null) break
        }
        return out
    }

    private fun buildBody(r: LlmRequest): JsonObject = buildJsonObject {
        if (r.system.isNotBlank()) putJsonObject("systemInstruction") {
            putJsonArray("parts") { add(buildJsonObject { put("text", r.system) }) }
        }
        put("contents", JsonArray(mergedContents(r.messages)))
        if (r.tools.isNotEmpty()) {
            putJsonArray("tools") {
                add(buildJsonObject {
                    putJsonArray("functionDeclarations") {
                        r.tools.forEach { t ->
                            add(buildJsonObject {
                                put("name", t.name)
                                put("description", t.description)
                                val params = try { sanitizeSchema(Json.parseToJsonElement(t.inputSchemaJson)) } catch (_: Exception) { null }
                                // Gemini rejects an object schema without properties, so omit `parameters` then.
                                if (params is JsonObject && (params["properties"] as? JsonObject)?.isNotEmpty() == true) put("parameters", params)
                            })
                        }
                    }
                })
            }
        }
    }

    private fun mergedContents(messages: List<LlmMessage>): List<JsonElement> {
        val out = ArrayList<Pair<String, MutableList<JsonElement>>>()
        fun add(role: String, parts: List<JsonElement>) {
            if (parts.isEmpty()) return
            if (out.lastOrNull()?.first == role) out.last().second.addAll(parts) else out.add(role to parts.toMutableList())
        }
        for (m in messages) when (m) {
            is LlmMessage.User -> add("user", buildList {
                m.images.forEach { img ->
                    add(buildJsonObject { putJsonObject("inline_data") { put("mime_type", img.mimeType); put("data", img.base64) } })
                }
                if (m.text.isNotEmpty() || m.images.isEmpty()) add(buildJsonObject { put("text", m.text) })
            })
            is LlmMessage.Assistant -> add("model", buildList {
                if (m.text.isNotEmpty()) add(buildJsonObject { put("text", m.text) })
                m.toolCalls.forEach { c ->
                    add(buildJsonObject {
                        putJsonObject("functionCall") { put("name", c.name); put("args", parseObject(c.argsJson)) }
                        c.signature?.let { put("thoughtSignature", it) }
                    })
                }
            })
            is LlmMessage.ToolResult -> add("user", listOf(buildJsonObject {
                putJsonObject("functionResponse") {
                    put("name", m.name)
                    putJsonObject("response") { put(if (m.isError) "error" else "result", m.content) }
                }
            }))
        }
        return out.map { (role, parts) -> buildJsonObject { put("role", role); put("parts", JsonArray(parts)) } }
    }

    private fun parseObject(json: String): JsonObject =
        try { Json.parseToJsonElement(json) as? JsonObject } catch (_: Exception) { null } ?: JsonObject(emptyMap())

    internal companion object {
        private val JSON_MEDIA = "application/json".toMediaType()
        private const val MAX_ERROR_MESSAGE = 300
        private const val MAX_PAGES = 5
        private val ALLOWED = setOf("type", "properties", "required", "items", "enum", "description", "format", "nullable")

        /**
         * Reduces a JSON Schema to the subset Gemini accepts, recursively through `properties` values and `items`.
         * - Only `type, properties, required, items, enum, description, format, nullable` are kept; everything else
         *   (`$schema`, `additionalProperties`, `$ref`, `$defs`, `default`, `examples`, `title`, ...) is dropped.
         *   Property *names* are never filtered (a property called "title" survives).
         * - A `type` array such as `["string","null"]` becomes the first non-null type plus `nullable: true`.
         * - `anyOf`/`oneOf` collapse to the first non-`null` branch (sanitized, merged with the sibling keys, where the
         *   siblings win, e.g. `description`); a `{"type":"null"}` branch sets `nullable: true`.
         * - `allOf` merges all branches (earlier keys win; `properties` maps are merged, `required` is unioned).
         * - A nested schema that still has no `type` (bare `$ref`, `{}`) becomes `type: "string"`, and a nested
         *   `object` without properties also becomes `string` (Gemini rejects both): a documented lossy fallback.
         * - Numeric/boolean `enum`s (also when `type` is missing) become string enums with `type: "string"`.
         * - An `array` without `items` gets `items: {"type":"string"}`.
         * - `required` entries naming absent properties are removed.
         * The top-level schema is never given a default type. Whether `parameters` is sent at all is decided by the
         * caller (omitted when there are no properties).
         */
        fun sanitizeSchema(el: JsonElement): JsonElement {
            val o = el as? JsonObject ?: return el
            return node(o, top = true, finalize = true)
        }

        private fun node(o: JsonObject, top: Boolean, finalize: Boolean): JsonObject {
            val m = LinkedHashMap<String, JsonElement>()
            for ((k, v) in o) {
                if (k !in ALLOWED) continue
                when (k) {
                    "type" -> if (v is JsonArray) {
                        val types = v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        types.firstOrNull { it != "null" }?.let { m["type"] = JsonPrimitive(it) }
                        if ("null" in types) m["nullable"] = JsonPrimitive(true)
                    } else m[k] = v
                    "properties" -> if (v is JsonObject) m[k] = JsonObject(v.mapValues { node(it.value as? JsonObject ?: JsonObject(emptyMap()), false, true) })
                    "items" -> m[k] = node(v as? JsonObject ?: JsonObject(emptyMap()), false, true)
                    "nullable" -> if (!m.containsKey("nullable")) m[k] = v
                    else -> m[k] = v
                }
            }
            for (key in listOf("anyOf", "oneOf")) {
                val branches = (o[key] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: continue
                val isNull = { b: JsonObject -> (b["type"] as? JsonPrimitive)?.contentOrNull == "null" }
                branches.firstOrNull { !isNull(it) }?.let { mergeInto(m, node(it, false, false)) }
                if (branches.any(isNull)) m["nullable"] = JsonPrimitive(true)
            }
            (o["allOf"] as? JsonArray)?.forEach { b -> (b as? JsonObject)?.let { mergeInto(m, node(it, false, false)) } }
            if (!finalize) return JsonObject(m)

            if (!top) {
                val enum = m["enum"] as? JsonArray
                val type = (m["type"] as? JsonPrimitive)?.contentOrNull
                val nonStringEnum = enum != null && enum.any { !((it as? JsonPrimitive)?.isString ?: false) }
                if (enum != null && (type == "integer" || type == "number" || type == "boolean" || (type == null && nonStringEnum))) {
                    m["enum"] = JsonArray(enum.map { JsonPrimitive((it as? JsonPrimitive)?.contentOrNull ?: it.toString()) })
                    m["type"] = JsonPrimitive("string")
                }
                val noProps = (m["properties"] as? JsonObject).let { it == null || it.isEmpty() }
                if (m["type"] == null || (type == "object" && noProps)) {
                    m["type"] = JsonPrimitive("string")
                    m.remove("properties"); m.remove("required"); m.remove("items")
                }
                if ((m["type"] as? JsonPrimitive)?.contentOrNull == "array" && m["items"] == null) {
                    m["items"] = buildJsonObject { put("type", "string") }
                }
            }
            val names = (m["properties"] as? JsonObject)?.keys.orEmpty()
            (m["required"] as? JsonArray)?.let { req ->
                val kept = req.filter { (it as? JsonPrimitive)?.contentOrNull in names }
                if (kept.isEmpty()) m.remove("required") else m["required"] = JsonArray(kept)
            }
            return JsonObject(m)
        }

        /** Merges [src] into [m]; existing keys in [m] win, except `properties` (merged) and `required` (unioned). */
        private fun mergeInto(m: MutableMap<String, JsonElement>, src: JsonObject) {
            for ((k, v) in src) {
                val cur = m[k]
                when {
                    cur == null -> m[k] = v
                    k == "properties" && cur is JsonObject && v is JsonObject -> m[k] = JsonObject(v + cur)
                    k == "required" && cur is JsonArray && v is JsonArray -> m[k] = JsonArray((cur + v).distinct())
                }
            }
        }
    }
}
