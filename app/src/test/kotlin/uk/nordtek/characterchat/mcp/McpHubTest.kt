package uk.nordtek.characterchat.mcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.llm.ToolDef

class McpHubTest {
    private class FakeClient(
        server: McpServer,
        val tools: List<String> = emptyList(),
        val fail: Boolean = false,
        val delayMs: Long = 0,
        val calls: MutableList<String> = mutableListOf(),
    ) : McpClient(server, OkHttpClient(), object : McpAuthProvider {
        override suspend fun authorizationHeader(server: McpServer): String? = null
        override suspend fun onUnauthorized(server: McpServer) = Unit
    }) {
        override suspend fun listToolsOrThrow(): List<ToolDef> {
            if (fail) throw IllegalStateException("down")
            return tools.map { ToolDef(it, "desc $it", """{"type":"object"}""") }
        }
        override suspend fun callTool(name: String, argsJson: String): ToolResult {
            calls += "${this.hashCode()}:$name"
            if (delayMs > 0) delay(delayMs)
            return ToolResult("called $name", false)
        }
    }

    private fun srv(id: String, enabled: Boolean = true, disabled: Set<String> = emptySet(), url: String = "https://$id.example/mcp") =
        McpServer(id, id.uppercase(), url, McpAuth.NONE, null, enabled, disabled)

    private fun hub(
        servers: List<McpServer>,
        tools: Map<String, List<String>>,
        fail: Set<String> = emptySet(),
        calls: MutableList<String> = mutableListOf(),
        delayMs: Long = 0,
        timeout: Long = 60_000,
    ) = McpHub(flowOf(servers), { s -> FakeClient(s, tools[s.id].orEmpty(), s.id in fail, delayMs, calls) }, timeout)

    @Test fun prefixesAndRoutes() = runTest {
        val calls = mutableListOf<String>()
        val h = hub(listOf(srv("a"), srv("b")), mapOf("a" to listOf("x"), "b" to listOf("x", "y")), calls = calls)
        val t = h.listTools()
        assertEquals(listOf("a__x", "b__x", "b__y"), t.map { it.name })
        assertEquals("desc x", t[0].description)
        assertEquals(ToolResult("called y", false), h.call("b__y", "{}"))
        assertTrue(calls.single().endsWith(":y"))
    }

    @Test fun disabledToolsAndServersExcluded() = runTest {
        val calls = mutableListOf<String>()
        val h = hub(
            listOf(srv("a", disabled = setOf("x")), srv("b", enabled = false)),
            mapOf("a" to listOf("x", "y"), "b" to listOf("z")), calls = calls,
        )
        assertEquals(listOf("a__y"), h.listTools().map { it.name })
        for (n in listOf("a__x", "b__z", "nope", "a__", "__y", "a")) {
            assertEquals(ToolResult("未知のツールです", true), h.call(n, "{}"))
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun toolDisabledAfterListingIsNotCallable() = runTest {
        val flow = MutableStateFlow(listOf(srv("a")))
        val calls = mutableListOf<String>()
        val h = McpHub(flow, { s -> FakeClient(s, listOf("x"), calls = calls) })
        h.listTools()
        flow.value = listOf(srv("a", disabled = setOf("x")))
        assertTrue(h.call("a__x", "{}").isError)
        assertTrue(calls.isEmpty())
    }

    @Test fun failingServerIsTolerated() = runTest {
        val h = hub(listOf(srv("a"), srv("b")), mapOf("a" to listOf("x"), "b" to listOf("y")), fail = setOf("a"))
        assertEquals(listOf("b__y"), h.listTools().map { it.name })
        assertEquals("called y", h.call("b__y", "{}").content)
    }

    @Test fun namesAreSanitizedAndRouted() = runTest {
        val long = "t".repeat(80)
        val h = hub(listOf(srv("a")), mapOf("a" to listOf("my tool.v2", long)))
        val names = h.listTools().map { it.name }
        assertEquals("a__my_tool_v2", names[0])
        assertEquals(64, names[1].length)
        assertTrue(names.all { Regex("[a-zA-Z0-9_-]{1,64}").matches(it) })
        assertEquals("called my tool.v2", h.call("a__my_tool_v2", "{}").content)
        assertEquals("called $long", h.call(names[1], "{}").content)
    }

    @Test fun collidingNamesKeepFirst() = runTest {
        val h = hub(listOf(srv("a")), mapOf("a" to listOf("x y", "x_y", "x.y")))
        assertEquals(listOf("a__x_y"), h.listTools().map { it.name })
        assertEquals("called x y", h.call("a__x_y", "{}").content)
    }

    @Test fun routesByFirstDoubleUnderscore() = runTest {
        val h = hub(listOf(srv("a")), mapOf("a" to listOf("p__q")))
        assertEquals(listOf("a__p__q"), h.listTools().map { it.name })
        assertEquals("called p__q", h.call("a__p__q", "{}").content)
    }

    @Test fun callWithoutPriorListingStillWorks() = runTest {
        val h = hub(listOf(srv("a")), mapOf("a" to listOf("x")))
        assertEquals("called x", h.call("a__x", "{}").content)
    }

    @Test fun timeoutBecomesToolResult() = runTest {
        val h = hub(listOf(srv("a")), mapOf("a" to listOf("x")), delayMs = 10_000, timeout = 1_000)
        h.listTools()
        assertEquals(ToolResult("ツールがタイムアウトしました", true), h.call("a__x", "{}"))
    }

    @Test fun clientCachedAndRecreatedWhenUrlChanges() = runTest {
        val flow = MutableStateFlow(listOf(srv("a")))
        var created = 0
        val h = McpHub(flow, { s -> created++; FakeClient(s, listOf("x")) })
        h.listTools(); h.listTools(); h.call("a__x", "{}")
        assertEquals(1, created)
        flow.value = listOf(srv("a", url = "https://other.example/mcp"))
        h.listTools()
        assertEquals(2, created)
    }

    @Test fun failedListingSaysWhyAndIsRetried() = runTest {
        var failure: Exception? = McpUnauthorizedException()
        val h = McpHub(flowOf(listOf(srv("a"))), { s ->
            object : McpClient(s, OkHttpClient(), object : McpAuthProvider {
                override suspend fun authorizationHeader(server: McpServer): String? = null
                override suspend fun onUnauthorized(server: McpServer) = Unit
            }) {
                override suspend fun listToolsOrThrow(): List<ToolDef> {
                    failure?.let { throw it }
                    return listOf(ToolDef("x", "d", """{"type":"object"}"""))
                }
                override suspend fun callTool(name: String, argsJson: String) = ToolResult("called $name", false)
            }
        })
        assertEquals(ToolResult("認証が必要です。設定からログインし直してください", true), h.call("a__x", "{}"))
        failure = IllegalStateException("down")
        assertEquals(ToolResult("MCPサーバーとの通信に失敗しました", true), h.call("a__x", "{}"))
        failure = null // logged in again: no restart needed
        assertEquals("called x", h.call("a__x", "{}").content)
        assertEquals(ToolResult("未知のツールです", true), h.call("zzz__x", "{}"))
    }
}
