package uk.nordtek.characterchat

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.data.InMemorySecretStore
import uk.nordtek.characterchat.data.PendingOpEntity
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.llm.ToolDef
import uk.nordtek.characterchat.mcp.McpAuth
import uk.nordtek.characterchat.mcp.McpAuthProvider
import uk.nordtek.characterchat.mcp.McpClient
import uk.nordtek.characterchat.mcp.McpException
import uk.nordtek.characterchat.mcp.McpServer
import uk.nordtek.characterchat.mcp.McpToolInfo
import uk.nordtek.characterchat.mcp.McpToolListing
import uk.nordtek.characterchat.mcp.McpUnauthorizedException
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.mcp.ToolResult
import uk.nordtek.characterchat.memory.DatabaseInfoStore
import uk.nordtek.characterchat.memory.FakeFlushScheduler
import uk.nordtek.characterchat.memory.MemoryFlushHolder
import uk.nordtek.characterchat.memory.NotionAccess
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionWriteException
import uk.nordtek.characterchat.memory.backup.BackupListPage
import uk.nordtek.characterchat.memory.backup.BackupSessionSummary
import uk.nordtek.characterchat.memory.backup.RestoreCandidate
import uk.nordtek.characterchat.memory.backup.RestoreResult
import uk.nordtek.characterchat.memory.PendingKind
import uk.nordtek.characterchat.memory.backup.BackupWriter
import uk.nordtek.characterchat.memory.backup.FakeBackupWriter
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private object NoAuth : McpAuthProvider {
    override suspend fun authorizationHeader(server: McpServer): String? = null
    override suspend fun onUnauthorized(server: McpServer) = Unit
}

/** Stands in for a remote MCP server: lists [tools] and records every call that reaches it. */
private class FakeMcpClient(
    server: McpServer,
    private val tools: List<String>,
    private val calls: MutableList<String>,
    private val failure: Exception? = null,
    private val onList: () -> Unit = {},
    private val memoryGate: () -> CompletableDeferred<Unit>? = { null },
) : McpClient(server, OkHttpClient(), NoAuth) {
    override suspend fun listTools(): List<ToolDef> = tools.map { ToolDef(it, "d", """{"type":"object"}""") }
    override suspend fun listToolsOrThrow(): List<ToolDef> {
        onList()
        failure?.let { throw it }
        return listTools()
    }
    override suspend fun callTool(name: String, argsJson: String): ToolResult {
        calls += name
        memoryGate()?.await()
        return ToolResult("ok:$name", false)
    }
}

class SpyNotionAccess(
    rawHub: ToolHost, serverId: String, databaseId: () -> String?, chats: ChatRepository, info: DatabaseInfoStore, clock: Clock,
    backupDatabaseId: () -> String?, private val fakeBackup: BackupWriter? = null,
) : NotionAccess(rawHub, serverId, databaseId, chats, info, clock, backupDatabaseId = backupDatabaseId) {
    val backupDbId = backupDatabaseId
    override val backupWriter: BackupWriter get() = fakeBackup ?: super.backupWriter
    /** C1 test hooks: non-null replaces the real overlap answers. */
    @Volatile var overlapCached: Boolean? = null
    @Volatile var overlap: Boolean? = null
    override fun databasesOverlapCached(memoryId: String, backupId: String): Boolean = overlapCached ?: super.databasesOverlapCached(memoryId, backupId)
    override suspend fun databasesOverlap(memoryId: String, backupId: String): Boolean = overlap ?: super.databasesOverlap(memoryId, backupId)
    val invalidations = AtomicInteger()
    override fun invalidateCaches() {
        invalidations.incrementAndGet()
        super.invalidateCaches()
    }
}

/** Records what the app asked of the background check (the real one is WorkManager). */
private class FakePullScheduler : uk.nordtek.characterchat.memory.backup.PullScheduler {
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    override fun enable() { log += "enable" }
    override fun disable() { log += "disable" }
}

private class FakeProactiveScheduler : uk.nordtek.characterchat.chat.ProactiveScheduler {
    val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    override fun enable() { log += "enable" }
    override fun disable() { log += "disable" }
}

@RunWith(RobolectricTestRunner::class)
class AppContainerTest {
    private val notionTools = listOf(
        "notion-search", "notion-fetch", "notion-create-pages", "notion-update-page",
        "notion-delete-pages", "notion-move-pages", "notion-create-comment",
    )
    private val calls = ConcurrentHashMap<String, MutableList<String>>()
    private val accesses = Collections.synchronizedList(mutableListOf<SpyNotionAccess>())
    private val scheduler = FakeFlushScheduler()
    private val backupScheduler = FakeFlushScheduler()
    private val backupWriter = FakeBackupWriter()
    private val pullScheduler = FakePullScheduler()
    private val proactiveScheduler = FakeProactiveScheduler()
    private val foreground = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val listCalls = java.util.concurrent.atomic.AtomicInteger()
    private val memoryGate = java.util.concurrent.atomic.AtomicReference<CompletableDeferred<Unit>?>(null)
    private var oauthGate: CompletableDeferred<String>? = null
    private val listFailures = ConcurrentHashMap<String, Exception>()
    /** Server ids in the order their tool lists were requested. */
    private val listed = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private lateinit var dsScope: CoroutineScope
    private lateinit var dsFile: File
    private lateinit var c: AppContainer

    private fun callsTo(id: String) = calls.getOrPut(id) { Collections.synchronizedList(mutableListOf()) }

    @Before
    fun setUp() {
        MemoryFlushHolder.runner = null
        uk.nordtek.characterchat.memory.backup.BackupFlushHolder.runner = null
        dsScope = CoroutineScope(Dispatchers.IO + Job())
        dsFile = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        val ds = PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = dsScope, produceFile = { dsFile })
        c = AppContainer(
            context = ApplicationProvider.getApplicationContext<Context>(),
            secretStoreFactory = { InMemorySecretStore() },
            clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
            inMemoryDatabase = true,
            settingsFactory = { SettingsStore(ds) },
            flushSchedulerFactory = { scheduler },
            mcpClientFactory = { s ->
                val tools = if (NotionAccess.isNotionMcpUrl(s.url) || "notion" in s.url) notionTools else listOf("echo")
                FakeMcpClient(s, tools, callsTo(s.id), listFailures[s.id], { listed += s.id }) { if (s.id == "notion") memoryGate.get() else null }
            },
            notionAccessFactory = { raw, id, db, backupDb, chats, info, clock ->
                SpyNotionAccess(raw, id, db, chats, info, clock, backupDb, backupWriter).also { accesses += it }
            },
            backupSchedulerFactory = { backupScheduler },
            pullSchedulerFactory = { pullScheduler },
            proactiveSchedulerFactory = { proactiveScheduler },
            foregroundFlow = foreground,
            oauthCompleter = { _ -> oauthGate?.await() ?: "notion" },
        )
    }

    @After
    fun tearDown() {
        c.close()
        dsScope.cancel()
        dsFile.delete()
        MemoryFlushHolder.runner = null
        uk.nordtek.characterchat.chat.ProactiveHolder.runner = null
    }

    private fun server(id: String, url: String, enabled: Boolean = true) =
        McpServer(id, id, url, McpAuth.NONE, null, enabled, emptySet())

    private suspend fun save(vararg servers: McpServer) = servers.forEach { c.mcpServers.save(it, null) }

    private suspend fun names(): Set<String> = c.llmToolHost.listTools().map { it.name }.toSet()

    private suspend fun eventually(timeoutMs: Long = 5_000, check: suspend () -> Boolean) {
        withTimeout(timeoutMs) { while (!check()) delay(10) }
    }

    private val allowedNotion = setOf("notion-search", "notion-fetch")

    // (a) one Notion server + one other server

    @Test
    fun notionServerIsPolicyWrappedAndOtherServersPassThrough() = runBlocking {
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp"), server("other", "https://example.com/mcp"))

        assertEquals(setOf("other__echo") + allowedNotion.map { "notion__$it" }, names())

        val denied = c.llmToolHost.call("notion__notion-delete-pages", "{}")
        assertTrue(denied.isError)
        val deniedUpper = c.llmToolHost.call("NOTION__notion-delete-pages", "{}")
        assertTrue(deniedUpper.isError)
        assertTrue("hidden Notion tool reached the server: ${callsTo("notion")}", callsTo("notion").isEmpty())

        assertEquals(ToolResult("ok:echo", false), c.llmToolHost.call("other__echo", "{}"))
        assertEquals(listOf("echo"), callsTo("other").toList())
    }

    @Test
    fun chatDepsUseTheWrappedHost() {
        assertSame(c.llmToolHost, c.chatDeps().tools)
    }

    // (b) duplicates and look-alikes

    @Test
    fun onlyTheLowestIdNotionServerIsReachable() = runBlocking {
        c.start()
        save(
            server("b-notion", "https://mcp.notion.com/mcp"),
            server("a-notion", "https://mcp.notion.com/mcp"),
            server("evil", "https://notion.evil.com/mcp"),
            server("port", "https://mcp.notion.com:8443/mcp"),
            server("other", "https://example.com/mcp"),
        )

        assertEquals(setOf("other__echo") + allowedNotion.map { "a-notion__$it" }, names())

        assertTrue(c.llmToolHost.call("b-notion__notion-search", "{}").isError)
        assertTrue(c.llmToolHost.call("evil__notion-search", "{}").isError)
        assertTrue(c.llmToolHost.call("evil__notion-delete-pages", "{}").isError)
        assertTrue(c.llmToolHost.call("port__notion-search", "{}").isError)
        assertTrue(callsTo("b-notion").isEmpty())
        assertTrue(callsTo("evil").isEmpty())
        assertTrue(callsTo("port").isEmpty())
        eventually { c.notionServerId.value == "a-notion" }
    }

    @Test
    fun notionLikeServerIsExcludedEvenWithoutARealNotionServer() = runBlocking {
        c.start()
        save(server("evil", "https://Notion.Evil.com/mcp"), server("other", "https://example.com/mcp"))
        assertEquals(setOf("other__echo"), names())
        assertTrue(c.llmToolHost.call("evil__notion-delete-pages", "{}").isError)
        assertTrue(callsTo("evil").isEmpty())
    }

    @Test
    fun notionLikeRuleMatchesHostsOnly() {
        assertTrue(AppContainer.isNotionLike("https://mcp.notion.com/mcp"))
        assertTrue(AppContainer.isNotionLike("https://notion.so/x"))
        assertTrue(AppContainer.isNotionLike("https://api.NOTION.example/x"))
        assertTrue(AppContainer.isNotionLike("https://user@notion.evil.com/x"))
        assertTrue(AppContainer.isNotionLike("not a url but notion"))
        assertFalse(AppContainer.isNotionLike("https://example.com/notion-notes"))
        assertFalse(AppContainer.isNotionLike("https://example.com/mcp"))
    }

    // (c) no Notion server

    @Test
    fun withoutNotionServerTheHubIsPlain() = runBlocking {
        c.start()
        save(server("other", "https://example.com/mcp"), server("two", "https://two.example/mcp"))
        assertEquals(setOf("other__echo", "two__echo"), names())
        assertEquals(ToolResult("ok:echo", false), c.llmToolHost.call("two__echo", "{}"))
        assertNull(c.currentNotionAccess())
        assertNull(c.memoryDatabaseId())
    }

    // (d) runtime changes

    @Test
    fun serverListChangesSwitchTheDelegate() = runBlocking {
        c.start()
        save(server("other", "https://example.com/mcp"))
        assertEquals(setOf("other__echo"), names())

        save(server("notion", "https://mcp.notion.com/mcp"))
        assertEquals(setOf("other__echo") + allowedNotion.map { "notion__$it" }, names())

        save(server("a-first", "https://mcp.notion.com/mcp"))
        assertEquals(setOf("other__echo") + allowedNotion.map { "a-first__$it" }, names())
        assertTrue(c.llmToolHost.call("notion__notion-search", "{}").isError)
        assertTrue(callsTo("notion").isEmpty())

        c.mcpServers.setEnabled("a-first", false)
        assertEquals(setOf("other__echo") + allowedNotion.map { "notion__$it" }, names())

        c.mcpServers.setEnabled("notion", false)
        assertEquals(setOf("other__echo"), names())
        assertNull(c.currentNotionAccess())
    }

    // (e) flush runner and start-up scheduling

    @Test
    fun startInstallsFlushRunnerAndSchedulesPendingOps() = runBlocking {
        c.pendingOps.insert(PendingOpEntity(sessionId = 1, kind = PendingKind.APPEND, payloadJson = "{}", createdAt = 0))
        assertNull(MemoryFlushHolder.runner)
        c.start()
        assertNotNull(MemoryFlushHolder.runner)
        c.startupWork!!.join()
        assertEquals(1, scheduler.count)
    }

    @Test
    fun startDoesNotScheduleWithEmptyQueue() = runBlocking {
        c.start()
        c.startupWork!!.join()
        assertEquals(0, scheduler.count)
    }

    // (f) memory database id

    @Test
    fun memoryDatabaseIdIsNullUnlessNotionServerConfigured() = runBlocking {
        c.start()
        c.settings.setNotionDatabaseId("0123456789abcdef0123456789abcdef")
        delay(100)
        assertNull(c.memoryDatabaseId())
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { c.memoryDatabaseId() == "0123456789abcdef0123456789abcdef" }
        c.mcpServers.setEnabled("notion", false)
        eventually { c.memoryDatabaseId() == null }
    }

    @Test
    fun writerWithoutNotionIsTransient() = runBlocking {
        c.start()
        try {
            c.notionWriter.appendSummary("0123456789abcdef0123456789abcdef", "x", Instant.EPOCH)
            fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.TRANSIENT, e.kind)
            assertEquals("Notionが未接続です", e.message)
        }
    }

    // (f2) backup wiring

    private val dbMemory = "0123456789abcdef0123456789abcdef"
    private val dbBackup = "fedcba9876543210fedcba9876543210"

    @Test
    fun backupConfigIsOffUnlessNotionServerConfigured_andNeverSharesTheMemoryDatabase() = runBlocking {
        c.start()
        c.settings.setBackupEnabled(true)
        c.settings.setBackupDatabaseId(dbBackup)
        delay(100)
        assertFalse(c.backupConfig.enabled())
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { c.backupConfig.enabled() }
        assertEquals(dbBackup, c.backupConfig.databaseId())
        c.settings.setNotionDatabaseId(dbBackup) // memory database == backup database
        eventually { c.backupConfig.databaseId() == null }
        c.settings.setNotionDatabaseId(dbMemory)
        c.settings.setBackupNotBefore(77L)
        eventually { c.backupConfig.databaseId() == dbBackup && c.backupConfig.notBefore() == 77L }
        c.settings.setBackupEnabled(false)
        eventually { !c.backupConfig.enabled() }
    }

    @Test
    fun backupConfigRefusesADatabaseThatSharesADataSourceWithTheMemoryDatabase() = runBlocking {
        connectedBackup()
        val access = c.notionAccess.value as SpyNotionAccess
        access.overlapCached = true // e.g. the backup id is the memory database's data source (C1)
        assertNull(c.backupConfig.databaseId())
        access.overlapCached = false
        assertEquals(dbBackup, c.backupConfig.databaseId())
    }

    @Test
    fun settingsPortsAskTheNotionAccessForTheOverlap_andFailClosedWithoutNotion() = runBlocking {
        c.start()
        try {
            c.backupSettingsPort().sharesDataWithMemory(dbBackup, dbMemory)
            fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.TRANSIENT, e.kind)
        }
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { c.currentNotionAccess() != null }
        val access = c.currentNotionAccess() as SpyNotionAccess
        access.overlap = true
        assertTrue(c.backupSettingsPort().sharesDataWithMemory(dbBackup, dbMemory))
        assertTrue(c.notionSettingsPort().sharesDataWithBackup(dbMemory, dbBackup))
        access.overlap = false
        assertFalse(c.notionSettingsPort().sharesDataWithBackup(dbMemory, dbBackup))
    }

    @Test
    fun backupPendingCountCountsSyncedSessionsAgainAfterADatabaseSwitch() = runBlocking {
        c.start()
        c.settings.setBackupNotBefore(0L)
        c.settings.setBackupDatabaseId(dbBackup)
        val s = c.chats.startSession(1, Instant.EPOCH)
        c.chats.append(s.id, "user", "q", null, Instant.EPOCH)
        c.database.backupStateDao().upsert(uk.nordtek.characterchat.data.BackupStateEntity(s.id, "p", dbBackup, writtenSeq = 0))
        val pending = c.backupSettingsPort().pendingCount
        eventually { pending.first() == 0 }
        c.settings.setBackupDatabaseId(NotionIds.dashed("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")) // any spelling of a new database
        eventually { pending.first() == 1 }
        c.settings.setBackupDatabaseId(NotionIds.dashed(dbBackup)) // the same database in another spelling
        eventually { pending.first() == 0 }
    }

    @Test
    fun backupDatabaseIdReachesTheNotionAccess() = runBlocking {
        c.start()
        c.settings.setBackupDatabaseId(dbBackup)
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { accesses.isNotEmpty() && accesses.last().backupDbId() == dbBackup }
    }

    @Test
    fun backupWriterWithoutNotionIsTransient() = runBlocking {
        c.start()
        try {
            c.backupWriter.appendTranscript(dbBackup, dbMemory, "x", 1, Instant.EPOCH)
            fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.TRANSIENT, e.kind)
            assertEquals("Notionが未接続です", e.message)
        }
    }

    @Test
    fun startRequestsASyncWhenBackupIsEnabled_andWhenItIsSwitchedOn() = runBlocking {
        c.start()
        delay(200)
        assertEquals(0, backupScheduler.count)
        c.settings.setBackupEnabled(true)
        eventually { backupScheduler.count == 1 }
    }

    @Test
    fun startRequestsASyncWhenBackupWasAlreadyEnabled() = runBlocking {
        c.settings.setBackupEnabled(true)
        c.start()
        eventually { backupScheduler.count == 1 }
        assertNotNull(uk.nordtek.characterchat.memory.backup.BackupFlushHolder.runner)
    }

    private suspend fun connectedBackup() {
        backupWriter.listing = { listCalls.incrementAndGet(); BackupListPage(emptyList(), null) } // auto import is on by default: the catch-up lists the (empty) database
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp"))
        c.settings.setNotionDatabaseId(dbMemory)
        c.settings.setBackupDatabaseId(dbBackup)
        c.settings.setBackupEnabled(true)
        eventually { c.backupConfig.enabled() && c.backupConfig.databaseId() == dbBackup }
        eventually { backupScheduler.count == 1 } // the "switched on" request
    }

    private suspend fun oneTurn(): Unit {
        val s = c.chats.startSession(1, Instant.EPOCH)
        c.chats.append(s.id, "user", "q", null, Instant.EPOCH)
        c.chatDeps().recorder.onTurnComplete(s, "Miku", "X:y", "q", "a", Instant.EPOCH)
    }

    @Test
    fun backup_transientFailureOnTheTurnPathRearmsTheWorker_andDoneDoesNot() = runBlocking {
        connectedBackup()
        backupWriter.script = { throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "offline") }
        oneTurn()
        eventually { backupScheduler.count == 2 }
        backupWriter.script = {}
        oneTurn()
        eventually { backupWriter.done.any { it is FakeBackupWriter.Call.Append } }
        delay(300)
        assertEquals(2, backupScheduler.count)
    }

    @Test
    fun proactiveScheduler_followsTheSetting() = runBlocking {
        c.start()
        eventually { proactiveScheduler.log == listOf("disable") }
        c.settings.setProactiveEnabled(true)
        eventually { proactiveScheduler.log == listOf("disable", "enable") }
        c.settings.setProactiveEnabled(false)
        eventually { proactiveScheduler.log == listOf("disable", "enable", "disable") }
    }

    @Test
    fun pullScheduler_followsBackupAndAutoImport_andStaysQuietUntilTheSettingsAreKnown() = runBlocking {
        assertEquals(emptyList<String>(), pullScheduler.log) // nothing before start
        c.start()
        eventually { pullScheduler.log == listOf("disable") } // loaded: backup is off
        connectedBackup()
        eventually { pullScheduler.log == listOf("disable", "enable") }
        c.settings.setBackupPullEnabled(false)
        eventually { pullScheduler.log == listOf("disable", "enable", "disable") }
        c.settings.setBackupPullEnabled(true)
        eventually { pullScheduler.log == listOf("disable", "enable", "disable", "enable") }
        c.settings.setBackupEnabled(false)
        eventually { pullScheduler.log.last() == "disable" && pullScheduler.log.size == 5 }
    }

    @Test
    fun poller_checksTheBackupOnlyInTheForeground_withBackupAndAutoImportOn() = runBlocking {
        connectedBackup()
        delay(400)
        assertEquals(0, listCalls.get()) // not in the foreground
        foreground.value = true
        eventually { listCalls.get() >= 1 } // right away
        foreground.value = false
        delay(200)
        val n = listCalls.get()
        c.settings.setBackupPullEnabled(false)
        foreground.value = true
        delay(500)
        assertEquals(n, listCalls.get()) // auto import is off: no checking
    }

    @Test
    fun pullOff_writesAreStillSentWithoutAnyListing() = runBlocking {
        c.settings.setBackupPullEnabled(false)
        connectedBackup()
        eventually { !c.backupConfig.pullEnabled() }
        oneTurn()
        eventually { backupWriter.done.any { it is FakeBackupWriter.Call.Append } }
        assertEquals(0, listCalls.get())
    }

    @Test
    fun backupSettingsFailClosedWhenTheirStreamsBreak_andNotBeforeStartsClosed() = runBlocking {
        c.close()
        val enabledKey = androidx.datastore.preferences.core.booleanPreferencesKey("backup.enabled")
        val notBeforeKey = androidx.datastore.preferences.core.longPreferencesKey("backup.notBefore")
        val broken = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow {
                emit(androidx.datastore.preferences.core.mutablePreferencesOf(enabledKey to true, notBeforeKey to 0L))
                delay(20)
                throw IllegalStateException("datastore broke")
            }
            override suspend fun updateData(
                transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ) = error("read only")
        }
        c = AppContainer(
            context = ApplicationProvider.getApplicationContext<Context>(),
            secretStoreFactory = { InMemorySecretStore() },
            inMemoryDatabase = true,
            settingsFactory = { SettingsStore(broken) },
            flushSchedulerFactory = { scheduler },
            backupSchedulerFactory = { backupScheduler },
            dbIdRetryDelayMs = 10,
        )
        assertEquals(Long.MAX_VALUE, c.backupConfig.notBefore()) // nothing eligible before the settings are known
        c.start()
        delay(1000) // all retries used up
        assertFalse(c.backupConfig.enabled())
        assertEquals(Long.MAX_VALUE, c.backupConfig.notBefore())
        assertTrue(backupWriter.attempts.isEmpty())
    }

    @Test
    fun appContainer_turnCompletionTriggersBackupSyncIndependentlyOfMemoryRecorder() = runBlocking {
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp"))
        c.settings.setNotionDatabaseId(dbMemory)
        c.settings.setBackupDatabaseId(dbBackup)
        c.settings.setBackupEnabled(true)
        eventually { c.backupConfig.enabled() && c.backupConfig.databaseId() == dbBackup && c.memoryDatabaseId() == dbMemory }
        val s = c.chats.startSession(1, Instant.EPOCH)
        c.chats.append(s.id, "user", "こんにちは", null, Instant.EPOCH)
        c.chats.append(s.id, "assistant", "やあ", null, Instant.EPOCH, llmLabel = "X:y")
        memoryGate.set(CompletableDeferred()) // the memory side hangs inside its Notion call
        val turn = launch(Dispatchers.Default) { c.chatDeps().recorder.onTurnComplete(s, "Miku", "X:y", "こんにちは", "やあ", Instant.EPOCH) }
        try {
            eventually { backupWriter.done.any { it is FakeBackupWriter.Call.Append } }
            eventually { callsTo("notion").isNotEmpty() } // the memory side is now inside its (held) Notion call
            assertTrue(turn.isActive) // memory is still stuck while the backup is already written
        } finally {
            memoryGate.get()!!.complete(Unit)
            turn.cancel()
        }
    }

    // (g) cache invalidation

    @Test
    fun cachesInvalidatedOnDatabaseChangeAndAuthChange() = runBlocking {
        c.start()
        c.settings.setNotionDatabaseId("0123456789abcdef0123456789abcdef")
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { c.notionAccess.value != null }
        val spy = accesses.single()
        delay(100)
        val before = spy.invalidations.get()

        c.settings.setNotionDatabaseId("fedcba9876543210fedcba9876543210")
        eventually { spy.invalidations.get() == before + 1 }

        c.onNotionAuthChanged()
        assertEquals(before + 2, spy.invalidations.get())
    }

    @Test
    fun replacedNotionAccessIsInvalidated() = runBlocking {
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { c.notionAccess.value != null }
        val first = accesses.single()
        save(server("a-first", "https://mcp.notion.com/mcp"))
        eventually { accesses.size == 2 && c.notionAccess.value === accesses[1] }
        assertTrue(first.invalidations.get() >= 1)
    }

    // (h) OAuth completion survives the caller's scope

    @Test
    fun oauthCompletionRunsInAppScope() = runBlocking {
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp"))
        eventually { c.notionAccess.value != null }
        val spy = accesses.single()
        val before = spy.invalidations.get()
        val gate = CompletableDeferred<String>().also { oauthGate = it }
        val lifecycle = CoroutineScope(Dispatchers.Default + Job())
        val started = CompletableDeferred<Deferred<String>>()
        lifecycle.launch {
            val d = c.completeOAuth(Uri.parse("uk.nordtek.characterchat://oauth?code=x&state=y"))
            started.complete(d)
            d.await()
        }
        val d = started.await()
        lifecycle.cancel() // e.g. the Activity is destroyed by a rotation mid-exchange
        gate.complete("notion")
        assertEquals("ログインしました", d.await())
        assertEquals(before + 1, spy.invalidations.get())
    }

    @Test
    fun oauthFailureShowsFixedMessage() = runBlocking {
        oauthGate = CompletableDeferred<String>().also { it.completeExceptionally(IllegalStateException("sk-secret")) }
        assertEquals("ログインに失敗しました", c.completeOAuth(Uri.parse("uk.nordtek.characterchat://oauth?code=x")).await())
    }

    // (i) shared HTTP client

    @Test
    fun sharedHttpClientHasNoInterceptors() {
        assertTrue(c.http.interceptors.isEmpty())
        assertTrue(c.http.networkInterceptors.isEmpty())
        assertEquals(60_000, c.http.readTimeoutMillis)
        assertEquals(0, c.http.callTimeoutMillis)
    }

    @Test
    fun httpClientsNeverFollowRedirectsAndLlmHasALongerReadTimeout() {
        for (h in listOf(c.http, c.llmHttp)) {
            assertFalse(h.followRedirects); assertFalse(h.followSslRedirects)
            assertTrue(h.interceptors.isEmpty()); assertTrue(h.networkInterceptors.isEmpty())
        }
        assertEquals(60_000, c.http.readTimeoutMillis)
        assertEquals(180_000, c.llmHttp.readTimeoutMillis)
    }

    @Test
    fun authRouterPicksProviderByAuthType() = runBlocking {
        val bearer = McpServer("b", "b", "https://example.com", McpAuth.BEARER, null, true, emptySet())
        c.mcpServers.save(bearer, "tok")
        assertEquals("Bearer tok", c.mcpAuth.authorizationHeader(bearer))
        assertNull(c.mcpAuth.authorizationHeader(bearer.copy(auth = McpAuth.NONE)))
        assertNull(c.mcpAuth.authorizationHeader(bearer.copy(auth = McpAuth.OAUTH))) // not logged in
    }

    // ---- login routing through the container (no screen touches McpOAuth directly) ---------------------------

    @Test
    fun logoutThroughContainerInvalidatesNotionCaches() = runBlocking {
        c.start()
        val notion = server("notion", "https://mcp.notion.com/mcp").copy(auth = McpAuth.OAUTH)
        save(notion)
        eventually { c.notionAccess.value != null }
        val spy = accesses.single()
        val before = spy.invalidations.get()
        assertFalse(c.isMcpLoggedIn(notion))
        c.logoutMcp("notion")
        assertEquals(before + 1, spy.invalidations.get())
    }

    @Test
    fun savingServerThroughContainerReportsClearedLoginAndInvalidates() = runBlocking {
        c.start()
        val notion = server("notion", "https://mcp.notion.com/mcp").copy(auth = McpAuth.OAUTH)
        assertFalse(c.saveMcpServer(notion, null).credentialsCleared)
        eventually { c.notionAccess.value != null }
        uk.nordtek.characterchat.mcp.TokenStore(c.secrets).save(
            "notion", "https://mcp.notion.com:443",
            uk.nordtek.characterchat.mcp.OAuthTokens("at", "rt", Instant.parse("2030-01-01T00:00:00Z")),
        )
        val spy = accesses.single()
        val before = spy.invalidations.get()
        val r = c.saveMcpServer(notion.copy(auth = McpAuth.BEARER), "tok")
        assertTrue(r.credentialsCleared)
        assertTrue(spy.invalidations.get() > before)
    }

    // ---- Task 19A: settings support ---------------------------------------------------------------------------

    @Test
    fun retryFailedNotionRecordsResetsFailedOpsAndSchedulesAFlush() = runBlocking {
        c.start()
        c.startupWork!!.join()
        val id = c.pendingOps.insert(PendingOpEntity(sessionId = 1, kind = PendingKind.APPEND, payloadJson = "{}", createdAt = 0,
            attempts = 3, status = uk.nordtek.characterchat.memory.PendingStatus.FAILED, lastError = "x"))
        assertEquals(1, c.notionFailedCount.first())
        val before = scheduler.count
        assertEquals(1, c.retryFailedNotionRecords())
        assertEquals(before + 1, scheduler.count)
        assertEquals(0, c.notionFailedCount.first())
        assertEquals(1, c.notionPendingCount.first())
        val op = c.pendingOps.listAll().single { it.id == id }
        assertEquals(0, op.attempts)
        assertNull(op.lastError)
    }

    @Test
    fun retryFailedWithNothingFailedStillWakesTheFlush() = runBlocking {
        c.start()
        c.startupWork!!.join()
        val before = scheduler.count
        assertEquals(0, c.retryFailedNotionRecords())
        assertEquals(before + 1, scheduler.count)
    }

    @Test
    fun setNotionDatabaseReturnsOnlyOnceTheContainerUsesTheNewId() = runBlocking {
        c.start()
        c.observeMcpServers().first() // the server collector has opened the database (closing mid-open deadlocks Room)
        c.setNotionDatabase("0123456789abcdef0123456789abcdef")
        assertEquals("0123456789abcdef0123456789abcdef", c.notionDatabaseId.value)
        c.setNotionDatabase(null)
        assertNull(c.notionDatabaseId.value)
    }

    @Test
    fun observedServerListFollowsSaves() = runBlocking {
        c.start()
        assertEquals(emptyList<McpServer>(), c.observeMcpServers().first())
        c.saveMcpServer(server("notion", "https://mcp.notion.com/mcp"), null)
        assertEquals(listOf("notion"), c.observeMcpServers().first().map { it.id })
    }

    @Test
    fun llmChoicesComeFromKeysAndRememberedModels() = runBlocking {
        c.start()
        c.observeMcpServers().first() // see above: do not tear down while the database is still opening
        assertEquals(emptyList<uk.nordtek.characterchat.data.LlmSelection>(), c.llmChoices.first())
        c.llmSettings.saveKey(uk.nordtek.characterchat.data.Provider.GEMINI, "AIzaabcdefgh")
        c.settings.setLlmSelection(uk.nordtek.characterchat.data.LlmSelection(uk.nordtek.characterchat.data.Provider.GEMINI, "gemini-x"))
        assertEquals(
            listOf(uk.nordtek.characterchat.data.LlmSelection(uk.nordtek.characterchat.data.Provider.GEMINI, "gemini-x")),
            c.llmChoices.first(),
        )
    }

    // ---- R20: the database id fails closed when its settings stream breaks ---------------------------------

    @Test
    fun databaseIdCollectorFailsClosedAndRetriesBoundedly() = runBlocking {
        c.close()
        val subscriptions = AtomicInteger()
        val key = androidx.datastore.preferences.core.stringPreferencesKey("notion.databaseId")
        val broken = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow {
                subscriptions.incrementAndGet()
                emit(androidx.datastore.preferences.core.mutablePreferencesOf(key to "0123456789abcdef0123456789abcdef"))
                delay(20)
                throw IllegalStateException("datastore broke")
            }
            override suspend fun updateData(
                transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ) = error("read only")
        }
        c = AppContainer(
            context = ApplicationProvider.getApplicationContext<Context>(),
            secretStoreFactory = { InMemorySecretStore() },
            inMemoryDatabase = true,
            settingsFactory = { SettingsStore(broken) },
            flushSchedulerFactory = { scheduler },
            dbIdRetryDelayMs = 10,
        )
        c.start()
        // same DataStore: the LLM-selection collector (1), the proactive-chat switch (1), the database id (1 + retries) and the four backup settings (1 + retries each)
        val expected = 2 + 5 * (1 + AppContainer.DB_ID_MAX_RETRIES)
        eventually { subscriptions.get() == expected && c.notionDatabaseId.value == null }
        delay(200)
        assertEquals(expected, subscriptions.get())
        assertNull(c.notionDatabaseId.value)
    }

    // ---- MCP settings screen operations (Task 19B) ----

    @Test
    fun isExcludedFromLlmMirrorsTheActualRouting() = runBlocking {
        c.start()
        val servers = listOf(
            server("notion", "https://mcp.notion.com/mcp"),
            server("evil", "https://notion.evil.com/mcp"),
            server("so", "https://www.notion.so/x"),
            server("port", "https://mcp.notion.com:8443/mcp"),
            server("plain", "https://example.com/mcp"),
            server("pathonly", "https://example.com/notion-notes"),
        )
        save(*servers.toTypedArray())
        val reachable = names().map { it.substringBefore("__") }.toSet()
        for (s in servers) {
            assertEquals("server ${s.id}", s.id !in reachable, c.isExcludedFromLlm(s))
        }
        assertEquals(setOf("notion", "plain", "pathonly"), reachable)
    }

    @Test
    fun listMcpToolsLoadsFailSoftAndNeverLeaksExceptionText() = runBlocking {
        val ok = server("ok", "https://example.com/mcp")
        assertEquals(McpToolListing.Loaded(listOf(McpToolInfo("echo", "d"))), c.listMcpTools(ok))

        listFailures["bad"] = IllegalStateException("secret-token-123 in message")
        val bad = c.listMcpTools(server("bad", "https://bad.example.com/mcp"))
        assertEquals(McpToolListing.Failed(McpToolListing.Kind.FAILED), bad)
        assertFalse(bad.toString().contains("secret"))

        listFailures["auth"] = McpUnauthorizedException()
        assertEquals(McpToolListing.Failed(McpToolListing.Kind.UNAUTHORIZED), c.listMcpTools(server("auth", "https://auth.example.com/mcp")))
        listFailures["mcp"] = McpException("HTTP 500 body")
        assertEquals(McpToolListing.Failed(McpToolListing.Kind.FAILED), c.listMcpTools(server("mcp", "https://m.example.com/mcp")))
    }

    @Test
    fun notionToolListIsFixedAndTheServerIsNotContacted() = runBlocking {
        val n = server("notion", "https://mcp.notion.com/mcp")
        val listing = c.listMcpTools(n) as McpToolListing.Fixed
        assertEquals(allowedNotion, listing.toolNames.toSet())
        assertEquals(2, listing.toolNames.size)
        assertTrue(callsTo("notion").isEmpty())
        assertTrue(listed.isEmpty())
    }

    @Test
    fun notionLoginIsRequiredOnlyWhenNotionIsInUseAndLoggedOut() = runBlocking {
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp").copy(auth = McpAuth.OAUTH))
        assertFalse(c.notionLoginRequired.first()) // neither memory nor backup is set up
        c.settings.setBackupEnabled(true)
        assertTrue(c.notionLoginRequired.first())
        c.setMcpServerEnabled("notion", false)
        assertFalse(c.notionLoginRequired.first())
    }

    @Test
    fun toolAndServerTogglesChangeWhatTheLlmSees() = runBlocking {
        c.start()
        save(server("other", "https://example.com/mcp"))
        assertEquals(setOf("other__echo"), names())
        c.setMcpToolEnabled("other", "echo", false)
        assertEquals(emptySet<String>(), names())
        assertEquals(setOf("echo"), c.observeMcpServers().first().single().disabledTools)
        c.setMcpToolEnabled("other", "echo", true)
        assertEquals(setOf("other__echo"), names())
        c.setMcpServerEnabled("other", false)
        assertEquals(emptySet<String>(), names())
        c.setMcpServerEnabled("other", true)
        assertEquals(setOf("other__echo"), names())
    }

    @Test
    fun notionToolTogglesAreIgnored() = runBlocking {
        c.start()
        save(server("notion", "https://mcp.notion.com/mcp"))
        c.setMcpToolEnabled("notion", "notion-search", false)
        assertEquals(emptySet<String>(), c.observeMcpServers().first().single().disabledTools)
        assertEquals(allowedNotion.map { "notion__$it" }.toSet(), names())
    }

    @Test
    fun bearerTokenPresenceFollowsTheOrigin() = runBlocking {
        val s = McpServer("b", "B", "https://a.example.com/mcp", McpAuth.BEARER, null, true, emptySet())
        assertFalse(c.hasMcpBearerToken(s))
        c.saveMcpServer(s, "tok-123")
        assertTrue(c.hasMcpBearerToken(s))
        assertTrue(c.hasMcpBearerToken(s.copy(url = "https://a.example.com/other/path")))
        assertFalse(c.hasMcpBearerToken(s.copy(url = "https://evil.example.net/mcp")))
        assertFalse(c.hasMcpBearerToken(s.copy(auth = McpAuth.NONE)))
        val moved = s.copy(url = "https://evil.example.net/mcp")
        assertTrue(c.saveMcpServer(moved, null).credentialsCleared)
        assertFalse(c.hasMcpBearerToken(moved))
    }

    @Test
    fun mcpSettingsPortDelegatesToTheContainerOperations() = runBlocking {
        val port = c.mcpSettingsPort()
        val s = server("p", "https://example.com/mcp")
        assertFalse(port.save(s, null).credentialsCleared)
        assertEquals(listOf("p"), port.servers.first().map { it.id })
        port.setEnabled("p", false)
        assertFalse(port.servers.first().single().enabled)
        port.delete("p")
        assertTrue(port.servers.first().isEmpty())
        assertTrue(port.isExcludedFromLlm(server("x", "https://notion.evil.com/mcp")))
    }

    @Test
    fun backupSettingsPort_storesTheId_enableSetsNotBeforeZeroOrNow_offChangesNothingElse_retryRequestsSync() = runBlocking {
        val port = c.backupSettingsPort()
        port.setDatabaseId(dbBackup)
        assertEquals(dbBackup, port.databaseId.first())
        port.setEnabled(true, includePast = false)
        assertTrue(port.enabled.first())
        assertEquals(Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC).millis(), c.settings.backupNotBefore.first())
        assertEquals(1, backupScheduler.count)
        port.setEnabled(false, includePast = true) // off changes nothing else
        assertFalse(port.enabled.first())
        assertEquals(Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC).millis(), c.settings.backupNotBefore.first())
        port.setEnabled(true, includePast = true)
        assertEquals(0L, c.settings.backupNotBefore.first())
        port.setDatabaseId(null)
        assertNull(port.databaseId.first())
        val before = backupScheduler.count
        assertEquals(0, port.retryFailed())
        assertEquals(before + 1, backupScheduler.count) // a retry is followed by requestSync()
    }

    @Test
    fun backupRestorePort_failsClosedWithoutADatabase_andListsThroughTheWriterWhenSet() = runBlocking {
        val port = c.backupRestorePort()
        try {
            port.list(null)
            fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.PERMANENT, e.kind)
        }
        assertEquals(RestoreResult.Failed, port.restore(RestoreCandidate(BackupSessionSummary("a".repeat(32), "s", "t", "c", Instant.EPOCH, 1), false, emptyList()), null))
        assertTrue(port.characters.first().isEmpty())
    }

    // ---- Task 19C-1: characters, background, licenses -------------------------------------------------------------

    private fun character(model: String? = null, idle: List<String> = emptyList()) = uk.nordtek.characterchat.character.Character(
        0, "C", model, "p", idle, emptyMap(), uk.nordtek.characterchat.character.Transform(0f, 0f, 1f, 0f),
    )

    private fun node(f: File): uk.nordtek.characterchat.importer.FileNode = object : uk.nordtek.characterchat.importer.FileNode {
        override val name get() = f.name
        override val isDir get() = f.isDirectory
        override fun children() = (f.listFiles() ?: emptyArray()).sorted().map { node(it) }
        override fun openStream() = f.inputStream()
    }

    @Test
    fun importModelIsPickedUpByTheEditorPortAndMorphNamesAreRead() = runBlocking {
        val src = File.createTempFile("model", "dir").also { it.delete(); it.mkdirs() }
        File(src, "m.pmx").writeBytes(
            uk.nordtek.characterchat.avatar.PmxBuilder().apply { morphs = listOf(uk.nordtek.characterchat.avatar.PmxBuilder.Morph("まばたき", 1)) }.build(),
        )
        val port = c.characterEditorPort()
        val pmx = port.importModel(node(src))
        assertTrue(File(pmx).isFile)
        assertTrue(pmx.contains("/models/m"))
        assertEquals(listOf("まばたき"), port.morphNames(pmx))
        assertEquals(emptyList<String>(), port.morphNames(File(src, "m.pmx").absolutePath)) // outside our models dir: never read
        assertTrue(src.deleteRecursively())
    }

    @Test
    fun deleteCharacterRemovesFilesAndKeepsChatSessions() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val src = File.createTempFile("model", "dir").also { it.delete(); it.mkdirs() }
        File(src, "m.pmx").writeText("x")
        val pmx = c.importModel(node(src))
        val motion = File(ctx.filesDir, "motions").also { it.mkdirs() }.let { File(it, "x.vmd").also { f -> f.writeText("v") } }
        val id = c.characters.save(character(pmx, listOf(motion.absolutePath)))
        c.settings.setSelectedCharacterId(id)
        val session = c.chats.startSession(id, java.time.Instant.parse("2026-01-01T00:00:00Z")).id
        c.deleteCharacter(id)
        assertNull(c.characters.get(id))
        assertFalse(File(pmx).parentFile!!.exists())
        assertFalse(motion.exists())
        assertNull(c.settings.selectedCharacterId.first())
        assertNotNull("sessions of a deleted character stay", c.chats.get(session))
        assertTrue(src.deleteRecursively())
    }

    @Test
    fun selectCharacterPersistsAndListPortSeesIt() = runBlocking {
        val id = c.characters.save(character())
        val port = c.characterListPort()
        port.select(id)
        assertEquals(id, port.selectedId.first())
        assertEquals(listOf(id), port.characters.first().map { it.id })
        port.delete(id)
        assertTrue(port.characters.first().isEmpty())
    }

    @Test
    fun resetBackgroundSetsTheDefaultImageThatTheChatObserves() = runBlocking {
        val port = c.backgroundSettingsPort()
        assertNull(port.background.first())
        port.reset()
        val bg = c.settings.background.first()!! // the chat screen observes exactly this flow
        assertTrue(File(bg.path).length() > 0)
        assertEquals(uk.nordtek.characterchat.background.BackgroundType.IMAGE, bg.type)
        assertEquals(bg, port.background.first())
    }

    @Test
    fun startSweepsOrphanedAssetsOnlyAfterTheDatabaseIsReadable() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val orphan = File(ctx.filesDir, "models/orphan/a.pmx").also { it.parentFile!!.mkdirs(); it.writeText("x") }
        val kept = File(ctx.filesDir, "models/kept/a.pmx").also { it.parentFile!!.mkdirs(); it.writeText("x") }
        c.characters.save(character(kept.absolutePath))
        orphan.parentFile!!.setLastModified(System.currentTimeMillis() - 48L * 3600_000)
        c.start()
        withTimeout(5_000) { while (orphan.exists()) delay(20) }
        assertTrue(kept.exists())
    }

    @Test
    fun licensesPortReadsTheBundledAssetAndVersion() = runBlocking {
        val port = c.licensesPort()
        assertTrue(port.licenseText()!!.contains("Third-Party Licenses"))
        assertNotNull(port.appVersion())
    }
}
