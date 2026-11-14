package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class OpenAiCompatClientTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    private val streamCaps = LlmCapabilities(streaming = true, tools = true)

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { server.shutdown() } }

    private fun client(caps: LlmCapabilities = streamCaps, base: String = server.url("/").toString().trimEnd('/')) =
        OpenAiCompatClient(base, "sk-test", http, caps)

    private fun req(tools: List<ToolDef> = emptyList(), messages: List<LlmMessage> = listOf(LlmMessage.User("hi"))) =
        LlmRequest("m1", "SYS", messages, tools)

    private fun sse(vararg lines: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(lines.joinToString("") { "$it\n\n" })

    private fun errorKind(block: suspend () -> Unit): LlmErrorKind {
        try { runBlocking { block() } } catch (e: LlmException) { return e.kind }
        fail("expected LlmException"); throw IllegalStateException()
    }

    private fun sentUserContent(m: LlmMessage.User): kotlinx.serialization.json.JsonElement = runBlocking {
        server.enqueue(sse("data: [DONE]"))
        client().stream(req(messages = listOf(m))).toList()
        Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["messages"]!!.jsonArray
            .last { it.jsonObject["role"]!!.jsonPrimitive.content == "user" }.jsonObject["content"]!!
    }

    @Test fun userImagesBecomeContentArray() {
        assertEquals(
            Json.parseToJsonElement("""[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,QUJD"}},{"type":"text","text":"見て"}]"""),
            sentUserContent(LlmMessage.User("見て", listOf(LlmImage("image/jpeg", "QUJD")))),
        )
        assertEquals(
            Json.parseToJsonElement("""[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,QUJD"}}]"""),
            sentUserContent(LlmMessage.User("", listOf(LlmImage("image/jpeg", "QUJD")))),
        )
    }

    @Test fun textOnlyUserKeepsStringContent() {
        assertEquals(Json.parseToJsonElement("\"見て\""), sentUserContent(LlmMessage.User("見て")))
    }

    @Test fun errorCarriesHttpCode() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad"}}"""))
        val e = try { runBlocking { client().stream(req()).toList() }; null } catch (e: LlmException) { e }
        assertEquals(400, e!!.httpCode)
    }

    @Test fun textChunksThenDone() = runBlocking {
        server.enqueue(sse(
            """data: {"choices":[{"delta":{"content":"こん"}}]}""",
            ": keepalive comment",
            """data: {"choices":[{"delta":{"content":"にちは"}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""",
            """data: {"choices":[],"usage":{"total_tokens":3}}""",
            "data: [DONE]",
        ))
        val events = client().stream(req()).toList()
        assertEquals(
            listOf(LlmEvent.TextDelta("こん"), LlmEvent.TextDelta("にちは"), LlmEvent.Done("stop")),
            events,
        )
    }

    @Test fun toleratesCrlfAndMissingDone() = runBlocking {
        server.enqueue(MockResponse().setBody(
            "data: {\"choices\":[{\"delta\":{\"content\":\"a\"}}]}\r\n\r\nevent: x\r\nid: 1\r\n\r\n"
        ))
        assertEquals(listOf(LlmEvent.TextDelta("a"), LlmEvent.Done(null)), client().stream(req()).toList())
    }

    @Test fun toolCallFragmentsAreAccumulated() = runBlocking {
        server.enqueue(sse(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"get_weather","arguments":""}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"city\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Tokyo\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"name":"b","arguments":"{}"}}]}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ))
        val events = client().stream(req()).toList()
        assertEquals(
            listOf(
                LlmEvent.ToolCall("call_a", "get_weather", """{"city":"Tokyo"}"""),
                LlmEvent.ToolCall("call_1", "b", "{}"),
                LlmEvent.Done("tool_calls"),
            ),
            events,
        )
    }

    @Test fun httpErrorsMapToKinds() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
        assertEquals(LlmErrorKind.INVALID_KEY, errorKind { client().stream(req()).toList() })
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(LlmErrorKind.INVALID_KEY, errorKind { client().stream(req()).toList() })
        server.enqueue(MockResponse().setResponseCode(429).setBody("slow down"))
        assertEquals(LlmErrorKind.RATE_LIMIT, errorKind { client().stream(req()).toList() })
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        assertEquals(LlmErrorKind.OTHER, errorKind { client().stream(req()).toList() })
    }

    private fun errorMessage(code: Int, body: String): String {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
        try {
            runBlocking { client().stream(req()).toList() }
            fail("expected LlmException")
        } catch (e: LlmException) {
            assertFalse(e.message!!.contains("sk-test"))
            assertFalse(e.message!!.contains("Bearer"))
            return e.message!!
        }
        throw IllegalStateException()
    }

    @Test fun errorMessageIncludesServerJsonMessage() {
        val m = errorMessage(401, """{"error":{"message":"bad key"}}""")
        assertTrue(m, m.contains("bad key"))
        assertTrue(m, m.contains("401"))
    }

    @Test fun errorMessageIncludesPlainTextBody() {
        val m = errorMessage(400, "plain failure text")
        assertTrue(m, m.contains("plain failure text"))
    }

    @Test fun errorMessageTruncatesLongBody() {
        val m = errorMessage(500, "y".repeat(1000))
        assertTrue(m, m.contains("y".repeat(300)))
        assertFalse(m, m.contains("y".repeat(301)))
    }

    @Test fun errorMessageWithEmptyBody() {
        val m = errorMessage(502, "")
        assertTrue(m, m.contains("502"))
    }

    @Test fun overLongSseLineIsOtherErrorNotOom() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody("data: " + "x".repeat((SseReader.DEFAULT_MAX_LINE_BYTES + 1024).toInt())))
        val e = try { runBlocking { client().stream(req()).toList() }; null } catch (e: LlmException) { e }
        assertEquals(LlmErrorKind.OTHER, e!!.kind)
        assertEquals("応答が大きすぎます", e.message)
    }

    @Test fun connectionDropIsNetwork() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(LlmErrorKind.NETWORK, errorKind { client().stream(req()).toList() })
    }

    @Test fun connectionResetMidStreamIsNetwork() {
        server.enqueue(sse("""data: {"choices":[{"delta":{"content":"a"}}]}""")
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertEquals(LlmErrorKind.NETWORK, errorKind { client().stream(req()).toList() })
    }

    @Test fun requestHasAuthAndNoToolsKeyWhenEmpty() = runBlocking {
        server.enqueue(sse("data: [DONE]"))
        client(base = server.url("/").toString()).stream(req()).toList() // trailing slash tolerated
        val r = server.takeRequest()
        assertEquals("/v1/chat/completions", r.path)
        assertEquals("Bearer sk-test", r.getHeader("Authorization"))
        val body = Json.parseToJsonElement(r.body.readUtf8()).jsonObject
        assertFalse(body.containsKey("tools"))
        assertFalse(body.containsKey("tool_choice"))
        assertFalse(body.containsKey("stream_options"))
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("m1", body["model"]!!.jsonPrimitive.content)
        val first = body["messages"]!!.jsonArray[0].jsonObject
        assertEquals("system", first["role"]!!.jsonPrimitive.content)
        assertEquals("SYS", first["content"]!!.jsonPrimitive.content)
    }

    @Test fun requestMapsToolsAndToolMessages() = runBlocking {
        server.enqueue(sse("data: [DONE]"))
        val call = LlmEvent.ToolCall("c1", "f", """{"a":1}""")
        client().stream(req(
            tools = listOf(ToolDef("f", "desc", """{"type":"object","properties":{}}""")),
            messages = listOf(
                LlmMessage.User("q"),
                LlmMessage.Assistant("", listOf(call)),
                LlmMessage.ToolResult("c1", "f", "result", false),
                LlmMessage.ToolResult("c2", "f", "oops", true),
            ),
        )).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val tool = body["tools"]!!.jsonArray[0].jsonObject
        assertEquals("function", tool["type"]!!.jsonPrimitive.content)
        val fn = tool["function"]!!.jsonObject
        assertEquals("f", fn["name"]!!.jsonPrimitive.content)
        assertEquals("object", fn["parameters"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val msgs = body["messages"]!!.jsonArray.map { it.jsonObject }
        val asst = msgs[2]
        assertEquals("assistant", asst["role"]!!.jsonPrimitive.content)
        val tc = asst["tool_calls"]!!.jsonArray[0].jsonObject
        assertEquals("c1", tc["id"]!!.jsonPrimitive.content)
        assertEquals("""{"a":1}""", tc["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        assertEquals("tool", msgs[3]["role"]!!.jsonPrimitive.content)
        assertEquals("c1", msgs[3]["tool_call_id"]!!.jsonPrimitive.content)
        assertEquals("result", msgs[3]["content"]!!.jsonPrimitive.content)
        assertEquals("Error: oops", msgs[4]["content"]!!.jsonPrimitive.content)
    }

    @Test fun nonStreamingConvertsSingleResponse() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"やあ","tool_calls":[{"id":"t1","type":"function","function":{"name":"f","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
        ))
        val events = client(LlmCapabilities(streaming = false, tools = true)).stream(req()).toList()
        assertEquals(
            listOf(LlmEvent.TextDelta("やあ"), LlmEvent.ToolCall("t1", "f", "{}"), LlmEvent.Done("tool_calls")),
            events,
        )
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("false", body["stream"]!!.jsonPrimitive.content)
    }

    @Test fun nonStreamingPlainText() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
        val events = client(LlmCapabilities(false, false)).stream(req()).toList()
        assertEquals(listOf(LlmEvent.TextDelta("ok"), LlmEvent.Done("stop")), events)
    }

    @Test fun listModelsReturnsIds() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"a"},{"id":"b"}]}"""))
        assertEquals(listOf("a", "b"), client().listModels())
        val r = server.takeRequest()
        assertEquals("/v1/models", r.path)
        assertEquals("Bearer sk-test", r.getHeader("Authorization"))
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
        // Endless slow body: one chunk, then throttled to a trickle.
        val chunk = """data: {"choices":[{"delta":{"content":"x"}}]}""" + "\n\n"
        val body = Buffer().writeUtf8(chunk.repeat(2000))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(body).throttleBody(chunk.length.toLong(), 50, TimeUnit.MILLISECONDS))
        val got = withTimeout(10_000) { client().stream(req()).take(2).toList() }
        assertEquals(2, got.size)
        // take(2) cancels the collector; the reading thread must stop and release the connection.
        val deadline = System.currentTimeMillis() + 5_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(0, http.dispatcher.runningCallsCount())
    }
}
