package uk.nordtek.characterchat.mcp

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class McpClientTest {
    private lateinit var web: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { web = MockWebServer().also { it.start() } }
    @After fun tearDown() { try { web.shutdown() } catch (_: java.io.IOException) {} }

    private class FakeAuth(var header: String? = null, val afterUnauthorized: String? = null) : McpAuthProvider {
        val unauthorizedCalls = AtomicInteger()
        override suspend fun authorizationHeader(server: McpServer) = header
        override suspend fun onUnauthorized(server: McpServer) {
            unauthorizedCalls.incrementAndGet()
            header = afterUnauthorized
        }
    }

    private fun server() = McpServer("s1", "S", web.url("/mcp").toString(), McpAuth.NONE, null, true, emptySet())
    private fun client(auth: McpAuthProvider = FakeAuth(), max: Long = 8L * 1024 * 1024) = McpClient(server(), http, auth, max)

    private fun json(body: String, vararg headers: Pair<String, String>) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body).also { r ->
            headers.forEach { r.setHeader(it.first, it.second) }
        }

    private fun sse(vararg events: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(events.joinToString("") { "data: $it\n\n" })

    private fun rpc(id: Int, result: String) = """{"jsonrpc":"2.0","id":$id,"result":$result}"""
    private val initResult = """{"protocolVersion":"2025-03-26","capabilities":{},"serverInfo":{"name":"x","version":"1"}}"""

    /** Routes by JSON-RPC method; ids are echoed from the request. */
    private fun serve(handler: (method: String, id: Int?, req: RecordedRequest) -> MockResponse?) {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                val method = Regex("\"method\":\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: ""
                val id = Regex("\"id\":(\\d+)").find(body)?.groupValues?.get(1)?.toInt()
                request.setBodyText(body)
                return handler(method, id, request) ?: MockResponse().setResponseCode(500)
            }
        }
    }
    private val bodies = java.util.concurrent.ConcurrentHashMap<RecordedRequest, String>()
    private fun RecordedRequest.setBodyText(s: String) { bodies[this] = s }
    private fun RecordedRequest.text() = bodies[this] ?: ""

    private fun standard(
        tools: (Int, RecordedRequest) -> MockResponse,
        call: (Int, RecordedRequest) -> MockResponse = { id, _ -> json(rpc(id, """{"content":[{"type":"text","text":"ok"}]}""")) },
    ) = serve { m, id, req ->
        when (m) {
            "initialize" -> json(rpc(id!!, initResult), "Mcp-Session-Id" to "sess-1")
            "notifications/initialized" -> MockResponse().setResponseCode(202)
            "tools/list" -> tools(id!!, req)
            "tools/call" -> call(id!!, req)
            else -> null
        }
    }

    private fun toolsJson(id: Int, names: String = "a") = json(
        rpc(id, """{"tools":[{"name":"$names","description":"d","inputSchema":{"type":"object","properties":{"x":{"type":"string"}}}}]}"""),
    )

    @Test fun initializeSendsHandshakeAndSessionHeadersAreReplayed() = runBlocking {
        standard(tools = { id, _ -> toolsJson(id) })
        val tools = client().listTools()
        assertEquals(listOf("a"), tools.map { it.name })
        assertEquals("d", tools[0].description)
        assertTrue(tools[0].inputSchemaJson.contains("\"properties\""))
        val init = web.takeRequest()
        assertEquals("application/json, text/event-stream", init.getHeader("Accept"))
        assertTrue(init.getHeader("Content-Type")!!.startsWith("application/json"))
        assertTrue(init.text().contains("\"protocolVersion\":\"2025-06-18\""))
        assertTrue(init.text().contains("\"name\":\"CharacterChat\""))
        assertNull(init.getHeader("Mcp-Session-Id"))
        val notif = web.takeRequest()
        assertEquals("sess-1", notif.getHeader("Mcp-Session-Id"))
        assertEquals("2025-03-26", notif.getHeader("MCP-Protocol-Version"))
        assertTrue(notif.text().contains("notifications/initialized"))
        assertFalse(notif.text().contains("\"id\""))
        val list = web.takeRequest()
        assertEquals("sess-1", list.getHeader("Mcp-Session-Id"))
        assertEquals("2025-03-26", list.getHeader("MCP-Protocol-Version"))
        assertEquals(3, web.requestCount)
    }

    @Test fun missingSchemaDefaultsAndNullDescription() = runBlocking {
        standard(tools = { id, _ -> json(rpc(id, """{"tools":[{"name":"t","description":null},{"description":"noname"}]}""")) })
        val t = client().listTools()
        assertEquals(1, t.size)
        assertEquals("", t[0].description)
        assertEquals("""{"type":"object"}""", t[0].inputSchemaJson)
    }

    @Test fun sseResponsesWithUnrelatedNotificationFirst() = runBlocking {
        serve { m, id, _ ->
            when (m) {
                "initialize" -> sse("""{"jsonrpc":"2.0","method":"notifications/message","params":{}}""", rpc(id!!, initResult))
                "notifications/initialized" -> MockResponse().setResponseCode(202)
                "tools/list" -> sse("""{"jsonrpc":"2.0","method":"notifications/progress"}""", rpc(99, "{}"), toolsBody(id!!))
                "tools/call" -> sse("""{"jsonrpc":"2.0","method":"notifications/x"}""", rpc(id!!, """{"content":[{"type":"text","text":"hi"}]}"""))
                else -> null
            }
        }
        val c = client()
        assertEquals(listOf("a"), c.listTools().map { it.name })
        assertEquals(ToolResult("hi", false), c.callTool("a", "{}"))
    }

    private fun toolsBody(id: Int) = rpc(id, """{"tools":[{"name":"a"}]}""")

    @Test fun paginationFollowsNextCursor() = runBlocking {
        standard(tools = { id, req ->
            if (req.text().contains("\"cursor\":\"c2\"")) json(rpc(id, """{"tools":[{"name":"b"}]}"""))
            else json(rpc(id, """{"tools":[{"name":"a"}],"nextCursor":"c2"}"""))
        })
        assertEquals(listOf("a", "b"), client().listTools().map { it.name })
    }

    @Test fun paginationIsBounded() = runBlocking {
        standard(tools = { id, _ -> json(rpc(id, """{"tools":[{"name":"a"}],"nextCursor":"again"}""")) })
        assertEquals(20, client().listTools().size)
    }

    @Test fun callToolSendsArgumentsAndJoinsText() = runBlocking {
        var seen = ""
        standard(
            tools = { id, _ -> toolsJson(id) },
            call = { id, req ->
                seen = req.text()
                json(rpc(id, """{"content":[{"type":"text","text":"l1"},{"type":"image","data":"xx","mimeType":"image/png"},{"type":"resource","resource":{}},{"type":"text","text":"l2"}]}"""))
            },
        )
        val r = client().callTool("a", """{"q":"hi"}""")
        assertEquals(ToolResult("l1\n[image]\n[resource]\nl2", false), r)
        assertTrue(seen.contains("\"name\":\"a\""))
        assertTrue(seen.contains("\"arguments\":{\"q\":\"hi\"}"))
    }

    @Test fun isErrorAndJsonRpcErrorMapping() = runBlocking {
        standard(
            tools = { id, _ -> toolsJson(id) },
            call = { id, req ->
                if (req.text().contains("\"name\":\"bad\"")) json(rpc(id, """{"content":[{"type":"text","text":"boom"}],"isError":true}"""))
                else json("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32602,"message":"${"x".repeat(500)}"}}""")
            },
        )
        val c = client()
        assertEquals(ToolResult("boom", true), c.callTool("bad", "{}"))
        val e = c.callTool("other", "{}")
        assertTrue(e.isError)
        assertEquals("MCPエラー: ".length + 300, e.content.length)
        assertTrue(c.callTool("a", "not json").isError)
    }

    @Test fun unauthorizedCallsHookOnceAndRetriesOnce() = runBlocking {
        val authSeen = java.util.concurrent.CopyOnWriteArrayList<String?>()
        serve { m, id, req ->
            authSeen += req.getHeader("Authorization")
            if (req.getHeader("Authorization") != "Bearer new") return@serve MockResponse().setResponseCode(401)
            when (m) {
                "initialize" -> json(rpc(id!!, initResult))
                "notifications/initialized" -> MockResponse().setResponseCode(202)
                else -> toolsJson(id!!)
            }
        }
        val auth = FakeAuth("Bearer old", afterUnauthorized = "Bearer new")
        assertEquals(listOf("a"), client(auth).listTools().map { it.name })
        assertEquals(1, auth.unauthorizedCalls.get())
        assertEquals("Bearer old", authSeen[0]); assertEquals("Bearer new", authSeen[1])
    }

    @Test fun unauthorizedTwiceGivesErrorWithoutLoop() = runBlocking {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(401)
        }
        val auth = FakeAuth("Bearer SECRET-1", afterUnauthorized = "Bearer SECRET-2")
        val c = client(auth)
        assertTrue(c.listTools().isEmpty())
        assertEquals(1, auth.unauthorizedCalls.get())
        assertEquals(2, web.requestCount)
        val r = c.callTool("a", "{}")
        assertEquals(ToolResult("認証が必要です。設定からログインし直してください", true), r)
        assertFalse(r.content.contains("SECRET"))
    }

    @Test fun sessionExpiredReinitializesOnceAndRetries() = runBlocking {
        val inits = AtomicInteger()
        serve { m, id, req ->
            when (m) {
                "initialize" -> json(rpc(id!!, initResult), "Mcp-Session-Id" to "s${inits.incrementAndGet()}")
                "notifications/initialized" -> MockResponse().setResponseCode(202)
                "tools/list" -> if (req.getHeader("Mcp-Session-Id") == "s1") MockResponse().setResponseCode(404) else toolsJson(id!!)
                else -> null
            }
        }
        assertEquals(listOf("a"), client().listTools().map { it.name })
        assertEquals(2, inits.get())
    }

    @Test fun persistent404DoesNotLoop() = runBlocking {
        val inits = AtomicInteger()
        serve { m, id, _ ->
            when (m) {
                "initialize" -> { inits.incrementAndGet(); json(rpc(id!!, initResult), "Mcp-Session-Id" to "s") }
                "notifications/initialized" -> MockResponse().setResponseCode(202)
                else -> MockResponse().setResponseCode(404)
            }
        }
        assertTrue(client().listTools().isEmpty())
        assertEquals(2, inits.get())
    }

    @Test fun garbageResponsesDoNotCrash() = runBlocking {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setHeader("Content-Type", "text/html").setBody("<html>hi</html>")
        }
        val c = client()
        assertTrue(c.listTools().isEmpty())
        assertTrue(c.callTool("a", "{}").isError)
    }

    @Test fun serverDownGivesEmptyListAndErrorResult() = runBlocking {
        web.shutdown()
        val c = client()
        assertTrue(c.listTools().isEmpty())
        assertTrue(c.callTool("a", "{}").isError)
    }

    @Test fun headerInjectionRejectedWithoutCallingServer() = runBlocking {
        val evil = "Bearer abc\r\nX-Evil: 1"
        val c = client(FakeAuth(evil))
        assertTrue(c.listTools().isEmpty())
        val r = c.callTool("a", "{}")
        assertEquals(ToolResult("認証が必要です。設定からログインし直してください", true), r)
        assertFalse(r.content.contains("abc"))
        assertEquals(0, web.requestCount)
        // non-ASCII is rejected the same way
        assertEquals(
            ToolResult("認証が必要です。設定からログインし直してください", true),
            client(FakeAuth("Bearer é")).callTool("a", "{}"),
        )
        assertEquals(0, web.requestCount)
    }

    @Test fun authorizationHeaderUsedVerbatimAndNotLeakedInErrors() = runBlocking {
        serve { m, id, req ->
            if (m == "tools/call") MockResponse().setResponseCode(500).setBody("Bearer TOPSECRET")
            else if (m == "initialize") json(rpc(id!!, initResult))
            else MockResponse().setResponseCode(202)
        }
        val r = client(FakeAuth("Token TOPSECRET")).callTool("a", "{}")
        assertTrue(r.isError)
        assertFalse(r.content.contains("TOPSECRET"))
        assertEquals("Token TOPSECRET", web.takeRequest().getHeader("Authorization"))
    }

    private val tooLarge = ToolResult("サーバーの応答が大きすぎます", true)

    /** initialize/initialized answered normally; every other request gets [big]. */
    private fun serveBig(big: () -> MockResponse) = serve { m, id, _ ->
        when (m) {
            "initialize" -> json(rpc(id!!, initResult))
            "notifications/initialized" -> MockResponse().setResponseCode(202)
            else -> big()
        }
    }

    private fun assertConnectionsClosed() {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && http.dispatcher.runningCallsCount() > 0) Thread.sleep(20)
        assertEquals(0, http.dispatcher.runningCallsCount())
    }

    @Test fun overLongSseLineWithoutNewlineFailsCleanly() = runBlocking {
        serveBig {
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: " + "x".repeat(5_000))
                .setSocketPolicy(SocketPolicy.KEEP_OPEN)
        }
        val c = client(max = 1_000)
        assertTrue(c.listTools().isEmpty())
        assertEquals(tooLarge, c.callTool("a", "{}"))
        assertConnectionsClosed()
    }

    @Test fun sseTotalBytesCapStopsManySmallLines() = runBlocking {
        serveBig {
            MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"jsonrpc\":\"2.0\",\"method\":\"n\"}\n\n".repeat(200)) // ~8 KB of notifications
        }
        val c = client(max = 1_000)
        assertTrue(c.listTools().isEmpty())
        assertEquals(tooLarge, c.callTool("a", "{}"))
    }

    @Test fun oversizedJsonBodyFailsCleanly() = runBlocking {
        serveBig { json(rpc(1, """{"content":[{"type":"text","text":"${"y".repeat(3_000)}"}]}""")) }
        assertEquals(tooLarge, client(max = 1_000).callTool("a", "{}"))
    }

    @Test fun sseLineExactlyAtLimitStillWorks() = runBlocking {
        serve { m, id, _ ->
            when (m) {
                "initialize" -> json(rpc(id!!, initResult))
                "notifications/initialized" -> MockResponse().setResponseCode(202)
                else -> {
                    val payload = rpc(id!!, """{"content":[{"type":"text","text":"${"o".repeat(300)}"}]}""")
                    // "data: " + payload is exactly the limit
                    MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: $payload\n\n")
                }
            }
        }
        val line = "data: " + rpc(2, """{"content":[{"type":"text","text":"${"o".repeat(300)}"}]}""")
        assertEquals(ToolResult("o".repeat(300), false), client(max = line.length.toLong()).callTool("a", "{}"))
        assertEquals(tooLarge, client(max = line.length - 1L).callTool("a", "{}"))
    }

    @Test fun cancellingCallerClosesConnection() = runBlocking {
        serve { m, id, _ ->
            if (m == "initialize") json(rpc(id!!, initResult))
            else if (m == "notifications/initialized") MockResponse().setResponseCode(202)
            else MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {}\n\n")
                .setBodyDelay(30, TimeUnit.SECONDS).setSocketPolicy(SocketPolicy.KEEP_OPEN)
        }
        val c = client()
        val job = async(Dispatchers.Default, start = CoroutineStart.DEFAULT) { c.callTool("a", "{}") }
        // wait until the tools/call request arrived
        repeat(3) { web.takeRequest(5, TimeUnit.SECONDS) }
        job.cancel()
        withTimeout(5_000) { try { job.await() } catch (_: kotlinx.coroutines.CancellationException) {} }
        var running = http.dispatcher.runningCallsCount()
        var stable = 0
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && stable < 5) {
            running = http.dispatcher.runningCallsCount()
            if (running == 0) stable++ else stable = 0
            delay(20)
        }
        assertEquals(0, running)
    }
}
