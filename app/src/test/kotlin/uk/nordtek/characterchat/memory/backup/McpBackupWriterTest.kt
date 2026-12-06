package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uk.nordtek.characterchat.mcp.ToolResult
import uk.nordtek.characterchat.memory.FULL_SCHEMA
import uk.nordtek.characterchat.memory.FakeNotion
import uk.nordtek.characterchat.memory.FetchParentResolver
import uk.nordtek.characterchat.memory.MutableClock
import uk.nordtek.characterchat.memory.NotionDatabaseInfoProvider
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionSchemaParserTest
import uk.nordtek.characterchat.memory.NotionWriteException
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

class McpBackupWriterTest {
    private val db = "41f7c1f8f3548076828bcb80ba526920"
    private val ds = "41f7c1f8-f354-8057-af6a-000b6d16f4b3"
    private val page = "41f7c1f8f354810d8531c98e09a3f160"
    private val memoryDb = NotionSchemaParserTest.DB
    /** The memory database's data source. */
    private val memDs = NotionSchemaParserTest.DS
    private val clock = MutableClock(Instant.parse("2026-11-21T06:00:00Z"))

    private fun res(name: String) = javaClass.classLoader!!.getResource("notion-backup/$name")!!.readText()

    private val fullSchema = """
        <data-source url="{{collection://$ds}}">
        <data-source-state>
        {"schema":{"名前":{"type":"title"},"日時":{"type":"date"},"キャラ":{"type":"rich_text"},"LLM":{"type":"rich_text"},
         "セッションID":{"type":"rich_text"},"メッセージ数":{"type":"number"},"最終更新":{"type":"date"}}}
        </data-source-state>
        </data-source>
    """.trimIndent()
    private val titleOnlySchema = """
        <data-source url="{{collection://$ds}}">
        <data-source-state>
        {"schema":{"名前":{"type":"title"}}}
        </data-source-state>
        </data-source>
    """.trimIndent()

    private val world = FakeNotion(schemaOutput = fullSchema, dbOutput = NotionSchemaParserTest.DB_FETCH) // dbOutput: the memory database
    private var backup: String? = db
    private var memory: String? = memoryDb

    init {
        world.parents[page] = "collection://$ds"
        world.override = { bare, args ->
            when (bare) {
                "notion-fetch" -> {
                    val id = args["id"]!!.jsonPrimitive.content
                    val n = NotionIds.normalize(id)
                    when {
                        n == db -> ToolResult(res("fetch-database.json"), false)
                        n == memoryDb -> ToolResult(NotionSchemaParserTest.DB_FETCH, false)
                        n == memDs -> ToolResult(FULL_SCHEMA, false)
                        n == NotionIds.normalize(ds) -> ToolResult(world.schemaOutput, false)
                        n == page && world.parents[page]!!.contains(ds) -> ToolResult(res("fetch-page-roundtrip.json"), false)
                        else -> null
                    }
                }
                "notion-create-pages" -> {
                    world.parents[page] = "collection://$ds"
                    ToolResult(res("create-page.json"), false)
                }
                "notion-query-data-sources" ->
                    if (args["data"]!!.jsonObject.containsKey("start_cursor")) ToolResult(res("query-view-last-page.json"), false)
                    else ToolResult(res("query-view-page1.json"), false)
                else -> null
            }
        }
    }

    private fun writer(): McpBackupWriter {
        val info = NotionDatabaseInfoProvider(world.host, world.serverId, MemoryInfoStore(), clock = clock, currentDatabaseId = { backup })
        val memoryInfo = NotionDatabaseInfoProvider(world.host, world.serverId, MemoryInfoStore(), clock = clock, currentDatabaseId = { memory })
        return McpBackupWriter(
            world.host, world.serverId, FetchParentResolver(world.host, "${world.serverId}__"), info, memoryInfo,
            backupDatabaseId = { backup }, memoryDatabaseId = { memory }, callTimeout = 5.seconds, zone = ZoneOffset.UTC,
        )
    }

    private suspend fun expect(kind: NotionWriteException.Kind, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: NotionWriteException) {
            assertEquals(e.message, kind, e.kind)
            return
        }
        fail("expected NotionWriteException($kind)")
    }

    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private val writeTools = listOf("notion-create-pages", "notion-update-page", "notion-update-data-source")
    private fun writeCalls() = writeTools.flatMap { world.host.named(it) }
    private val at = Instant.parse("2026-11-21T01:05:00Z")

    @Test fun createSessionPage_sendsPropertiesAndHeader_andReturnsPageId() = runTest {
        val header = BackupTranscript.header("spike-0001")
        val id = writer().createSessionPage(db, "[spike] roundtrip", "テスト太郎", "fugu", Instant.parse("2026-11-21T01:00:00Z"), header)
        assertEquals(page, id)
        val call = world.host.named("notion-create-pages").single()
        assertEquals("notion1__notion-create-pages", call.name)
        assertEquals(mapOf("type" to "data_source_id", "data_source_id" to ds), call.args["parent"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        val p = call.args["pages"]!!.jsonArray.single().jsonObject
        assertEquals(header, p.str("content"))
        val props = p["properties"]!!.jsonObject
        assertEquals("[spike] roundtrip", props.str("名前"))
        assertEquals("2026-11-21T01:00:00+00:00", props.str("date:日時:start"))
        assertEquals("1", props.str("date:日時:is_datetime"))
        assertEquals("テスト太郎", props.str("キャラ"))
        assertEquals("fugu", props.str("LLM"))
        assertEquals("spike-0001", props.str("セッションID"))
        assertEquals("0", props.str("メッセージ数"))
        assertFalse(props["メッセージ数"]!!.jsonPrimitive.isString)
        assertEquals("2026-11-21T01:00:00+00:00", props.str("date:最終更新:start"))
    }

    @Test fun appendTranscript_usesInsertContentAtEnd_andUpdatesCountColumn() = runTest {
        writer().appendTranscript(db, page, "```txt\n{}\n```", 7, at)
        val updates = world.host.named("notion-update-page")
        assertEquals(2, updates.size)
        val ins = updates[0].args
        assertEquals(NotionIds.dashed(page), ins.str("page_id"))
        assertEquals("insert_content", ins.str("command"))
        assertEquals("```txt\n{}\n```", ins.str("content"))
        assertEquals("end", ins["position"]!!.jsonObject.str("type"))
        val upd = updates[1].args
        assertEquals("update_properties", upd.str("command"))
        val props = upd["properties"]!!.jsonObject
        assertEquals("7", props.str("メッセージ数"))
        assertEquals("2026-11-21T01:05:00+00:00", props.str("date:最終更新:start"))
        assertEquals("1", props.str("date:最終更新:is_datetime"))
    }

    @Test fun append_toPageOutsideBackupDatabase_isRejectedWithoutCalling() = runTest {
        world.parents[page] = "collection://0a1b2c3d-0000-4000-8000-00000000abcd"
        val w = writer()
        expect(NotionWriteException.Kind.PERMANENT) { w.appendTranscript(db, page, "x", 1, at) }
        expect(NotionWriteException.Kind.PERMANENT) { w.readPage(db, page) }
        assertTrue(writeCalls().isEmpty())
        // unresolvable parent -> fail closed (transient)
        world.parents.remove(page)
        expect(NotionWriteException.Kind.TRANSIENT) { writer().appendTranscript(db, page, "x", 1, at) }
        expect(NotionWriteException.Kind.TRANSIENT) { writer().readPage(db, page) }
        assertTrue(writeCalls().isEmpty())
    }

    @Test fun databaseIdMismatchAndMemoryDatabaseAreRejected() = runTest {
        expect(NotionWriteException.Kind.PERMANENT) { writer().appendTranscript(memoryDb, page, "x", 1, at) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().createSessionPage(memoryDb, "t", "c", "l", at, BackupTranscript.header("s")) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().listSessions(memoryDb, null) }
        backup = memoryDb // the configured backup database IS the memory database
        expect(NotionWriteException.Kind.PERMANENT) { writer().createSessionPage(memoryDb, "t", "c", "l", at, BackupTranscript.header("s")) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().appendTranscript(memoryDb, page, "x", 1, at) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().readPage(memoryDb, page) }
        expect(NotionWriteException.Kind.PERMANENT) { writer().ensureDatabaseProperties(memoryDb) }
        backup = null
        expect(NotionWriteException.Kind.PERMANENT) { writer().readPage(db, page) }
        assertTrue(world.host.calls.isEmpty())
    }

    @Test fun onlyAllowlistedToolsAreCalled() = runTest {
        world.schemaOutput = titleOnlySchema
        val w = writer()
        w.ensureDatabaseProperties(db)
        world.schemaOutput = fullSchema
        val w2 = writer()
        w2.createSessionPage(db, "t", "c", "l", at, BackupTranscript.header("s"))
        w2.appendTranscript(db, page, "x", 1, at)
        w2.listSessions(db, null)
        w2.readPage(db, page)
        val allowed = setOf("create-pages", "update-page", "fetch", "query-data-sources", "update-data-source").map { "notion1__notion-$it" }.toSet()
        val used = world.host.calls.map { it.name }.toSet()
        assertTrue(used.toString(), allowed.containsAll(used))
        assertTrue("notion1__notion-query-data-sources" in used)
    }

    @Test fun listSessions_parsesPagesAndCursor() = runTest {
        val w = writer()
        val first = w.listSessions(db, null)
        assertEquals(2, first.items.size)
        assertEquals("s:mcp_non_archived_9da26d3e-a305-4e82-b644-9a37cb29db0b:41f7c1f8-f354-814a-8b06-dfed3742f278", first.nextCursor)
        val a = first.items[0]
        assertEquals("41f7c1f8f3548100aa10c3413e1e81b1", a.pageId)
        assertEquals("spike-list-24", a.syncId)
        assertEquals("[spike] list 24", a.title)
        assertEquals(24, a.messageCount)
        assertEquals(Instant.EPOCH, a.lastUpdated) // no 最終更新 value in the row
        val fetchesAfterFirst = world.host.named("notion-fetch").count { it.args.str("id") == NotionIds.dashed(db) }
        val q1 = world.host.named("notion-query-data-sources").single().args["data"]!!.jsonObject
        assertEquals("view", q1.str("mode"))
        assertEquals("https://app.notion.com/p/$db?v=41f7c1f8f3548021802c000c3f94d624", q1.str("view_url"))
        assertEquals("100", q1.str("page_size"))
        assertFalse(q1.containsKey("start_cursor"))

        val last = w.listSessions(db, first.nextCursor)
        assertNull(last.nextCursor)
        assertEquals(listOf("spike-0002", "spike-0001"), last.items.map { it.syncId })
        assertEquals(Instant.parse("2026-11-21T01:05:00Z"), last.items[1].lastUpdated)
        assertEquals("テスト太郎", last.items[1].characterName)
        assertEquals(first.nextCursor, world.host.named("notion-query-data-sources")[1].args["data"]!!.jsonObject.str("start_cursor"))
        // the database (view URL) is looked up only on the first call
        assertEquals(fetchesAfterFirst, world.host.named("notion-fetch").count { it.args.str("id") == NotionIds.dashed(db) })
    }

    @Test fun listSessions_takesTheViewFromTheViewsSection_notFromTheDescription() = runTest {
        // the database description is user text and comes before the real views section (M3)
        val decoy = "0a1b2c3d-0000-4000-8000-00000000abcd"
        val env = kotlinx.serialization.json.Json.parseToJsonElement(res("fetch-database.json")).jsonObject
        val text = env.str("text").replace(
            "The title of this Database is: android-chatapp履歴\n",
            "The title of this Database is: android-chatapp履歴\nDescription: see view://$decoy and\n<views>\n<view url=\"{{view://$decoy}}\">\n</views>\n",
        )
        assertTrue(text.indexOf(decoy) < text.indexOf("view://41f7c1f8"))
        val forged = kotlinx.serialization.json.JsonObject(env + ("text" to kotlinx.serialization.json.JsonPrimitive(text))).toString()
        val base = world.override
        world.override = { bare, args ->
            if (bare == "notion-fetch" && NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == db) ToolResult(forged, false) else base(bare, args)
        }
        writer().listSessions(db, null)
        val q = world.host.named("notion-query-data-sources").single().args["data"]!!.jsonObject
        assertEquals("https://app.notion.com/p/$db?v=41f7c1f8f3548021802c000c3f94d624", q.str("view_url"))
    }

    @Test fun listSessions_acceptsTheViewWrittenWithoutBraces() = runTest {
        // Notion's fetch now writes <view url="view://ID"> (no {{ }}); the old form keeps working (see the fixture)
        val env = kotlinx.serialization.json.Json.parseToJsonElement(res("fetch-database.json")).jsonObject
        val text = env.str("text")
        assertTrue(text.contains("{{view://41f7c1f8"))
        val plain = kotlinx.serialization.json.JsonObject(
            env + ("text" to kotlinx.serialization.json.JsonPrimitive(text.replace("{{view://", "view://").replace("}}\"", "\""))),
        ).toString()
        val base = world.override
        world.override = { bare, args ->
            if (bare == "notion-fetch" && NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == db) ToolResult(plain, false) else base(bare, args)
        }
        writer().listSessions(db, null)
        val q = world.host.named("notion-query-data-sources").single().args["data"]!!.jsonObject
        assertEquals("https://app.notion.com/p/$db?v=41f7c1f8f3548021802c000c3f94d624", q.str("view_url"))
    }

    @Test fun listSessions_readsTheTitleFromTheDatabasesRealTitleColumn() = runTest {
        world.schemaOutput = fullSchema.replace("\"名前\"", "\"Name\"")
        val base = world.override
        world.override = { bare, args ->
            if (bare == "notion-query-data-sources") ToolResult(
                """{"results":[{"Name":"English title \\[x\\]","名前":"wrong","セッションID":"s1","url":"https://app.notion.com/p/$page"}],"has_more":false}""", false,
            ) else base!!(bare, args)
        }
        assertEquals("English title [x]", writer().listSessions(db, null).items.single().title)
    }

    @Test fun listSessions_skipsRowsWithoutSessionId() = runTest {
        world.override = { bare, args ->
            when (bare) {
                "notion-fetch" -> if (NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == memoryDb) null else ToolResult(res("fetch-database.json"), false)
                "notion-query-data-sources" -> ToolResult(
                    """{"results":[{"名前":"x","url":"https://app.notion.com/p/$page"},{"セッションID":"","名前":"y","url":"https://app.notion.com/p/$page"}],"has_more":false}""", false,
                )
                else -> null
            }
        }
        val r = writer().listSessions(db, null)
        assertTrue(r.items.isEmpty())
        assertNull(r.nextCursor)
    }

    @Test fun readPage_returnsRecordedContentVerbatim() = runTest {
        val expectedStart = "初期本文 line1\n\nappend1 single line"
        val content = writer().readPage(db, page)
        assertTrue(content, content.startsWith(expectedStart))
        assertTrue(content, content.endsWith("tail line\n```"))
        assertFalse(content.contains("<content>"))
    }

    @Test fun ensureDatabaseProperties_addsOnlyConstantColumns() = runTest {
        world.schemaOutput = titleOnlySchema
        writer().ensureDatabaseProperties(db)
        val call = world.host.named("notion-update-data-source").single()
        assertEquals("collection://$ds", call.args.str("data_source_id"))
        assertEquals(
            "ADD COLUMN \"日時\" DATE; ADD COLUMN \"キャラ\" RICH_TEXT; ADD COLUMN \"LLM\" RICH_TEXT; " +
                "ADD COLUMN \"セッションID\" RICH_TEXT; ADD COLUMN \"メッセージ数\" NUMBER; ADD COLUMN \"最終更新\" DATE",
            call.args.str("statements"),
        )
        assertTrue(McpBackupWriter.isSafeStatement(call.args.str("statements")))
        assertFalse(McpBackupWriter.isSafeStatement("ADD COLUMN \"日時\" DATE; DROP COLUMN \"x\""))
        assertFalse(McpBackupWriter.isSafeStatement("ADD COLUMN \"日時\" NUMBER"))
        assertFalse(McpBackupWriter.isSafeStatement("ADD COLUMN \"メッセージ数\" DATE"))
        assertFalse(McpBackupWriter.isSafeStatement("ADD COLUMN \"x\" DATE"))
    }

    @Test fun ensureDatabaseProperties_noCallWhenColumnsExist() = runTest {
        writer().ensureDatabaseProperties(db)
        assertTrue(world.host.named("notion-update-data-source").isEmpty())
    }

    // ---- C1: the backup database and the memory database never share a database or data source id -----------------

    private val everyCall: List<suspend (McpBackupWriter, String) -> Unit> = listOf(
        { w, id -> w.ensureDatabaseProperties(id) },
        { w, id -> w.createSessionPage(id, "t", "c", "l", at, BackupTranscript.header("s")) },
        { w, id -> w.appendTranscript(id, page, "x", 1, at) },
        { w, id -> w.listSessions(id, null) },
        { w, id -> w.readPage(id, page) },
    )

    @Test fun backupIdThatIsADataSourceOfTheMemoryDatabase_isRejectedWithoutWriting() = runTest {
        val base = world.override
        // notion-fetch accepts a bare data-source id and answers with the data source itself (premise of C1)
        world.override = { bare, args ->
            // the memory database's data source has every backup column, so only the isolation check can refuse it
            if (bare == "notion-fetch" && NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == memDs) {
                ToolResult(fullSchema.replace(ds, NotionSchemaParserTest.DS_DASHED), false)
            } else base(bare, args)
        }
        world.parents[page] = "collection://${NotionSchemaParserTest.DS_DASHED}"
        backup = memDs
        for (call in everyCall) expect(NotionWriteException.Kind.PERMANENT) { call(writer(), memDs) }
        assertTrue(writeCalls().isEmpty())
        assertTrue(world.host.named("notion-query-data-sources").isEmpty())
    }

    @Test fun memoryIdThatIsADataSourceOfTheBackupDatabase_isRejectedWithoutWriting() = runTest {
        memory = NotionIds.normalize(ds) // the other direction: memory points at the backup database's data source
        for (call in everyCall) expect(NotionWriteException.Kind.PERMANENT) { call(writer(), db) }
        assertTrue(writeCalls().isEmpty())
        assertTrue(world.host.named("notion-query-data-sources").isEmpty())
    }

    @Test fun backupIdThatIsAnyDataSource_isRejected() = runTest {
        val other = "0a1b2c3d-0000-4000-8000-00000000abcd"
        val base = world.override
        world.override = { bare, args ->
            if (bare == "notion-fetch" && NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == NotionIds.normalize(other)) {
                ToolResult(fullSchema.replace(ds, other), false)
            } else base(bare, args)
        }
        backup = NotionIds.normalize(other)
        for (call in everyCall) expect(NotionWriteException.Kind.PERMANENT) { call(writer(), backup!!) }
        assertTrue(writeCalls().isEmpty())
    }

    @Test fun memoryDatabaseThatCannotBeRead_failsClosed() = runTest {
        val base = world.override
        var memoryDown = true
        world.override = { bare, args ->
            if (memoryDown && bare == "notion-fetch" && NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == memoryDb) {
                ToolResult("MCPサーバーとの通信に失敗しました", true)
            } else base(bare, args)
        }
        for (call in everyCall) expect(NotionWriteException.Kind.TRANSIENT) { call(writer(), db) }
        assertTrue(writeCalls().isEmpty())
        memoryDown = false
        writer().createSessionPage(db, "t", "c", "l", at, BackupTranscript.header("s"))
        assertEquals(1, world.host.named("notion-create-pages").size)
    }

    @Test fun withoutAMemoryDatabase_theMemoryDatabaseIsNeverFetched() = runTest {
        memory = null
        writer().createSessionPage(db, "t", "c", "l", at, BackupTranscript.header("s"))
        assertTrue(world.host.named("notion-fetch").none { NotionIds.normalize(it.args.str("id")) == memoryDb })
    }
}
