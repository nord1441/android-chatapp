package uk.nordtek.characterchat.llm

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class GeminiClientTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    private val key = "AIza-secret-key"

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { server.shutdown() } }

    private fun client(base: String = server.url("/").toString().trimEnd('/')) = GeminiClient(key, http, base)

    private fun req(
        tools: List<ToolDef> = emptyList(),
        messages: List<LlmMessage> = listOf(LlmMessage.User("hi")),
        system: String = "SYS",
        model: String = "gemini-x",
    ) = LlmRequest(model, system, messages, tools)

    private fun sse(vararg datas: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(datas.joinToString("") { "data: $it\r\n\r\n" })

    private fun chunk(parts: String, finish: String? = null) =
        """{"candidates":[{"content":{"role":"model","parts":[$parts]}${finish?.let { ""","finishReason":"$it"""" } ?: ""}}]}"""
    private fun text(t: String) = """{"text":"$t"}"""
    private fun fc(name: String, args: String = "{}") = """{"functionCall":{"name":"$name","args":$args}}"""

    private fun failure(block: suspend () -> Unit): LlmException {
        try { runBlocking { block() } } catch (e: LlmException) { return e }
        fail("expected LlmException"); throw IllegalStateException()
    }
    private fun body(r: RecordedRequest): JsonObject = Json.parseToJsonElement(r.body.readUtf8()).jsonObject

    private fun sentBody(request: LlmRequest): JsonObject = runBlocking {
        server.enqueue(sse(chunk(text("x"), "STOP")))
        client().stream(request).toList()
        body(server.takeRequest())
    }

    private fun declaredParams(schema: String): JsonObject? {
        val b = sentBody(req(tools = listOf(ToolDef("f", "d", schema))))
        return b["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject["parameters"] as? JsonObject
    }

    @Test fun capabilities() {
        assertEquals(LlmCapabilities(streaming = true, tools = true, images = true), client().capabilities)
    }

    @Test fun userImagesBecomeInlineDataParts() {
        val b = sentBody(req(messages = listOf(LlmMessage.User("見て", listOf(LlmImage("image/jpeg", "QUJD"))))))
        assertEquals(
            Json.parseToJsonElement("""[{"inline_data":{"mime_type":"image/jpeg","data":"QUJD"}},{"text":"見て"}]"""),
            b["contents"]!!.jsonArray.last().jsonObject["parts"],
        )
        val b2 = sentBody(req(messages = listOf(LlmMessage.User("", listOf(LlmImage("image/jpeg", "QUJD"))))))
        assertEquals(1, b2["contents"]!!.jsonArray.last().jsonObject["parts"]!!.jsonArray.size)
    }

    @Test fun errorCarriesHttpCode() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad"}}"""))
        assertEquals(400, failure { client().stream(req()).toList() }.httpCode)
    }

    @Test fun textDeltasMultiPartThenDone() = runBlocking {
        server.enqueue(sse(
            chunk(text("こん")),
            chunk(text("に") + "," + text("ちは")),
            """{"candidates":[]}""",
            chunk(text("!"), "STOP"),
        ))
        assertEquals(
            listOf("こん", "に", "ちは", "!").map { LlmEvent.TextDelta(it) } + LlmEvent.Done("STOP"),
            client().stream(req()).toList(),
        )
    }

    @Test fun thoughtPartsAreSkipped() = runBlocking {
        server.enqueue(sse(chunk("""{"text":"hmm","thought":true},""" + text("answer"), "STOP")))
        assertEquals(listOf(LlmEvent.TextDelta("answer"), LlmEvent.Done("STOP")), client().stream(req()).toList())
    }

    @Test fun textThenFunctionCallInOrder() = runBlocking {
        server.enqueue(sse(chunk(text("ok")), chunk(fc("get_weather", """{"city":"Tokyo"}"""), "STOP")))
        assertEquals(
            listOf(LlmEvent.TextDelta("ok"), LlmEvent.ToolCall("get_weather_0", "get_weather", """{"city":"Tokyo"}"""), LlmEvent.Done("STOP")),
            client().stream(req()).toList(),
        )
    }

    @Test fun thoughtSignatureIsCarriedOnTheToolCall() = runBlocking {
        server.enqueue(sse(chunk("""{"functionCall":{"name":"f","args":{}},"thoughtSignature":"SIG-A"}""", "STOP")))
        assertEquals(
            listOf(LlmEvent.ToolCall("f_0", "f", "{}", "SIG-A"), LlmEvent.Done("STOP")),
            client().stream(req()).toList(),
        )
    }

    @Test fun parallelCallsKeepTheirOwnSignatureAndAbsentStaysNull() = runBlocking {
        server.enqueue(sse(chunk(
            """{"functionCall":{"name":"f","args":{}},"thoughtSignature":"S1"},""" + fc("g") + """,{"functionCall":{"name":"h","args":{}},"thoughtSignature":"S3"}""", "STOP",
        )))
        val calls = client().stream(req()).toList().filterIsInstance<LlmEvent.ToolCall>()
        assertEquals(listOf("S1", null, "S3"), calls.map { it.signature })
    }

    @Test fun signatureOnANonCallPartAttachesToTheNextCall() = runBlocking {
        server.enqueue(sse(chunk("""{"text":"hm","thoughtSignature":"TS"},""" + fc("f"), "STOP")))
        val call = client().stream(req()).toList().filterIsInstance<LlmEvent.ToolCall>().single()
        assertEquals("TS", call.signature)
    }

    @Test fun signatureIsEchoedOnTheMatchingFunctionCallPart() {
        val b = sentBody(req(messages = listOf(
            LlmMessage.User("q"),
            LlmMessage.Assistant("", listOf(LlmEvent.ToolCall("f_0", "f", "{}", "SIG"), LlmEvent.ToolCall("g_1", "g", "{}"))),
            LlmMessage.ToolResult("f_0", "f", "r", false),
        )))
        val parts = b["contents"]!!.jsonArray[1].jsonObject["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals("SIG", parts[0]["thoughtSignature"]!!.jsonPrimitive.content)
        assertEquals(null, parts[1]["thoughtSignature"])
        assertTrue(parts[0].containsKey("functionCall"))
    }

    @Test fun parallelFunctionCallsGetDistinctIds() = runBlocking {
        server.enqueue(sse(chunk(fc("f", """{"a":1}""") + "," + fc("f", """{"a":2}""")), chunk(fc("g"), "STOP")))
        val ev = client().stream(req()).toList()
        assertEquals(
            listOf(
                LlmEvent.ToolCall("f_0", "f", """{"a":1}"""),
                LlmEvent.ToolCall("f_1", "f", """{"a":2}"""),
                LlmEvent.ToolCall("g_2", "g", "{}"),
                LlmEvent.Done("STOP"),
            ),
            ev,
        )
    }

    @Test fun finishReasonSafetyWithoutTextIsDone() = runBlocking {
        server.enqueue(sse("""{"candidates":[{"finishReason":"SAFETY"}]}"""))
        assertEquals(listOf<LlmEvent>(LlmEvent.Done("SAFETY")), client().stream(req()).toList())
    }

    @Test fun promptFeedbackBlockReasonIsDone() = runBlocking {
        server.enqueue(sse("""{"promptFeedback":{"blockReason":"PROHIBITED_CONTENT"}}"""))
        assertEquals(listOf<LlmEvent>(LlmEvent.Done("PROHIBITED_CONTENT")), client().stream(req()).toList())
    }

    @Test fun streamEndingWithoutFinishReasonYieldsDoneNull() = runBlocking {
        server.enqueue(sse(chunk(text("a"))))
        assertEquals(listOf(LlmEvent.TextDelta("a"), LlmEvent.Done(null)), client().stream(req()).toList())
    }

    @Test fun malformedChunksIgnored() = runBlocking {
        server.enqueue(sse("not json", chunk(text("a"), "MAX_TOKENS")))
        assertEquals(listOf(LlmEvent.TextDelta("a"), LlmEvent.Done("MAX_TOKENS")), client().stream(req()).toList())
    }

    @Test fun inStreamErrorsMapToKinds() {
        fun kindFor(json: String): LlmException {
            server.enqueue(sse(chunk(text("a")), json))
            return failure { client().stream(req()).toList() }
        }
        val a = kindFor("""{"error":{"code":401,"message":"msg-a","status":"UNAUTHENTICATED"}}""")
        assertEquals(LlmErrorKind.INVALID_KEY, a.kind); assertTrue(a.message!!.contains("msg-a"))
        assertEquals(LlmErrorKind.INVALID_KEY, kindFor("""{"error":{"code":403,"message":"m","status":"PERMISSION_DENIED"}}""").kind)
        assertEquals(LlmErrorKind.INVALID_KEY, kindFor("""{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}""").kind)
        assertEquals(LlmErrorKind.RATE_LIMIT, kindFor("""{"error":{"code":429,"message":"m","status":"RESOURCE_EXHAUSTED"}}""").kind)
        assertEquals(LlmErrorKind.RATE_LIMIT, kindFor("""{"error":{"message":"m","status":"RESOURCE_EXHAUSTED"}}""").kind)
        val o = kindFor("""{"error":{"code":500,"message":"boom","status":"INTERNAL"}}""")
        assertEquals(LlmErrorKind.OTHER, o.kind)
        assertFalse(o.message!!.contains(key))
    }

    @Test fun inStreamErrorMessageTruncated() {
        server.enqueue(sse("""{"error":{"code":500,"message":"${"z".repeat(1000)}","status":"INTERNAL"}}"""))
        val m = failure { client().stream(req()).toList() }.message!!
        assertTrue(m.contains("z".repeat(300)))
        assertFalse(m.contains("z".repeat(301)))
    }

    @Test fun http400ApiKeyInvalidIsInvalidKey() {
        server.enqueue(MockResponse().setResponseCode(400).setBody(
            """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}"""))
        val e = failure { client().stream(req()).toList() }
        assertEquals(LlmErrorKind.INVALID_KEY, e.kind)
        assertTrue(e.message!!, e.message!!.contains("API key not valid"))
        assertFalse(e.message!!.contains(key))
    }

    @Test fun other400IsStillOther() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad request shape"}}"""))
        assertEquals(LlmErrorKind.OTHER, failure { client().stream(req()).toList() }.kind)
    }

    @Test fun httpAuthAndRateLimit() {
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(LlmErrorKind.INVALID_KEY, failure { client().stream(req()).toList() }.kind)
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(LlmErrorKind.INVALID_KEY, failure { client().stream(req()).toList() }.kind)
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"quota exceeded","status":"RESOURCE_EXHAUSTED"}}"""))
        val e = failure { client().stream(req()).toList() }
        assertEquals(LlmErrorKind.RATE_LIMIT, e.kind)
        assertTrue(e.message!!, e.message!!.contains("quota exceeded"))
        assertFalse(e.message!!.contains(key))
        server.enqueue(MockResponse().setResponseCode(500).setBody("y".repeat(1000)))
        val m = failure { client().stream(req()).toList() }.message!!
        assertTrue(m.contains("y".repeat(300))); assertFalse(m.contains("y".repeat(301)))
    }

    @Test fun connectionDropIsNetwork() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(LlmErrorKind.NETWORK, failure { client().stream(req()).toList() }.kind)
    }

    @Test fun connectionResetMidStreamIsNetwork() {
        server.enqueue(sse(chunk(text("a"))).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertEquals(LlmErrorKind.NETWORK, failure { client().stream(req()).toList() }.kind)
    }

    @Test fun requestUrlHeadersAndBody() = runBlocking {
        server.enqueue(sse(chunk(text("x"), "STOP")))
        client(server.url("/").toString()).stream(req()).toList() // trailing slash tolerated
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/v1beta/models/gemini-x:streamGenerateContent?alt=sse", r.path)
        assertEquals(key, r.getHeader("x-goog-api-key"))
        assertFalse(r.path!!.contains(key))
        assertFalse(r.requestUrl.toString().contains(key))
        assertNull(r.getHeader("Authorization"))
        assertTrue(r.getHeader("content-type")!!.startsWith("application/json"))
        val b = body(r)
        assertEquals("SYS", b["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertFalse(b.containsKey("tools"))
        val c = b["contents"]!!.jsonArray
        assertEquals(1, c.size)
        assertEquals("user", c[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("hi", c[0].jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test fun modelPrefixNormalisedAndEncoded() = runBlocking {
        server.enqueue(sse(chunk(text("x"))))
        client().stream(req(model = "models/gemini-2.5-flash")).toList()
        assertEquals("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", server.takeRequest().path)
        server.enqueue(sse(chunk(text("x"))))
        client().stream(req(model = "we ird?id")).toList()
        val p = server.takeRequest().path!!
        assertFalse(p, p.contains("models/models"))
        assertTrue(p, p.startsWith("/v1beta/models/we%20ird%3Fid:streamGenerateContent"))
    }

    @Test fun blankSystemOmitsSystemInstruction() {
        assertFalse(sentBody(req(system = "  ")).containsKey("systemInstruction"))
    }

    @Test fun requestMapsRolesToolsAndMergesSameRole() {
        val b = sentBody(req(
            tools = listOf(ToolDef("f", "desc", """{"type":"object","properties":{"a":{"type":"string"}}}""")),
            messages = listOf(
                LlmMessage.User("q"),
                LlmMessage.Assistant("thinking", listOf(
                    LlmEvent.ToolCall("f_0", "f", """{"a":"1"}"""),
                    LlmEvent.ToolCall("f_1", "f", "not json"),
                )),
                LlmMessage.ToolResult("f_0", "f", "result", false),
                LlmMessage.ToolResult("f_1", "f", "oops", true),
                LlmMessage.User("a"),
                LlmMessage.Assistant("", listOf(LlmEvent.ToolCall("g_0", "g", "{}"))),
                LlmMessage.Assistant("more", emptyList()),
            ),
        ))
        val decl = b["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject
        assertEquals("f", decl["name"]!!.jsonPrimitive.content)
        assertEquals("desc", decl["description"]!!.jsonPrimitive.content)
        assertEquals("object", decl["parameters"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val c = b["contents"]!!.jsonArray.map { it.jsonObject }
        // consecutive same-role messages are merged into a single content with several parts
        assertEquals(listOf("user", "model", "user", "model"), c.map { it["role"]!!.jsonPrimitive.content })
        val model = c[1]["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals("thinking", model[0]["text"]!!.jsonPrimitive.content)
        assertEquals("f", model[1]["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("1", model[1]["functionCall"]!!.jsonObject["args"]!!.jsonObject["a"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), model[2]["functionCall"]!!.jsonObject["args"])
        val user = c[2]["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, user.size)
        val r0 = user[0]["functionResponse"]!!.jsonObject
        assertEquals("f", r0["name"]!!.jsonPrimitive.content)
        assertEquals("result", r0["response"]!!.jsonObject["result"]!!.jsonPrimitive.content)
        val r1 = user[1]["functionResponse"]!!.jsonObject
        assertEquals("f", r1["name"]!!.jsonPrimitive.content)
        assertEquals("oops", r1["response"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertEquals("a", user[2]["text"]!!.jsonPrimitive.content)
        val model2 = c[3]["parts"]!!.jsonArray.map { it.jsonObject }
        assertEquals(2, model2.size)
        assertTrue(model2[0].containsKey("functionCall"))
        assertEquals("more", model2[1]["text"]!!.jsonPrimitive.content)
    }

    @Test fun toolResultUsesNameNotCallId() {
        val b = sentBody(req(messages = listOf(LlmMessage.User("q"), LlmMessage.Assistant("", listOf(LlmEvent.ToolCall("zzz", "lookup", "{}"))), LlmMessage.ToolResult("zzz", "lookup", "r", false))))
        val fr = b["contents"]!!.jsonArray[2].jsonObject["parts"]!!.jsonArray[0].jsonObject["functionResponse"]!!.jsonObject
        assertEquals("lookup", fr["name"]!!.jsonPrimitive.content)
        assertFalse(fr.toString().contains("zzz"))
    }

    // ---- schema sanitizer ----

    @Test fun sanitizerStripsUnsupportedKeywordsRecursively() {
        val p = declaredParams("""{
          "${'$'}schema":"http://json-schema.org/draft-07/schema#","title":"T","type":"object","additionalProperties":false,
          "${'$'}defs":{"X":{"type":"string"}},
          "required":["a"],
          "properties":{
            "a":{"type":"string","description":"da","default":"x","examples":["y"],"title":"A","format":"email","enum":["x","y"]},
            "title":{"type":"string"},
            "n":{"type":"object","additionalProperties":{"type":"string"},"properties":{"z":{"type":"integer","default":1}}},
            "l":{"type":"array","items":{"type":"object","additionalProperties":false,"properties":{"q":{"type":"number","examples":[1]}}}},
            "r":{"${'$'}ref":"#/${'$'}defs/X"}
          }}""")!!
        val s = p.toString()
        for (bad in listOf("\$schema", "additionalProperties", "\$defs", "\$ref", "\"default\"", "examples", "\"T\"", "\"A\"")) {
            assertFalse("$bad in $s", s.contains(bad))
        }
        val props = p["properties"]!!.jsonObject
        assertTrue("property named title must survive", props.containsKey("title"))
        assertEquals(listOf("a"), p["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        val a = props["a"]!!.jsonObject
        assertEquals("da", a["description"]!!.jsonPrimitive.content)
        assertEquals("email", a["format"]!!.jsonPrimitive.content)
        assertEquals(listOf("x", "y"), a["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("integer", props["n"]!!.jsonObject["properties"]!!.jsonObject["z"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val item = props["l"]!!.jsonObject["items"]!!.jsonObject
        assertEquals("number", item["properties"]!!.jsonObject["q"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test fun sanitizerConvertsTypeArrayToNullable() {
        val p = declaredParams("""{"type":"object","properties":{
            "a":{"type":["string","null"]},"b":{"type":["null","integer"]},"c":{"type":["number"]}}}""")!!
        val props = p["properties"]!!.jsonObject
        assertEquals("string", props["a"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("true", props["a"]!!.jsonObject["nullable"]!!.jsonPrimitive.content)
        assertEquals("integer", props["b"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("true", props["b"]!!.jsonObject["nullable"]!!.jsonPrimitive.content)
        assertEquals("number", props["c"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertFalse(props["c"]!!.jsonObject.containsKey("nullable"))
    }

    @Test fun toolWithoutPropertiesOmitsParameters() {
        for (schema in listOf(
            """{"type":"object","properties":{}}""",
            """{"type":"object"}""",
            """{"type":"object","additionalProperties":false}""",
            "{}",
            "not json",
        )) assertNull(schema, declaredParams(schema))
        // description and name are still sent
        val b = sentBody(req(tools = listOf(ToolDef("f", "d", """{"type":"object","properties":{}}"""))))
        val decl = b["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("name", "description"), decl.keys)
    }

    private fun props(schema: String) = declaredParams(schema)!!["properties"]!!.jsonObject
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    @Test fun anyOfNullableString() {
        val a = props("""{"type":"object","properties":{"a":{"anyOf":[{"type":"string"},{"type":"null"}],"description":"x"}}}""")["a"]!!.jsonObject
        assertEquals("string", a.str("type")); assertEquals("true", a.str("nullable")); assertEquals("x", a.str("description"))
        assertFalse(a.containsKey("anyOf"))
    }

    @Test fun oneOfFirstNonNullBranchWinsAndSiblingDescriptionWins() {
        val a = props("""{"type":"object","properties":{"a":{"oneOf":[{"type":"integer","description":"b"},{"type":"string"}],"description":"sib"}}}""")["a"]!!.jsonObject
        assertEquals("integer", a.str("type")); assertEquals("sib", a.str("description")); assertFalse(a.containsKey("nullable"))
    }

    @Test fun allOfMergesPropertiesAndUnionsRequired() {
        val p = declaredParams("""{"allOf":[
            {"type":"object","properties":{"a":{"type":"string"}},"required":["a"]},
            {"properties":{"b":{"type":"integer"}},"required":["b"]}]}""")!!
        assertEquals("object", p.str("type"))
        assertEquals(setOf("a", "b"), p["properties"]!!.jsonObject.keys)
        assertEquals(setOf("a", "b"), p["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet())
    }

    @Test fun anyOfInsideArrayItems() {
        val l = props("""{"type":"object","properties":{"l":{"type":"array","items":{"anyOf":[{"type":"number"},{"type":"null"}]}}}}""")["l"]!!.jsonObject
        val item = l["items"]!!.jsonObject
        assertEquals("number", item.str("type")); assertEquals("true", item.str("nullable"))
    }

    @Test fun bareRefAndEmptySchemaBecomeString() {
        val ps = props("""{"type":"object","properties":{"r":{"${'$'}ref":"#/x","description":"d"},"e":{}}}""")
        assertEquals("string", ps["r"]!!.jsonObject.str("type")); assertEquals("d", ps["r"]!!.jsonObject.str("description"))
        assertEquals("string", ps["e"]!!.jsonObject.str("type"))
    }

    @Test fun nestedEmptyObjectBecomesString() {
        val ps = props("""{"type":"object","properties":{"o":{"type":"object","description":"d","properties":{}},"p":{"type":"object"}}}""")
        assertEquals("string", ps["o"]!!.jsonObject.str("type")); assertEquals("d", ps["o"]!!.jsonObject.str("description"))
        assertFalse(ps["o"]!!.jsonObject.containsKey("properties"))
        assertEquals("string", ps["p"]!!.jsonObject.str("type"))
    }

    @Test fun requiredFilteredToExistingProperties() {
        val p = declaredParams("""{"type":"object","properties":{"a":{"type":"string"},"n":{"type":"object","properties":{"x":{"type":"string"}},"required":["x","gone"]}},"required":["a","missing"]}""")!!
        assertEquals(listOf("a"), p["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("x"), p["properties"]!!.jsonObject["n"]!!.jsonObject["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(declaredParams("""{"type":"object","properties":{"a":{"type":"string"}},"required":["zz"]}""")!!.containsKey("required"))
    }

    @Test fun numericEnumBecomesStringEnum() {
        val a = props("""{"type":"object","properties":{"a":{"type":"integer","enum":[1,2]}}}""")["a"]!!.jsonObject
        assertEquals("string", a.str("type")); assertEquals(listOf("1", "2"), a["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun typelessNumericAndBooleanEnumsBecomeStringEnums() {
        val p = props("""{"type":"object","properties":{"a":{"enum":[1,2]},"b":{"type":"boolean","enum":[true]}}}""")
        assertEquals("string", p["a"]!!.jsonObject.str("type"))
        assertEquals(listOf("1", "2"), p["a"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("string", p["b"]!!.jsonObject.str("type"))
        assertEquals(listOf("true"), p["b"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun arrayWithoutItemsGetsStringItems() {
        val a = props("""{"type":"object","properties":{"a":{"type":"array"}}}""")["a"]!!.jsonObject
        assertEquals("string", a["items"]!!.jsonObject.str("type"))
    }

    @Test fun topLevelStaysObjectAndEmptyToolStillOmitsParameters() {
        assertEquals("object", declaredParams("""{"type":"object","properties":{"a":{}}}""")!!.str("type"))
        assertNull(declaredParams("""{"anyOf":[{"type":"object"}]}"""))
    }

    @Test fun notionStyleSchemaEveryPropertyHasType() {
        val p = declaredParams("""{"type":"object","properties":{
          "query":{"anyOf":[{"type":"string"},{"type":"null"}],"description":"q"},
          "filter":{"type":"object","properties":{
             "property":{"type":"string"},
             "value":{"anyOf":[{"${'$'}ref":"#/${'$'}defs/V"},{"type":"null"}]},
             "and":{"type":"array","items":{"type":"object","properties":{"op":{"oneOf":[{"type":"string","enum":["a","b"]},{"type":"null"}]}},"required":["op","nope"]}}},
             "additionalProperties":false},
          "sorts":{"type":"array","items":{"type":"object","properties":{"dir":{"type":"string"},"cfg":{"type":"object","additionalProperties":true}}}},
          "page_size":{"type":["integer","null"]}},
          "required":["query"],"additionalProperties":false}""")!!
        fun check(o: JsonObject, path: String) {
            if (path != "top") assertTrue("no type at $path", o.containsKey("type"))
            o["properties"]?.jsonObject?.forEach { (k, v) -> check(v.jsonObject, "$path.$k") }
            o["items"]?.let { check(it.jsonObject, "$path[]") }
        }
        check(p, "top")
        val s = p.toString()
        for (bad in listOf("anyOf", "oneOf", "\$ref", "additionalProperties", "nope")) assertFalse("$bad in $s", s.contains(bad))
        assertEquals("true", p["properties"]!!.jsonObject["query"]!!.jsonObject.str("nullable"))
    }

    // ---- listModels ----

    @Test fun listModelsFiltersStripsPrefixAndFollowsPages() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"models":[
            {"name":"models/gemini-a","supportedGenerationMethods":["generateContent","countTokens"]},
            {"name":"models/embed","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"tok2"}"""))
        server.enqueue(MockResponse().setBody("""{"models":[
            {"name":"models/gemini-b","supportedGenerationMethods":["generateContent"]},
            {"name":"models/nomethods"}]}"""))
        assertEquals(listOf("gemini-a", "gemini-b"), client().listModels())
        val r1 = server.takeRequest()
        assertEquals("/v1beta/models?pageSize=1000", r1.path)
        assertEquals(key, r1.getHeader("x-goog-api-key"))
        assertFalse(r1.path!!.contains(key))
        assertEquals("/v1beta/models?pageSize=1000&pageToken=tok2", server.takeRequest().path)
    }

    @Test fun listModelsPagesBounded() = runBlocking {
        repeat(10) {
            server.enqueue(MockResponse().setBody("""{"models":[{"name":"models/m$it","supportedGenerationMethods":["generateContent"]}],"nextPageToken":"t"}"""))
        }
        assertEquals(5, client().listModels().size)
        assertEquals(5, server.requestCount)
    }

    @Test fun listModelsOrThrowReportsInvalidKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"status":"INVALID_ARGUMENT","message":"API key not valid"}}"""))
        val e = runCatching { client().listModelsOrThrow() }.exceptionOrNull() as uk.nordtek.characterchat.llm.LlmException
        assertEquals(LlmErrorKind.INVALID_KEY, e.kind)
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
        val c = "data: " + chunk(text("x")) + "\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(Buffer().writeUtf8(c.repeat(2000))).throttleBody(c.length.toLong(), 50, TimeUnit.MILLISECONDS))
        val got = withTimeout(10_000) { client().stream(req()).take(2).toList() }
        assertEquals(2, got.size)
        val deadline = System.currentTimeMillis() + 5_000
        while (http.dispatcher.runningCallsCount() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(0, http.dispatcher.runningCallsCount())
    }
}
