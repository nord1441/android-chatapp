package uk.nordtek.characterchat.memory

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.llm.ToolDef
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.mcp.ToolResult

class PolicyToolHostTest {
    private val sid = "notion-main"
    private val pre = "${sid}__"
    private val db = "1429989f-e8ac-4eff-bc8f-57f56486db54"
    private val ds = "f336d0bc-b841-465b-8045-024475c079dd"
    private val inPage = "11111111111111111111111111111111"
    private val outPage = "33333333333333333333333333333333"

    private class FakeInner(val names: List<String>) : ToolHost {
        val calls = mutableListOf<Pair<String, String>>()
        override suspend fun listTools(): List<ToolDef> = names.map { ToolDef(it, "d", """{"type":"object"}""") }
        override suspend fun call(name: String, argsJson: String): ToolResult {
            calls += name to argsJson
            return ToolResult("ok $name", false)
        }
    }

    private val allNotion = listOf(
        "notion-search", "notion-fetch", "notion-create-pages", "notion-update-page", "notion-move-pages",
        "notion-delete-pages", "notion-duplicate-page", "notion-create-comment", "notion-update-data-source",
        "notion-create-database", "notion-get-users", "notion-query-data-sources", "notion-brand-new-tool",
    )

    private fun inner() = FakeInner(
        allNotion.map { pre + it } + listOf("weather__forecast", "notion__notion-move-pages", "other-notion-main__x"),
    )

    private fun policy(throwing: Boolean = false) = NotionScopePolicy(
        databaseId = db,
        parentOf = { id ->
            if (throwing) throw IllegalStateException("boom")
            when (id) { inPage -> "collection://$ds"; else -> "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" }
        },
        dataSourceIds = { setOf("collection://$ds") },
    )

    @Test fun listToolsExposesOnlyFourNotionToolsPlusOthers() = runTest {
        val host = PolicyToolHost(inner(), policy(), sid)
        assertEquals(
            listOf(
                "${pre}notion-search", "${pre}notion-fetch", "${pre}notion-create-pages", "${pre}notion-update-page",
                "weather__forecast", "notion__notion-move-pages", "other-notion-main__x",
            ),
            host.listTools().map { it.name },
        )
    }

    @Test fun hiddenToolCalledByNameDeniedWithoutInner() = runTest {
        val inner = inner()
        val host = PolicyToolHost(inner, policy(), sid)
        for (t in listOf("notion-move-pages", "notion-delete-pages", "notion-duplicate-page", "notion-brand-new-tool", "")) {
            val r = host.call(pre + t, """{"page_or_database_ids":["$inPage"]}""")
            assertTrue(r.isError)
            assertTrue(r.content, r.content.startsWith("この操作は許可されていません: "))
        }
        val r = host.call("NOTION-MAIN__notion-move-pages", "{}")
        assertTrue(r.isError)
        assertTrue(inner.calls.isEmpty())
    }

    @Test fun denyDoesNotCallInner() = runTest {
        val inner = inner()
        val host = PolicyToolHost(inner, policy(), sid)
        val r = host.call("${pre}notion-update-page", """{"page_id":"$outPage","command":"update_properties","properties":{}}""")
        assertTrue(r.isError)
        assertTrue(r.content.startsWith("この操作は許可されていません: "))
        assertEquals(uk.nordtek.characterchat.mcp.DenyCode.POLICY, r.denial)
        val r2 = host.call("${pre}notion-fetch", "not json")
        assertTrue(r2.isError)
        assertTrue(inner.calls.isEmpty())
    }

    @Test fun allowForwardsRewrittenArgsWithPrefixedName() = runTest {
        val inner = inner()
        val host = PolicyToolHost(inner, policy(), sid)
        val r = host.call("${pre}notion-search", """{"query":"q","page_url":"https://www.notion.so/$outPage"}""")
        assertEquals(ToolResult("ok ${pre}notion-search", false), r)
        val (name, args) = inner.calls.single()
        assertEquals("${pre}notion-search", name)
        val o = Json.parseToJsonElement(args).jsonObject
        assertEquals("collection://$ds", o["data_source_url"]!!.jsonPrimitive.content)
        assertTrue(o["page_url"] == null)
    }

    @Test fun nonNotionToolsPassThroughUntouched() = runTest {
        val inner = inner()
        val host = PolicyToolHost(inner, policy(), sid)
        val raw = """{ "anything" : [1,2,3], "parent": {"page_id":"x"} }"""
        assertEquals(ToolResult("ok weather__forecast", false), host.call("weather__forecast", raw))
        host.call("notion__notion-move-pages", raw)
        host.call("other-notion-main__x", "garbage")
        assertEquals(
            listOf("weather__forecast" to raw, "notion__notion-move-pages" to raw, "other-notion-main__x" to "garbage"),
            inner.calls,
        )
    }

    @Test fun policyExceptionFailsClosed() = runTest {
        val inner = inner()
        val host = PolicyToolHost(inner, policy(throwing = true), sid)
        val r = host.call("${pre}notion-fetch", """{"id":"$inPage"}""")
        assertTrue(r.isError)
        assertTrue(inner.calls.isEmpty())
    }

    @Test fun pageInScopeFetchForwarded() = runTest {
        val inner = inner()
        val host = PolicyToolHost(inner, policy(), sid)
        assertEquals(false, host.call("${pre}notion-fetch", """{"id":"$inPage"}""").isError)
        assertEquals(1, inner.calls.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidServerIdRejected() {
        PolicyToolHost(inner(), policy(), "bad id.x")
    }
}
