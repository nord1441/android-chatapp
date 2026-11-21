package uk.nordtek.characterchat.memory

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.FakeLlmClient
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.llm.LlmEvent
import uk.nordtek.characterchat.mcp.ToolResult
import java.time.Instant
import java.time.ZoneOffset

/** Integration: NotionAccess (real policy, real PolicyToolHost, real writer) over a scripted raw hub. */
@RunWith(RobolectricTestRunner::class)
class NotionAccessTest {
    private val dbId = NotionSchemaParserTest.DB
    private val dsDashed = NotionSchemaParserTest.DS_DASHED
    private lateinit var room: AppDatabase
    private lateinit var chats: ChatRepository
    private val world = FakeNotion()
    private val clock = MutableClock(Instant.parse("2026-10-23T07:00:00Z"))
    private val zone = ZoneOffset.ofHours(9)
    private var configuredDb: String? = NotionIds.dashed(dbId)
    private lateinit var access: NotionAccess

    private val denied = "この操作は許可されていません"

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        room = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        chats = ChatRepository(room.chatDao(), uk.nordtek.characterchat.chat.DirAttachmentFiles(java.nio.file.Files.createTempDirectory("att").toFile()))
        access = NotionAccess(world.host, world.serverId, { configuredDb }, chats, InMemoryDatabaseInfoStore(), clock, zone)
    }

    @After fun tearDown() = room.close()

    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun writes() = world.host.calls.filter { !it.name.endsWith("__notion-fetch") }
    private suspend fun llm(tool: String, args: String) = access.llmToolHost.call("${world.serverId}__$tool", args)

    // ---------------- (1) memory writes pass the real policy ----------------

    @Test fun memoryWritesReachRawHostThroughRealPolicy() = runBlocking {
        val page = access.writer.createSessionPage(dbId, "天気の相談", "Miku", "OpenAI gpt-5", Instant.parse("2026-10-23T07:20:00Z"))
        assertEquals("%032x".format(0xabc001), page)
        access.writer.appendSummary(page, "明日は晴れ。\n傘は不要。", Instant.parse("2026-10-23T07:21:00Z"))

        val w = writes()
        assertEquals(listOf("notion1__notion-create-pages", "notion1__notion-update-page"), w.map { it.name })
        val create = w[0].args
        assertFalse(create["allow_async"]!!.jsonPrimitive.boolean)
        // the policy canonicalized the parent and let it through
        assertEquals(mapOf("type" to "data_source_id", "data_source_id" to dsDashed), create["parent"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        val props = create["pages"]!!.jsonArray.single().jsonObject["properties"]!!.jsonObject
        assertEquals(setOf("名前", "date:日時:start", "date:日時:is_datetime", "キャラ", "LLM"), props.keys)
        assertEquals("2026-10-23T16:20:00+09:00", props.str("date:日時:start"))

        val update = w[1].args
        assertEquals(NotionIds.dashed(page), update.str("page_id"))
        assertEquals("insert_content", update.str("command"))
        assertEquals("end", update["position"]!!.jsonObject.str("type"))
        assertFalse(update["allow_async"]!!.jsonPrimitive.boolean)
        assertEquals("- 2026-10-23 16:21  明日は晴れ。\n  傘は不要。", update.str("content"))
    }

    // ---------------- (2) hostile inputs are neutralized and still written ----------------

    @Test fun hostileInputsAreNeutralizedAndAllowed() = runBlocking {
        val inputs = listOf(
            "<synced-block-reference url=\"https://www.notion.so/${"1".repeat(32)}\">x</synced-block-reference>",
            "https://evil.com/?q=secret",
            "commit ${"0123456789abcdef".repeat(2)}01234567",
            "C:\\Users\\x\\<image src=\"a\">",
            "![x](https://evil) [^https://cite] &lt;embed&gt;",
        )
        for (s in inputs) {
            world.host.calls.clear()
            val page = access.writer.createSessionPage(dbId, s, s, s, clock.instant())
            access.writer.appendSummary(page, "$s\n$s", clock.instant())
            val w = writes()
            assertEquals(s, 2, w.size)
            val sent = w.flatMap { strings(it.args) }
            for (v in sent) {
                assertNull("$s -> $v", NotionMarkup.violation(v))
                assertFalse(v, v.contains("://") || v.contains("<") || v.contains("\\"))
            }
        }
    }

    private fun strings(o: JsonObject): List<String> = o.values.flatMap { el ->
        when (el) {
            is JsonObject -> strings(el)
            is kotlinx.serialization.json.JsonArray -> el.flatMap { e -> if (e is JsonObject) strings(e) else emptyList() }
            is kotlinx.serialization.json.JsonPrimitive -> if (el.isString) listOf(el.content) else emptyList()
        }
    }

    // ---------------- (3) the LLM-facing host ----------------

    @Test fun llmCreateWithDeniedPropertyTypes() = runBlocking {
        val parent = """"parent":{"data_source_id":"$dsDashed"}"""
        for (p in listOf(""""担当":"山田"""", """"関連":"x"""", """"date:関連:start":"2026-10-23"""")) {
            val r = llm("notion-create-pages", """{"pages":[{"properties":{"名前":"t",$p}}],$parent}""")
            assertTrue(r.content, r.isError && r.content.startsWith(denied))
        }
        assertTrue(writes().isEmpty())
        val ok = llm("notion-create-pages", """{"pages":[{"properties":{"名前":"t","メモ":"m"}}],$parent}""")
        assertFalse(ok.content, ok.isError)
        assertEquals(1, writes().size)
    }

    // ---------------- known pages are bound to their database (fix round 1) ----------------

    private val dbB = "e".repeat(32)
    private val dsB = "f".repeat(32)

    /** A second database B with its own data source, answered by the fake. */
    private fun enableSecondDatabase() {
        world.override = { bare, args ->
            val id = args["id"]?.jsonPrimitive?.content
            when {
                bare != "notion-fetch" || id == null -> null
                NotionIds.normalize(id) == dbB && !id.startsWith("collection://") ->
                    ToolResult(NotionSchemaParserTest.DB_FETCH.replace(dsDashed, NotionIds.dashed(dsB)).replace(dbId, dbB), false)
                id.startsWith("collection://") && NotionIds.normalize(id) == dsB ->
                    ToolResult(FULL_SCHEMA.replace(dsDashed, NotionIds.dashed(dsB)), false)
                else -> null
            }
        }
    }

    private fun updateArgs(page: String) =
        """{"page_id":"$page","command":"insert_content","content":"追記","position":{"type":"end"}}"""

    @Test fun knownPageInCurrentDatabaseAllowedEvenIfParentUnresolvable() = runBlocking {
        val page = "9".repeat(32) // the fake cannot resolve its parent
        val s = chats.startSession(1, clock.instant())
        chats.setNotionPage(s.id, page, dbId)
        val r = llm("notion-update-page", updateArgs(page))
        assertFalse(r.content, r.isError)
        assertEquals(1, writes().size)
    }

    @Test fun knownPageDeniedAfterDatabaseSwitch() = runBlocking {
        enableSecondDatabase()
        val page = "9".repeat(32)
        val s = chats.startSession(1, clock.instant())
        chats.setNotionPage(s.id, page, dbId)
        assertFalse(llm("notion-update-page", updateArgs(page)).isError)
        configuredDb = NotionIds.dashed(dbB)
        access.invalidateCaches()
        assertTrue(llm("notion-update-page", updateArgs(page)).content.startsWith(denied))
        assertTrue(llm("notion-fetch", """{"id":"$page"}""").content.startsWith(denied))
        // also when the page's parent resolves (to the OLD database's data source)
        world.parents[page] = "collection://$dsDashed"
        assertTrue(llm("notion-update-page", updateArgs(page)).content.startsWith(denied))
        assertEquals(1, writes().size)
    }

    @Test fun knownPageMovedOutOfDatabaseDeniedAfterInvalidate() = runBlocking {
        val page = "9".repeat(32)
        val s = chats.startSession(1, clock.instant())
        chats.setNotionPage(s.id, page, dbId)
        world.parents[page] = "collection://$dsDashed"
        assertFalse(llm("notion-update-page", updateArgs(page)).isError)
        world.parents[page] = "https://www.notion.so/${"c".repeat(32)}" // moved to a private page
        access.invalidateCaches()
        assertTrue(llm("notion-update-page", updateArgs(page)).content.startsWith(denied))
        assertTrue(llm("notion-fetch", """{"id":"$page"}""").content.startsWith(denied))
    }

    @Test fun legacyRowWithoutDatabaseIsNotKnown() = runBlocking {
        val page = "9".repeat(32)
        val s = chats.startSession(1, clock.instant())
        chats.setNotionPage(s.id, page) // no database recorded
        assertFalse(chats.hasNotionPageIn(page, dbId))
        assertTrue(llm("notion-update-page", updateArgs(page)).content.startsWith(denied))
    }

    @Test fun hasNotionPageInRepository() = runBlocking {
        val page = "9".repeat(32)
        val s = chats.startSession(1, clock.instant())
        chats.setNotionPage(s.id, NotionIds.dashed(page), NotionIds.dashed(dbId))
        assertTrue(chats.hasNotionPageIn(page, dbId))
        assertTrue(chats.hasNotionPageIn(NotionIds.dashed(page), "https://www.notion.so/x-$dbId"))
        assertFalse(chats.hasNotionPageIn(page, dbB))
        assertFalse(chats.hasNotionPageIn("x", dbId))
        chats.deleteLocal(s.id)
        assertTrue(chats.hasNotionPageIn(page, dbId)) // soft-deleted sessions still count
        assertEquals(dbId, chats.notionDatabaseOf(page))
    }

    @Test fun writerRejectsOldDatabaseAfterSwitchWithoutTouchingCaches() = runBlocking {
        enableSecondDatabase()
        val page = "9".repeat(32)
        val s = chats.startSession(1, clock.instant())
        chats.setNotionPage(s.id, page, dbId)
        configuredDb = dbB
        access.invalidateCaches()
        val infoB = access.infoProvider.get(dbB)
        val fetchesBefore = world.host.calls.size

        for (call in listOf<suspend () -> Unit>(
            { access.writer.appendSummary(page, "x", clock.instant()) },
            { access.writer.createSessionPage(dbId, "t", "c", "l", clock.instant()) },
        )) {
            try {
                call()
                error("expected failure")
            } catch (e: NotionWriteException) {
                assertEquals(NotionWriteException.Kind.PERMANENT, e.kind)
                assertEquals("データベースが変更されました", e.message)
            }
        }
        assertEquals(fetchesBefore, world.host.calls.size) // nothing sent, nothing fetched
        assertEquals(infoB, access.infoProvider.get(dbB))
        assertEquals(fetchesBefore, world.host.calls.size) // current database still cached
    }

    @Test fun llmUpdateOfUnknownPageUsesParentLookup() = runBlocking {
        val inside = "a".repeat(32)
        val outside = "b".repeat(32)
        world.parents[inside] = "collection://$dsDashed"
        world.parents[outside] = "collection://${"c".repeat(32)}"
        val ok = llm("notion-update-page", """{"page_id":"$inside","command":"insert_content","content":"x","position":{"type":"end"}}""")
        assertFalse(ok.content, ok.isError)
        val no = llm("notion-update-page", """{"page_id":"$outside","command":"insert_content","content":"x","position":{"type":"end"}}""")
        assertTrue(no.content, no.content.startsWith(denied))
        val unknown = llm("notion-update-page", """{"page_id":"${"d".repeat(32)}","command":"insert_content","content":"x"}""")
        assertTrue(unknown.content, unknown.content.startsWith(denied))
        assertEquals(1, writes().size)
    }

    @Test fun unsetOrChangedDatabaseDeniesEverything() = runBlocking {
        configuredDb = null
        for ((tool, args) in listOf(
            "notion-search" to """{"query":"x"}""",
            "notion-fetch" to """{"id":"$dbId"}""",
            "notion-create-pages" to """{"pages":[{"properties":{"名前":"t"}}],"parent":{"database_id":"$dbId"}}""",
        )) {
            val r = llm(tool, args)
            assertTrue(r.content, r.content.startsWith(denied) && r.content.contains("設定されていません"))
        }
        assertTrue(world.host.calls.isEmpty())
        // the writer is refused by the policy as well (PERMANENT: not configured)
        try {
            access.writer.appendSummary("e".repeat(32), "x", clock.instant())
            error("expected failure")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.PERMANENT, e.kind)
        }
        configuredDb = dbId
        assertFalse(llm("notion-search", """{"query":"x"}""").content.startsWith(denied)) // reaches the hub again
        assertEquals("notion1__notion-search", world.host.calls.last().name)
    }

    @Test fun nonNotionToolsPassThrough() = runBlocking {
        access.llmToolHost.call("other__anything", "{}")
        assertEquals("other__anything", world.host.calls.single().name)
    }

    // ---------------- (7) isNotionMcpUrl ----------------

    @Test fun isNotionMcpUrlTable() {
        val table = mapOf(
            "https://mcp.notion.com/mcp" to true,
            "https://mcp.notion.com/sse" to true,
            "https://MCP.Notion.COM/mcp" to true,
            "https://mcp.notion.com" to true,
            "http://mcp.notion.com/mcp" to false,
            "https://mcp.notion.com.evil.com/mcp" to false,
            "https://evil.com/mcp.notion.com" to false,
            "https://user@mcp.notion.com/mcp" to false,
            "https://user:pw@mcp.notion.com/mcp" to false,
            "https://@mcp.notion.com/mcp" to false,
            "https://evil.com@mcp.notion.com/mcp" to false,
            "https://mcp.notion.com:8443/mcp" to false,
            "https://notion.com/mcp" to false,
            "https://xmcp.notion.com/mcp" to false,
            "https://mcp.notion.com\\@evil.com/" to false,
            "wss://mcp.notion.com/mcp" to false,
            "" to false,
            "mcp.notion.com" to false,
        )
        for ((url, expected) in table) assertEquals(url, expected, NotionAccess.isNotionMcpUrl(url))
    }

    // ---------------- (8) invalidateCaches ----------------

    @Test fun invalidateCachesForgetsResolvedParents() = runBlocking {
        val page = "a".repeat(32)
        world.parents[page] = "collection://$dsDashed"
        val args = """{"page_id":"$page","command":"insert_content","content":"x","position":{"type":"end"}}"""
        assertFalse(llm("notion-update-page", args).isError)
        world.parents[page] = "collection://${"c".repeat(32)}" // moved out of the database
        assertFalse(llm("notion-update-page", args).isError) // cached
        access.invalidateCaches()
        assertTrue(llm("notion-update-page", args).content.startsWith(denied))
    }

    @Test fun invalidateCachesRefetchesSchema() = runBlocking {
        val parent = """"parent":{"data_source_id":"$dsDashed"}"""
        val args = """{"pages":[{"properties":{"名前":"t","メモ":"m"}}],$parent}"""
        assertFalse(llm("notion-create-pages", args).isError)
        world.schemaOutput = world.schemaOutput.replace(""""メモ":{"type":"rich_text"}""", """"メモ":{"type":"relation"}""")
        assertFalse(llm("notion-create-pages", args).isError) // cached schema
        access.invalidateCaches()
        assertTrue(llm("notion-create-pages", args).content.startsWith(denied))
    }

    // ---------------- end to end with the recorder ----------------

    @Test fun recorderEndToEnd() = runBlocking {
        val llmClient = FakeLlmClient { _ -> flow { emit(LlmEvent.TextDelta("天気の相談\n明日は晴れ。")); emit(LlmEvent.Done("end_turn")) } }
        val recorder = MemoryRecorder(
            writer = access.writer,
            summarizer = Summarizer({ llmClient }, { "m" }),
            chats = chats,
            pending = room.pendingOpDao(),
            databaseId = { configuredDb },
            scheduler = FakeFlushScheduler(),
            clock = clock,
            zone = zone,
        )
        val s = chats.startSession(1, clock.instant())
        recorder.onTurnComplete(s, "Miku", "OpenAI gpt-5", "明日の天気は？", "晴れだよ", clock.instant())
        recorder.onTurnComplete(s, "Miku", "OpenAI gpt-5", "傘は？", "要らないよ", clock.instant().plusSeconds(60))

        val w = writes()
        assertEquals(listOf("notion-create-pages", "notion-update-page", "notion-update-page"), w.map { it.name.substringAfter("__") })
        val page = chats.get(s.id)!!.notionPageId!!
        assertTrue(w.drop(1).all { it.args.str("page_id").replace("-", "") == page })
        assertTrue(w[1].args.str("content").startsWith("- 2026-10-23 16:00  "))
        assertTrue(w[2].args.str("content").startsWith("- 2026-10-23 16:01  "))
        assertTrue(room.pendingOpDao().listAll().isEmpty())

        // Notion goes away transiently: a new session's ops stay queued, in order
        world.override = { bare, _ -> if (bare == "notion-fetch") null else ToolResult("ツールの実行に失敗しました", true) }
        val s2 = chats.startSession(1, clock.instant())
        recorder.onTurnComplete(s2, "Miku", "OpenAI gpt-5", "やあ", "こんにちは", clock.instant().plusSeconds(120))
        val queued = room.pendingOpDao().listAll()
        assertEquals(listOf(PendingKind.CREATE_PAGE, PendingKind.APPEND), queued.map { it.kind })
        assertEquals(FlushResult.RETRY, recorder.flush())
        assertEquals(2, room.pendingOpDao().listAll().size)

        world.override = { _, _ -> null }
        assertEquals(FlushResult.DONE, recorder.flush())
        assertTrue(room.pendingOpDao().listAll().isEmpty())
        assertTrue(chats.get(s2.id)!!.notionPageId != null)
        // pages created by the recorder are bound to the database they were created in
        assertTrue(chats.hasNotionPageIn(page, dbId))
    }

    // ---------------- C1: memory and backup databases never share a database or data-source id ----------------

    private val backupDb = "41f7c1f8f3548076828bcb80ba526920"
    private val backupDs = "41f7c1f8f3548057af6a000b6d16f4b3"

    /** A second database (the backup) with its own data source; data-source ids fetched bare answer as data sources. */
    private fun withBackupDatabase() {
        val fixture = javaClass.classLoader!!.getResource("notion-backup/fetch-database.json")!!.readText()
        world.override = { bare, args ->
            val n = if (bare == "notion-fetch") NotionIds.normalize(args["id"]!!.jsonPrimitive.content) else null
            when (n) {
                null -> null
                backupDb -> ToolResult(fixture, false)
                backupDs -> ToolResult(FULL_SCHEMA.replace(dsDashed, NotionIds.dashed(backupDs)), false)
                NotionSchemaParserTest.DS -> ToolResult(world.schemaOutput, false)
                else -> null
            }
        }
    }

    @Test fun databasesOverlap_distinctDatabasesDoNotOverlap() = runBlocking {
        withBackupDatabase()
        assertFalse(access.databasesOverlap(dbId, backupDb))
    }

    @Test fun databasesOverlap_backupIdThatIsTheMemoryDataSource() = runBlocking {
        withBackupDatabase()
        assertTrue(access.databasesOverlap(dbId, NotionSchemaParserTest.DS))
        assertTrue(access.databasesOverlap(dbId, "collection://$dsDashed"))
        assertTrue(access.databasesOverlap(dbId, dbId))
    }

    @Test fun databasesOverlap_memoryIdThatIsTheBackupDataSource() = runBlocking {
        withBackupDatabase()
        assertTrue(access.databasesOverlap(backupDs, backupDb))
    }

    @Test fun databasesOverlap_failsClosedWhenADatabaseCannotBeRead() = runBlocking {
        withBackupDatabase()
        val base = world.override
        world.override = { bare, args ->
            if (bare == "notion-fetch" && NotionIds.normalize(args["id"]!!.jsonPrimitive.content) == backupDb) ToolResult("MCPサーバーとの通信に失敗しました", true)
            else base(bare, args)
        }
        try {
            access.databasesOverlap(dbId, backupDb)
            org.junit.Assert.fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.TRANSIENT, e.kind)
        }
    }

    @Test fun databasesOverlapCached_usesOnlyWhatIsCached() = runBlocking {
        withBackupDatabase()
        assertTrue(access.databasesOverlapCached(dbId, dbId))
        assertFalse(access.databasesOverlapCached(dbId, NotionSchemaParserTest.DS)) // nothing known yet
        val before = world.host.calls.size
        assertTrue(access.databasesOverlap(dbId, NotionSchemaParserTest.DS)) // fetches both
        assertTrue(access.databasesOverlapCached(dbId, NotionSchemaParserTest.DS))
        assertTrue(access.databasesOverlapCached(NotionSchemaParserTest.DS, dbId))
        assertFalse(access.databasesOverlapCached(dbId, backupDb))
        val calls = world.host.calls.size
        access.databasesOverlapCached(dbId, backupDb)
        assertEquals(calls, world.host.calls.size) // never touches the network
        assertTrue(calls > before)
    }
}
