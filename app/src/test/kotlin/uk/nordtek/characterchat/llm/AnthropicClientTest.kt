package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AnthropicClientTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { server.shutdown() } }

    private fun client(base: String = server.url("/").toString().trimEnd('/')) =
        AnthropicClient("sk-ant-test", http, base)

    private fun req(tools: List<ToolDef> = emptyList(), messages: List<LlmMessage> = listOf(LlmMessage.User("hi"))) =
        LlmRequest("claude-x", "SYS", messages, tools)

    /** Each argument is a JSON `data` payload; the event line is derived from its type. */
    private fun sse(vararg datas: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(datas.joinToString("") { d ->
            val type = Json.parseToJsonElement(d).jsonObject["type"]!!.jsonPrimitive.content
            "event: $type\ndata: $d\n\n"
        })

    private fun start() = """{"type":"message_start","message":{"id":"m","role":"assistant","content":[]}}"""
    private fun textStart(i: Int) = """{"type":"content_block_start","index":$i,"content_block":{"type":"text","text":""}}"""
    private fun textDelta(i: Int, t: String) = """{"type":"content_block_delta","index":$i,"delta":{"type":"text_delta","text":"$t"}}"""
    private fun toolStart(i: Int, id: String, name: String) =
        """{"type":"content_block_start","index":$i,"content_block":{"type":"tool_use","id":"$id","name":"$name","input":{}}}"""
    private fun jsonDelta(i: Int, frag: String) =
        """{"type":"content_block_delta","index":$i,"delta":{"type":"input_json_delta","partial_json":${Json.encodeToString(kotlinx.serialization.serializer<String>(), frag)}}}"""
    private fun stop(i: Int) = """{"type":"content_block_stop","index":$i}"""
    private fun msgDelta(reason: String) = """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":5}}"""
    private val msgStop = """{"type":"message_stop"}"""

    private fun errorKind(block: suspend () -> Unit): LlmErrorKind {
        try { runBlocking { block() } } catch (e: LlmException) { return e.kind }
        fail("expected LlmException"); throw IllegalStateException()
    }

    private fun failure(block: suspend () -> Unit): LlmException {
        try { runBlocking { block() } } catch (e: LlmException) { return e }
        fail("expected LlmException"); throw IllegalStateException()
    }

    private fun sentBody(): JsonObject = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject

    @Test fun capabilities() {
        assertEquals(LlmCapabilities(streaming = true, tools = true, images = true), client().capabilities)
    }

    @Test fun userImagesBecomeImageBlocksBeforeText() = runBlocking {
        server.enqueue(sse(start(), msgDelta("end_turn"), msgStop))
        val msgs = listOf(LlmMessage.User("見て", listOf(LlmImage("image/jpeg", "QUJD"))))
        client().stream(req(messages = msgs)).toList()
        val content = sentBody()["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonArray
        assertEquals(
            Json.parseToJsonElement("""[{"type":"image","source":{"type":"base64","media_type":"image/jpeg","data":"QUJD"}},{"type":"text","text":"見て"}]"""),
            content,
        )
    }

    @Test fun imageOnlyUserOmitsTextBlock() = runBlocking {
        server.enqueue(sse(start(), msgDelta("end_turn"), msgStop))
        val msgs = listOf(LlmMessage.User("", listOf(LlmImage("image/jpeg", "QUJD"))))
        client().stream(req(messages = msgs)).toList()
        val content = sentBody()["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonArray
        assertEquals(1, content.size)
        assertEquals("image", content[0].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test fun errorCarriesHttpCode() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad"}}"""))
        assertEquals(400, failure { client().stream(req()).toList() }.httpCode)
    }

    @Test fun textDeltasThenDone() = runBlocking {
        server.enqueue(sse(
            """{"type":"ping"}""", start(), textStart(0), textDelta(0, "こん"), textDelta(0, "にちは"), stop(0),
            """{"type":"future_event","x":1}""", msgDelta("end_turn"), msgStop,
        ))
        assertEquals(
            listOf(LlmEvent.TextDelta("こん"), LlmEvent.TextDelta("にちは"), LlmEvent.Done("end_turn")),
            client().stream(req()).toList(),
        )
    }

    @Test fun toolUseFragmentsSplitMidJsonAreAccumulated() = runBlocking {
        server.enqueue(sse(
            start(), toolStart(0, "toolu_1", "get_weather"),
            jsonDelta(0, ""), jsonDelta(0, "{\"ci"), jsonDelta(0, "ty\": \"Tok"), jsonDelta(0, "yo\"}"),
            stop(0), msgDelta("tool_use"), msgStop,
        ))
        assertEquals(
            listOf(LlmEvent.ToolCall("toolu_1", "get_weather", "{\"city\": \"Tokyo\"}"), LlmEvent.Done("tool_use")),
            client().stream(req()).toList(),
        )
    }

    @Test fun textThenTwoToolUsesInOrder() = runBlocking {
        server.enqueue(sse(
            start(), textStart(0), textDelta(0, "ok"), stop(0),
            toolStart(1, "t1", "a"), jsonDelta(1, "{\"x\":1}"), stop(1),
            toolStart(2, "t2", "b"), stop(2),
            msgDelta("tool_use"), msgStop,
        ))
        assertEquals(
            listOf(
                LlmEvent.TextDelta("ok"),
                LlmEvent.ToolCall("t1", "a", "{\"x\":1}"),
                LlmEvent.ToolCall("t2", "b", "{}"),
                LlmEvent.Done("tool_use"),
            ),
            client().stream(req()).toList(),
        )
    }

    @Test fun missingMessageStopYieldsDoneNull() = runBlocking {
        server.enqueue(sse(start(), textStart(0), textDelta(0, "a")))
        assertEquals(listOf(LlmEvent.TextDelta("a"), LlmEvent.Done(null)), client().stream(req()).toList())
    }

    @Test fun streamEndingWithOpenToolUseIsError() {
        server.enqueue(sse(start(), toolStart(0, "t1", "a"), jsonDelta(0, "{\"x\":")))
        assertEquals(LlmErrorKind.OTHER, errorKind { client().stream(req()).toList() })
    }

    @Test fun messageStopWithOpenToolUseIsError() {
        server.enqueue(sse(start(), toolStart(0, "t1", "a"), jsonDelta(0, "{}"), msgDelta("tool_use"), msgStop))
        assertEquals(LlmErrorKind.OTHER, errorKind { client().stream(req()).toList() })
    }

    @Test fun toleratesCrlf() = runBlocking {
        server.enqueue(MockResponse().setBody(
            "event: content_block_delta\r\ndata: ${textDelta(0, "a")}\r\n\r\nevent: message_stop\r\ndata: $msgStop\r\n\r\n"
        ))
        assertEquals(listOf(LlmEvent.TextDelta("a"), LlmEvent.Done(null)), client().stream(req()).toList())
    }

    @Test fun streamErrorEventsMapToKinds() {
        fun kindFor(type: String): LlmErrorKind {
            server.enqueue(sse(start(), """{"type":"error","error":{"type":"$type","message":"msg-$type"}}"""))
            return failure { client().stream(req()).toList() }.also {
                assertTrue(it.message!!, it.message!!.contains("msg-$type"))
                assertFalse(it.message!!.contains("sk-ant-test"))
            }.kind
        }
        assertEquals(LlmErrorKind.INVALID_KEY, kindFor("authentication_error"))
        assertEquals(LlmErrorKind.INVALID_KEY, kindFor("permission_error"))
        assertEquals(LlmErrorKind.RATE_LIMIT, kindFor("rate_limit_error"))
        assertEquals(LlmErrorKind.OTHER, kindFor("overloaded_error"))
        assertEquals(LlmErrorKind.OTHER, kindFor("api_error"))
    }

    @Test fun streamErrorEventMessageTruncated() {
        server.enqueue(sse("""{"type":"error","error":{"type":"api_error","message":"${"z".repeat(1000)}"}}"""))
        val m = failure { client().stream(req()).toList() }.message!!
        assertTrue(m.contains("z".repeat(300)))
        assertFalse(m.contains("z".repeat(301)))
    }

    @Test fun httpErrorsMapToKinds() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}"""))
        assertEquals(LlmErrorKind.INVALID_KEY, errorKind { client().stream(req()).toList() })
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(LlmErrorKind.INVALID_KEY, errorKind { client().stream(req()).toList() })
        server.enqueue(MockResponse().setResponseCode(429).setBody("slow down"))
        assertEquals(LlmErrorKind.RATE_LIMIT, errorKind { client().stream(req()).toList() })
        server.enqueue(MockResponse().setResponseCode(529).setBody("overloaded"))
        assertEquals(LlmErrorKind.OTHER, errorKind { client().stream(req()).toList() })
    }

    private fun errorMessage(code: Int, body: String): String {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
        val m = failure { client().stream(req()).toList() }.message!!
        assertFalse(m.contains("sk-ant-test"))
        assertFalse(m.lowercase().contains("anthropic-version"))
        return m
    }

    @Test fun errorMessageIncludesServerMessageAndStatus() {
        val m = errorMessage(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""")
        assertTrue(m, m.contains("invalid x-api-key"))
        assertTrue(m, m.contains("401"))
    }

    @Test fun errorMessageTruncatesLongBody() {
        val m = errorMessage(500, "y".repeat(1000))
        assertTrue(m.contains("y".repeat(300)))
        assertFalse(m.contains("y".repeat(301)))
    }

    @Test fun connectionDropIsNetwork() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(LlmErrorKind.NETWORK, errorKind { client().stream(req()).toList() })
    }

    @Test fun connectionResetMidStreamIsNetwork() {
        server.enqueue(sse(start(), textStart(0), textDelta(0, "a")).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertEquals(LlmErrorKind.NETWORK, errorKind { client().stream(req()).toList() })
    }

    @Test fun requestHeadersAndRequiredFields() = runBlocking {
        server.enqueue(sse(msgStop))
        client(base = server.url("/").toString()).stream(req()).toList() // trailing slash tolerated
        val r = server.takeRequest()
        assertEquals("/v1/messages", r.path)
        assertEquals("sk-ant-test", r.getHeader("x-api-key"))
        assertEquals("2023-06-01", r.getHeader("anthropic-version"))
        assertTrue(r.getHeader("content-type")!!.startsWith("application/json"))
        assertEquals(null, r.getHeader("Authorization"))
        val body = Json.parseToJsonElement(r.body.readUtf8()).jsonObject
        assertEquals("claude-x", body["model"]!!.jsonPrimitive.content)
        assertEquals("SYS", body["system"]!!.jsonPrimitive.content)
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertTrue(body["max_tokens"]!!.jsonPrimitive.int > 0)
        assertFalse(body.containsKey("tools"))
        val msgs = body["messages"]!!.jsonArray
        assertEquals(1, msgs.size)
        assertEquals("user", msgs[0].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test fun requestMapsToolsAssistantAndMergedToolResults() = runBlocking {
        server.enqueue(sse(msgStop))
        client().stream(req(
            tools = listOf(ToolDef("f", "desc", """{"type":"object","properties":{}}""")),
            messages = listOf(
                LlmMessage.User("q"),
                LlmMessage.Assistant("thinking", listOf(
                    LlmEvent.ToolCall("c1", "f", """{"a":1}"""),
                    LlmEvent.ToolCall("c2", "f", "not json"),
                )),
                LlmMessage.ToolResult("c1", "f", "result", false),
                LlmMessage.ToolResult("c2", "f", "oops", true),
                LlmMessage.Assistant("", listOf(LlmEvent.ToolCall("c3", "f", "{}"))),
                LlmMessage.User("a"),
                LlmMessage.User("b"),
            ),
        )).toList()
        val body = sentBody()
        val tool = body["tools"]!!.jsonArray[0].jsonObject
        assertEquals("f", tool["name"]!!.jsonPrimitive.content)
        assertEquals("desc", tool["description"]!!.jsonPrimitive.content)
        assertEquals("object", tool["input_schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val msgs = body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), msgs.map { it["role"]!!.jsonPrimitive.content })
        val asst = msgs[1]["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals("text", asst[0]["type"]!!.jsonPrimitive.content)
        assertEquals("thinking", asst[0]["text"]!!.jsonPrimitive.content)
        assertEquals("tool_use", asst[1]["type"]!!.jsonPrimitive.content)
        assertEquals("c1", asst[1]["id"]!!.jsonPrimitive.content)
        assertEquals("f", asst[1]["name"]!!.jsonPrimitive.content)
        assertEquals("1", asst[1]["input"]!!.jsonObject["a"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), asst[2]["input"])

        val results = msgs[2]["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, results.size)
        assertEquals("tool_result", results[0]["type"]!!.jsonPrimitive.content)
        assertEquals("c1", results[0]["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals("result", results[0]["content"]!!.jsonPrimitive.content)
        assertEquals("false", results[0]["is_error"]!!.jsonPrimitive.content)
        assertEquals("c2", results[1]["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals("true", results[1]["is_error"]!!.jsonPrimitive.content)

        // empty text is omitted
        val asst2 = msgs[3]["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("tool_use"), asst2.map { it["type"]!!.jsonPrimitive.content })
        // consecutive User messages are merged into one user message
        val users = msgs[4]["content"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content }
        assertEquals(listOf("a", "b"), users)
    }

    @Test fun listModelsReturnsIds() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"a"},{"id":"b"}]}"""))
        assertEquals(listOf("a", "b"), client().listModels())
        val r = server.takeRequest()
        assertEquals("/v1/models?limit=1000", r.path)
        assertEquals("sk-ant-test", r.getHeader("x-api-key"))
        assertEquals("2023-06-01", r.getHeader("anthropic-version"))
    }

    @Test fun listModelsOrThrowMapsFailureKinds() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"invalid x-api-key"}}"""))
        val e = runCatching { client().listModelsOrThrow() }.exceptionOrNull() as LlmException
        assertEquals(LlmErrorKind.INVALID_KEY, e.kind)
        val n = runCatching { AnthropicClient("k", http, "http://127.0.0.1:1").listModelsOrThrow() }.exceptionOrNull() as LlmException
        assertEquals(LlmErrorKind.NETWORK, n.kind)
        server.enqueue(MockResponse().setBody("not json"))
        val o = runCatching { client().listModelsOrThrow() }.exceptionOrNull() as LlmException
        assertEquals(LlmErrorKind.OTHER, o.kind)
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"a"}]}"""))
        assertEquals(listOf("a"), client().listModelsOrThrow())
    }

    @Test fun listModelsEmptyOnFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(emptyList<String>(), client().listModels())
        server.enqueue(MockResponse().setBody("not json"))
        assertEquals(emptyList<String>(), client().listModels())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(emptyList<String>(), client().listModels())
    }

    @Test fun cancellingCollectorClosesConnection() = runBlocking {
        val chunk = "data: " + textDelta(0, "x") + "\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(Buffer().writeUtf8(chunk.repeat(2000))).throttleBody(chunk.length.toLong(), 50, TimeUnit.MILLISECONDS))
        val got = withTimeout(10_000) { client().stream(req()).take(2).toList() }
        assertEquals(2, got.size)
        val deadline = System.currentTimeMillis() + 5_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(0, http.dispatcher.runningCallsCount())
    }
}
