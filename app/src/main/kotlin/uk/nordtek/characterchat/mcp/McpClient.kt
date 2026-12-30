package uk.nordtek.characterchat.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uk.nordtek.characterchat.llm.SseLimitExceededException
import uk.nordtek.characterchat.llm.SseReader
import uk.nordtek.characterchat.llm.ToolDef
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

interface McpAuthProvider {
    /** Value used verbatim as the `Authorization` header; null = no header. */
    suspend fun authorizationHeader(server: McpServer): String?

    /** Called once after a 401 (e.g. to refresh a token) before the request is retried once. */
    suspend fun onUnauthorized(server: McpServer)

    /** The server still answered 401 after [onUnauthorized]: the user has to log in again. */
    fun onRejected(server: McpServer) = Unit

    /** A request went through. */
    fun onAccepted(server: McpServer) = Unit
}

/** Failure of an MCP exchange. Messages never contain header values or request bodies. */
open class McpException(message: String) : Exception(message)
class McpUnauthorizedException : McpException("認証が必要です")
/** A response exceeded the configured size limit. */
class McpResponseTooLargeException : McpException("サーバーの応答が大きすぎます")
private class McpNotFoundException : McpException("HTTP 404")

/**
 * MCP Streamable HTTP client (JSON-RPC 2.0 over POST). [initialize] may throw [McpException];
 * [listTools] and [callTool] never throw except for coroutine cancellation.
 * Open so that [McpHub] tests can substitute fakes.
 */
open class McpClient(
    private val server: McpServer,
    private val http: OkHttpClient,
    private val auth: McpAuthProvider,
    /** Byte cap for a JSON body, one SSE line, and the whole SSE stream of one response. */
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
) {
    private sealed interface Raw {
        data object Unauthorized : Raw
        class Ok(val message: JsonObject?, val sessionId: String?) : Raw
    }

    private val initMutex = Mutex()
    private val nextId = AtomicLong(1)
    @Volatile private var sessionId: String? = null
    @Volatile private var protocolVersion: String? = null
    @Volatile private var initialized = false

    open suspend fun initialize() = initMutex.withLock { doInitialize() }

    private suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock { if (!initialized) doInitialize() }
    }

    private suspend fun doInitialize() {
        reset()
        val params = buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            put("capabilities", JsonObject(emptyMap()))
            put("clientInfo", buildJsonObject { put("name", "CharacterChat"); put("version", CLIENT_VERSION) })
        }
        val (resp, sid) = exchange("initialize", params, withProtocol = false)
        val result = resultOf(resp)
        sessionId = sid
        protocolVersion = (result["protocolVersion"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: PROTOCOL_VERSION
        val body = buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/initialized") }.toString()
        post(body, expectId = null, withProtocol = true)
        initialized = true
    }

    private fun reset() {
        initialized = false
        sessionId = null
        protocolVersion = null
    }

    /** Fail-soft listing for the LLM hub: any failure is an empty list. */
    open suspend fun listTools(): List<ToolDef> = try {
        listToolsOrThrow()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    /** Same listing, but failures surface (settings screen: distinguishes "no tools" from "unreachable / not logged in"). */
    open suspend fun listToolsOrThrow(): List<ToolDef> {
        val out = ArrayList<ToolDef>()
        var cursor: String? = null
        for (page in 0 until MAX_PAGES) {
            val params = buildJsonObject { if (cursor != null) put("cursor", cursor!!) }
            val result = resultOf(request("tools/list", params))
            (result["tools"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val name = (o["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return@forEach
                val desc = (o["description"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val schema = (o["inputSchema"] as? JsonObject)?.toString() ?: DEFAULT_SCHEMA
                out += ToolDef(name, desc, schema)
            }
            cursor = (result["nextCursor"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: break
        }
        return out
    }

    open suspend fun callTool(name: String, argsJson: String): ToolResult {
        val args: JsonObject = try {
            if (argsJson.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(argsJson) as? JsonObject
        } catch (_: Exception) { null } ?: return ToolResult("引数がJSONオブジェクトではありません", true)
        val params = buildJsonObject { put("name", name); put("arguments", args) }
        return try {
            val resp = request("tools/call", params)
            val err = resp["error"] as? JsonObject
            if (err != null) {
                val msg = (err["message"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(MAX_ERROR_CHARS)
                return ToolResult("MCPエラー: $msg", true)
            }
            val result = resultOf(resp)
            val text = (result["content"] as? JsonArray).orEmpty().mapNotNull(::blockText).joinToString("\n")
            ToolResult(text, (result["isError"] as? JsonPrimitive)?.booleanOrNull == true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: McpResponseTooLargeException) {
            ToolResult("サーバーの応答が大きすぎます", true)
        } catch (_: McpUnauthorizedException) {
            ToolResult("認証が必要です。設定からログインし直してください", true)
        } catch (e: McpException) {
            ToolResult("MCPサーバーとの通信に失敗しました: ${e.message}", true)
        } catch (_: Exception) {
            ToolResult("MCPサーバーとの通信に失敗しました", true)
        }
    }

    private fun blockText(el: JsonElement): String? {
        val o = el as? JsonObject ?: return null
        return when ((o["type"] as? JsonPrimitive)?.contentOrNull) {
            "text" -> (o["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            "image" -> "[image]"
            "audio" -> "[audio]"
            "resource", "resource_link" -> "[resource]"
            else -> "[content]"
        }
    }

    /** Returns the JSON-RPC response object; errors in it are left to the caller. Handles session expiry once. */
    private suspend fun request(method: String, params: JsonObject): JsonObject {
        ensureInitialized()
        return try {
            exchange(method, params, withProtocol = true).first
        } catch (_: McpNotFoundException) {
            // Session expired: re-initialize once and retry once.
            initMutex.withLock { doInitialize() }
            try {
                exchange(method, params, withProtocol = true).first
            } catch (_: McpNotFoundException) {
                throw McpException("HTTP 404")
            }
        }
    }

    private fun resultOf(resp: JsonObject): JsonObject {
        (resp["error"] as? JsonObject)?.let {
            val m = (it["message"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(MAX_ERROR_CHARS)
            throw McpException("MCPエラー: $m")
        }
        return resp["result"] as? JsonObject ?: throw McpException("不正な応答")
    }

    private suspend fun exchange(method: String, params: JsonObject, withProtocol: Boolean): Pair<JsonObject, String?> {
        val id = nextId.getAndIncrement()
        val body = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
        }.toString()
        val ok = post(body, id, withProtocol)
        return (ok.message ?: throw McpException("応答がありません")) to ok.sessionId
    }

    /** One logical POST: asks for the auth header, retries once after a 401. */
    private suspend fun post(body: String, expectId: Long?, withProtocol: Boolean): Raw.Ok {
        var retried = false
        while (true) {
            val header = try {
                auth.authorizationHeader(server)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw McpUnauthorizedException()
            }
            if (header != null && !header.all { it.code in 0x20..0x7e }) throw McpUnauthorizedException()
            when (val raw = execute(body, expectId, header, withProtocol)) {
                Raw.Unauthorized -> {
                    if (retried) {
                        auth.onRejected(server)
                        throw McpUnauthorizedException()
                    }
                    retried = true
                    try { auth.onUnauthorized(server) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                }
                is Raw.Ok -> {
                    auth.onAccepted(server)
                    return raw
                }
            }
        }
    }

    private suspend fun execute(body: String, expectId: Long?, authHeader: String?, withProtocol: Boolean): Raw {
        val request = try {
            Request.Builder().url(server.url)
                .post(body.toRequestBody(JSON))
                .header("Accept", "application/json, text/event-stream")
                .apply {
                    if (authHeader != null) header("Authorization", authHeader)
                    sessionId?.let { header("Mcp-Session-Id", it) }
                    if (withProtocol) protocolVersion?.let { header("MCP-Protocol-Version", it) }
                }.build()
        } catch (_: IllegalArgumentException) {
            throw McpException("リクエストを作成できません")
        }
        val call = http.newCall(request)
        return coroutineScope {
            val job = async(Dispatchers.IO) {
                try {
                    call.execute().use { resp -> readResponse(resp, expectId) }
                } catch (e: IOException) {
                    if (call.isCanceled()) throw CancellationException("cancelled")
                    throw McpException("ネットワークエラー")
                }
            }
            try { job.await() } finally { call.cancel() }
        }
    }

    private fun readResponse(resp: okhttp3.Response, expectId: Long?): Raw {
        when {
            resp.code == 401 -> return Raw.Unauthorized
            resp.code == 404 && sessionId != null -> throw McpNotFoundException()
            resp.code in 300..399 -> throw McpException(REDIRECT_MESSAGE)
            !resp.isSuccessful -> throw McpException("HTTP ${resp.code}")
        }
        val sid = resp.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }
        if (expectId == null) return Raw.Ok(null, sid)
        val rbody = resp.body ?: throw McpException("空のレスポンス")
        val message: JsonObject? = if (rbody.contentType()?.subtype == "event-stream") {
            try {
                SseReader.dataLines(rbody.source(), maxResponseBytes, maxResponseBytes * 2) // total cap: 2x the line cap
                    .mapNotNull { parseObject(it) }.firstOrNull { isResponseFor(it, expectId) }
            } catch (_: SseLimitExceededException) {
                throw McpResponseTooLargeException()
            }
        } else {
            val src = rbody.source()
            src.request(maxResponseBytes + 1)
            if (src.buffer.size > maxResponseBytes) throw McpResponseTooLargeException()
            parseObject(src.readUtf8())?.takeIf { isResponseFor(it, expectId) }
        }
        return Raw.Ok(message ?: throw McpException("不正な応答"), sid)
    }

    private fun parseObject(s: String): JsonObject? = try {
        Json.parseToJsonElement(s) as? JsonObject
    } catch (_: Exception) { null }

    private fun isResponseFor(o: JsonObject, id: Long): Boolean {
        val got = o["id"] as? JsonPrimitive ?: return false
        if (got is JsonNull || got.longOrNull != id) return false
        return o.containsKey("result") || o.containsKey("error")
    }

    private companion object {
        const val REDIRECT_MESSAGE = "サーバーがリダイレクトを返しました（対応していません）"
        const val PROTOCOL_VERSION = "2025-06-18"
        const val CLIENT_VERSION = "1.0"
        const val MAX_PAGES = 20
        const val MAX_ERROR_CHARS = 300
        const val DEFAULT_MAX_RESPONSE_BYTES = 8L * 1024 * 1024
        const val DEFAULT_SCHEMA = """{"type":"object"}"""
        val JSON = "application/json".toMediaType()
    }
}
