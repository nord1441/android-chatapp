package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uk.nordtek.characterchat.mcp.DenyCode
import uk.nordtek.characterchat.mcp.ToolResult
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class McpNotionWriterTest {
    private val db = NotionSchemaParserTest.DB
    private val ds = NotionSchemaParserTest.DS
    private val world = FakeNotion()
    private val clock = MutableClock(Instant.parse("2026-10-23T07:00:00Z"))
    private val zone = ZoneOffset.ofHours(9)
    private val info = NotionDatabaseInfoProvider(world.host, world.serverId, InMemoryDatabaseInfoStore(), clock = clock)
    private val page = "%032x".format(0xabc001)

    /** Stands in for the policy-wrapped host: scripted, records calls. */
    private val policyHost = FakeRawHost()

    private var current: String? = db
    private fun writer() = McpNotionWriter(
        policyHost, world.host, world.serverId, info, clock, callTimeout = 5.seconds, zone = zone,
        currentDatabaseId = { current },
    )

    private suspend fun expect(kind: NotionWriteException.Kind, block: suspend () -> Unit): NotionWriteException {
        try {
            block()
        } catch (e: NotionWriteException) {
            assertEquals(e.message, kind, e.kind)
            return e
        }
        fail("expected NotionWriteException($kind)")
        throw AssertionError()
    }

    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content

    // ---------------- request shapes ----------------

    @Test fun createSessionPageRequest() = runTest {
        policyHost.handler = { _, _ -> ToolResult("""{"pages":[{"id":"${NotionIds.dashed(page)}"}]}""", false) }
        val id = writer().createSessionPage(NotionIds.dashed(db), "天気の相談", "Miku", "OpenAI gpt-5", Instant.parse("2026-10-23T07:20:00Z"))
        assertEquals(page, id)
        val call = policyHost.calls.single()
        assertEquals("notion1__notion-create-pages", call.name)
        assertEquals(setOf("pages", "parent", "allow_async"), call.args.keys)
        assertFalse(call.args["allow_async"]!!.jsonPrimitive.boolean)
        assertEquals(mapOf("data_source_id" to NotionIds.dashed(ds)), call.args["parent"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        val p = call.args["pages"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("properties"), p.keys)
        val props = p["properties"]!!.jsonObject
        assertEquals(setOf("名前", "date:日時:start", "date:日時:is_datetime", "キャラ", "LLM"), props.keys)
        assertEquals("天気の相談", props.str("名前"))
        assertEquals("2026-10-23T16:20:00+09:00", props.str("date:日時:start"))
        assertEquals("1", props["date:日時:is_datetime"]!!.jsonPrimitive.content)
        assertFalse(props["date:日時:is_datetime"]!!.jsonPrimitive.isString)
        assertEquals("Miku", props.str("キャラ"))
        assertEquals("OpenAI gpt-5", props.str("LLM"))
    }

    @Test fun createSkipsMissingAndWrongTypedColumns() = runTest {
        world.schemaOutput = """<data-source-state>{"schema":{"Name":{"type":"title"},"日時":{"type":"rich_text"},"キャラ":{"type":"select"}}}</data-source-state>"""
        policyHost.handler = { _, _ -> ToolResult("""[{"id":"$page"}]""", false) }
        writer().createSessionPage(db, "t", "Miku", "x", clock.instant())
        val props = policyHost.calls.single().args["pages"]!!.jsonArray[0].jsonObject["properties"]!!.jsonObject
        assertEquals(setOf("Name", "キャラ"), props.keys) // 日時 is not a date column; LLM is missing
    }

    @Test fun createWithoutDataSourceUsesDatabaseParent() = runTest {
        // schema printed directly in the database output, no data-source tag
        world.dbOutput = """<data-source-state>{"schema":{"名前":{"type":"title"}}}</data-source-state>"""
        policyHost.handler = { _, _ -> ToolResult("""{"pages":[{"id":"$page"}]}""", false) }
        writer().createSessionPage(db, "t", "c", "l", clock.instant())
        assertEquals(mapOf("database_id" to NotionIds.dashed(db)), policyHost.calls.single().args["parent"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
    }

    @Test fun createNeutralizesEveryString() = runTest {
        policyHost.handler = { _, _ -> ToolResult("""{"pages":[{"id":"$page"}]}""", false) }
        val hostile = "<synced-block-reference url=\"https://www.notion.so/$page\">x</synced-block-reference> \\ ${"a1b2c3d4".repeat(5)}"
        writer().createSessionPage(db, hostile, hostile, hostile, clock.instant())
        val props = policyHost.calls.single().args["pages"]!!.jsonArray[0].jsonObject["properties"]!!.jsonObject
        for (k in listOf("名前", "キャラ", "LLM")) {
            val v = props.str(k)
            assertEquals(NotionText.title(hostile), v)
            assertFalse(v, v.contains("<") || v.contains("://") || v.contains("\\"))
        }
    }

    @Test fun appendSummaryRequest() = runTest {
        policyHost.handler = { _, _ -> ToolResult("{}", false) }
        writer().appendSummary(page, "明日は晴れ。\n\n傘は不要。\n<b>x</b>", Instant.parse("2026-10-23T07:21:59Z"))
        val call = policyHost.calls.single()
        assertEquals("notion1__notion-update-page", call.name)
        assertEquals(setOf("page_id", "command", "content", "position", "allow_async"), call.args.keys)
        assertEquals(NotionIds.dashed(page), call.args.str("page_id"))
        assertEquals("insert_content", call.args.str("command"))
        assertEquals(mapOf("type" to "end"), call.args["position"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        assertFalse(call.args["allow_async"]!!.jsonPrimitive.boolean)
        assertEquals("- 2026-10-23 16:21  明日は晴れ。\n  傘は不要。\n  ‹b›x‹/b›", call.args.str("content"))
        assertNull(NotionMarkup.violation(call.args.str("content")))
    }

    @Test fun createForNonCurrentDatabaseIsPermanentUpFront() = runTest {
        current = "e".repeat(32)
        val e = expect(NotionWriteException.Kind.PERMANENT) { writer().createSessionPage(db, "t", "c", "l", clock.instant()) }
        assertEquals("データベースが変更されました", e.message)
        current = null
        expect(NotionWriteException.Kind.PERMANENT) { writer().createSessionPage(db, "t", "c", "l", clock.instant()) }
        assertTrue(policyHost.calls.isEmpty())
        assertTrue(world.host.calls.isEmpty()) // not even a schema fetch
        current = NotionIds.dashed(db) // any accepted id form of the same database
        policyHost.handler = { _, _ -> ToolResult("""{"pages":[{"id":"$page"}]}""", false) }
        assertEquals(page, writer().createSessionPage(db, "t", "c", "l", clock.instant()))
    }

    @Test fun appendToPageOfAnotherDatabaseIsPermanentUpFront() = runTest {
        val w = McpNotionWriter(
            policyHost, world.host, world.serverId, info, clock, zone = zone,
            currentDatabaseId = { db }, pageDatabaseOf = { if (it == page) "e".repeat(32) else null },
        )
        val e = expect(NotionWriteException.Kind.PERMANENT) { w.appendSummary(page, "x", clock.instant()) }
        assertEquals("データベースが変更されました", e.message)
        assertTrue(policyHost.calls.isEmpty())
        policyHost.handler = { _, _ -> ToolResult("{}", false) }
        w.appendSummary("1".repeat(32), "x", clock.instant()) // unknown page: left to the policy
        assertEquals(1, policyHost.calls.size)
    }

    @Test fun appendRejectsBadPageId() = runTest {
        expect(NotionWriteException.Kind.PERMANENT) { writer().appendSummary("../etc", "x", clock.instant()) }
        assertTrue(policyHost.calls.isEmpty())
    }

    // ---------------- created page id ----------------

    @Test fun pageIdFromResults() {
        val dashed = NotionIds.dashed(page)
        assertEquals(page, McpNotionWriter.pageIdFrom("""{"pages":[{"id":"$dashed","url":"https://www.notion.so/x-$db"}]}"""))
        assertEquals(page, McpNotionWriter.pageIdFrom("""[{"id":"$page"}]"""))
        assertEquals(page, McpNotionWriter.pageIdFrom("""{"text":"{\"pages\":[{\"id\":\"$dashed\"}]}"}"""))
        assertEquals(page, McpNotionWriter.pageIdFrom("Created 1 page: https://www.notion.so/Title-$page and more https://www.notion.so/$db"))
        assertEquals(page, McpNotionWriter.pageIdFrom("""{"pages":[{"url":"https://www.notion.so/$page"}]}"""))
        assertNull(McpNotionWriter.pageIdFrom("""{"task_id":"t1","status":"pending"}"""))
        assertNull(McpNotionWriter.pageIdFrom("ok"))
        assertNull(McpNotionWriter.pageIdFrom("""{"pages":[{"id":"not-an-id"}]}"""))
        assertNull(McpNotionWriter.pageIdFrom("https://evil.com/$page"))
    }

    @Test fun asyncOrIdlessCreateIsPermanent() = runTest {
        policyHost.handler = { _, _ -> ToolResult("""{"task_id":"t1","status":"pending"}""", false) }
        val e = expect(NotionWriteException.Kind.PERMANENT) { writer().createSessionPage(db, "t", "c", "l", clock.instant()) }
        assertEquals("ページIDを取得できませんでした", e.message)
        // the database / data source id itself is never accepted as the created page
        policyHost.handler = { _, _ -> ToolResult("""{"pages":[{"id":"$ds"}]}""", false) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().createSessionPage(db, "t", "c", "l", clock.instant()) }
    }

    // ---------------- error mapping ----------------

    /** Policy denials are classified by the reason CODE, whatever the wording says. */
    @Test fun policyDenialKindDependsOnTheCodeNotTheText() = runTest {
        val text = "この操作は許可されていません: ${NotionScopePolicy.PAGE_UNAVAILABLE}"
        for ((code, kind) in listOf(DenyCode.POLICY to NotionWriteException.Kind.PERMANENT, DenyCode.UNVERIFIED to NotionWriteException.Kind.TRANSIENT)) {
            policyHost.handler = { _, _ -> ToolResult(text, true, code) }
            expect(kind) { writer().appendSummary(page, "x", clock.instant()) }
            expect(kind) { writer().createSessionPage(db, "t", "c", "l", clock.instant()) }
        }
        // a misleading wording must not change the outcome
        policyHost.handler = { _, _ -> ToolResult("この操作は許可されていません: 確認できません", true, DenyCode.POLICY) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().appendSummary(page, "x", clock.instant()) }
        policyHost.handler = { _, _ -> ToolResult("この操作は許可されていません: 専用データベースの外は操作できません", true, DenyCode.UNVERIFIED) }
        expect(NotionWriteException.Kind.TRANSIENT) { writer().appendSummary(page, "x", clock.instant()) }
    }

    @Test fun errorMappingTable() = runTest {
        val table = listOf(
            "認証が必要です。設定画面からログインしてください" to NotionWriteException.Kind.TRANSIENT,
            "Unauthorized to access this resource" to NotionWriteException.Kind.TRANSIENT,
            "Validation error: body.pages[0] is invalid" to NotionWriteException.Kind.PERMANENT,
            "Invalid page id" to NotionWriteException.Kind.PERMANENT,
            "object_not_found" to NotionWriteException.Kind.PERMANENT,
            "Could not find page with ID" to NotionWriteException.Kind.PERMANENT,
            "Page does not exist" to NotionWriteException.Kind.PERMANENT,
            "ツールの実行に失敗しました" to NotionWriteException.Kind.TRANSIENT,
            "ツールがタイムアウトしました" to NotionWriteException.Kind.TRANSIENT,
            "Rate limited" to NotionWriteException.Kind.TRANSIENT,
            "未知のツールです" to NotionWriteException.Kind.TRANSIENT,
            // hub / client transport texts are always transient, whatever the embedded detail says
            "MCPサーバーとの通信に失敗しました: invalid certificate (SSLHandshakeException)" to NotionWriteException.Kind.TRANSIENT,
            "MCPサーバーとの通信に失敗しました: object_not_found" to NotionWriteException.Kind.TRANSIENT,
            "ツールがタイムアウトしました: invalid" to NotionWriteException.Kind.TRANSIENT,
            "ツールの実行に失敗しました: does not exist" to NotionWriteException.Kind.TRANSIENT,
            // a JSON-RPC error from the server itself is still classified
            "MCPエラー: Invalid params" to NotionWriteException.Kind.PERMANENT,
        )
        for ((text, kind) in table) {
            policyHost.handler = { _, _ -> ToolResult(text, true) }
            expect(kind) { writer().appendSummary(page, "x", clock.instant()) }
            expect(kind) { writer().createSessionPage(db, "t", "c", "l", clock.instant()) }
        }
    }

    @Test fun genericPolicyDenyIsTransientByName() {
        val generic = NotionToolCall.failureOf("${NotionToolCall.DENIED_PREFIX}: ${NotionScopePolicy.GENERIC_REASON}")
        assertEquals(NotionWriteException.Kind.TRANSIENT, generic.kind)
        assertEquals("安全性を確認できませんでした", NotionScopePolicy.GENERIC_REASON)
    }

    @Test fun thrownExceptionsAreTransientAndSecretFree() = runTest {
        for (t in listOf(IOException("Bearer secret-token"), IllegalStateException("secret-token"), StackOverflowError())) {
            policyHost.handler = { _, _ -> throw t }
            val e = expect(NotionWriteException.Kind.TRANSIENT) { writer().appendSummary(page, "x", clock.instant()) }
            assertFalse(e.message!!, e.message!!.contains("secret"))
        }
    }

    @Test fun echoedToolTextIsShortAndNeutralized() = runTest {
        policyHost.handler = { _, _ -> ToolResult("invalid <b>https://evil.com/" + "x".repeat(500), true) }
        val e = expect(NotionWriteException.Kind.PERMANENT) { writer().appendSummary(page, "x", clock.instant()) }
        val m = e.message!!
        assertTrue(m, m.length <= 100)
        assertFalse(m, m.contains("<") || m.contains("://"))
    }

    @Test fun ownTimeoutIsTransient() = runTest {
        policyHost.handler = { _, _ -> delay(10.minutes); ToolResult("{}", false) }
        val e = expect(NotionWriteException.Kind.TRANSIENT) { writer().appendSummary(page, "x", clock.instant()) }
        assertEquals("タイムアウト", e.message)
    }

    @Test fun foreignTimeoutInsideHostIsTransient() = runTest {
        policyHost.handler = { _, _ -> withTimeout(1) { delay(1000) }; ToolResult("{}", false) }
        expect(NotionWriteException.Kind.TRANSIENT) { writer().appendSummary(page, "x", clock.instant()) }
    }

    @Test fun callerCancellationPropagates() = runTest {
        val gate = CompletableDeferred<Unit>()
        policyHost.handler = { _, _ -> gate.await(); ToolResult("{}", false) }
        var caught: Throwable? = null
        val job = launch {
            try {
                writer().appendSummary(page, "x", clock.instant())
            } catch (e: Throwable) {
                caught = e
                throw e
            }
        }
        runCurrent()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue("$caught", caught is CancellationException)
    }

    // ---------------- ensureDatabaseProperties ----------------

    @Test fun ensureAddsOnlyMissingColumnsThroughRawHostAndIsIdempotent() = runTest {
        world.schemaOutput = """<data-source-state>{"schema":{"Name":{"type":"title"},"キャラ":{"type":"rich_text"}}}</data-source-state>"""
        world.override = { bare, _ ->
            if (bare == "notion-update-data-source") {
                world.schemaOutput = """<data-source-state>{"schema":{"Name":{"type":"title"},"キャラ":{"type":"rich_text"},"日時":{"type":"date"},"LLM":{"type":"rich_text"}}}</data-source-state>"""
                ToolResult("ok", false)
            } else null
        }
        val w = writer()
        w.ensureDatabaseProperties(db)
        val ddl = world.host.named("notion-update-data-source").single()
        assertEquals("notion1__notion-update-data-source", ddl.name)
        assertEquals(setOf("data_source_id", "statements"), ddl.args.keys)
        assertEquals(NotionIds.dashed(ds), ddl.args.str("data_source_id"))
        assertEquals("ADD COLUMN \"日時\" DATE; ADD COLUMN \"LLM\" RICH_TEXT", ddl.args.str("statements"))
        assertTrue(policyHost.calls.isEmpty()) // app-initiated: never through the LLM policy
        // refreshed after the change: the cache now knows the new columns
        assertEquals(NotionPropType.DATE, info.get(db).properties["日時"])

        w.ensureDatabaseProperties(db)
        assertEquals(1, world.host.named("notion-update-data-source").size)
    }

    @Test fun ensureAddsAllThreeAndLeavesDifferentTypesAlone() = runTest {
        world.schemaOutput = """<data-source-state>{"schema":{"Name":{"type":"title"}}}</data-source-state>"""
        writer().ensureDatabaseProperties(db)
        assertEquals(
            "ADD COLUMN \"日時\" DATE; ADD COLUMN \"キャラ\" RICH_TEXT; ADD COLUMN \"LLM\" RICH_TEXT",
            world.host.named("notion-update-data-source").single().args.str("statements"),
        )
        world.host.calls.clear()
        world.schemaOutput = """<data-source-state>{"schema":{"Name":{"type":"title"},"日時":{"type":"rich_text"},"キャラ":{"type":"select"},"LLM":{"type":"number"}}}</data-source-state>"""
        writer().ensureDatabaseProperties(db)
        assertTrue(world.host.named("notion-update-data-source").isEmpty())
    }

    @Test fun ensureWithoutDataSourceIsPermanent() = runTest {
        world.dbOutput = """<data-source-state>{"schema":{"Name":{"type":"title"}}}</data-source-state>"""
        expect(NotionWriteException.Kind.PERMANENT) { writer().ensureDatabaseProperties(db) }
        assertTrue(world.host.named("notion-update-data-source").isEmpty())
    }

    @Test fun ensureErrorsAreMapped() = runTest {
        world.schemaOutput = """<data-source-state>{"schema":{"Name":{"type":"title"}}}</data-source-state>"""
        world.override = { bare, _ -> if (bare == "notion-update-data-source") ToolResult("Validation error", true) else null }
        expect(NotionWriteException.Kind.PERMANENT) { writer().ensureDatabaseProperties(db) }
        world.override = { bare, _ -> if (bare == "notion-update-data-source") ToolResult("ツールの実行に失敗しました", true) else null }
        expect(NotionWriteException.Kind.TRANSIENT) { writer().ensureDatabaseProperties(db) }
    }

    @Test fun statementGuard() {
        assertTrue(McpNotionWriter.isSafeStatement("ADD COLUMN \"日時\" DATE"))
        assertTrue(McpNotionWriter.isSafeStatement("ADD COLUMN \"日時\" DATE; ADD COLUMN \"キャラ\" RICH_TEXT; ADD COLUMN \"LLM\" RICH_TEXT"))
        for (bad in listOf(
            "", "ADD COLUMN \"日時\" DATE;", "ADD COLUMN \"日時\" DATE; DROP COLUMN \"名前\"",
            "ADD COLUMN \"Evil\" DATE", "ADD COLUMN \"LLM\" RELATION('x')", "ADD COLUMN \"LLM\" RICH_TEXT\n; DROP COLUMN \"x\"",
            "ALTER COLUMN \"LLM\" RICH_TEXT", "add column \"LLM\" RICH_TEXT", "ADD COLUMN \"LLM\" RICH_TEXT ",
            "RENAME COLUMN \"名前\" TO \"x\"; ADD COLUMN \"LLM\" RICH_TEXT",
        )) assertFalse(bad, McpNotionWriter.isSafeStatement(bad))
    }
}
