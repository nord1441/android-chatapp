package uk.nordtek.characterchat.memory

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.data.settingsCorruptionHandler
import uk.nordtek.characterchat.mcp.ToolResult
import java.io.File
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class InMemoryDatabaseInfoStore : DatabaseInfoStore {
    var saved: DatabaseInfo? = null
    var saves = 0
    override suspend fun load(databaseId: String): DatabaseInfo? = saved?.takeIf { it.databaseId == databaseId }
    override suspend fun save(info: DatabaseInfo) { saved = info; saves++ }
    override suspend fun clear() { saved = null }
}

class NotionDatabaseInfoProviderTest {
    private val db = NotionSchemaParserTest.DB
    private val ds = NotionSchemaParserTest.DS
    private val world = FakeNotion(schemaOutput = NotionSchemaParserTest.SQLITE_COLLECTION)
    private val store = InMemoryDatabaseInfoStore()
    private val clock = MutableClock(Instant.parse("2026-10-23T07:00:00Z"))

    private fun provider(s: DatabaseInfoStore = store) = NotionDatabaseInfoProvider(world.host, world.serverId, s, ttl = 6.hours, clock = clock)

    private suspend fun expectFailure(kind: NotionWriteException.Kind, block: suspend () -> Unit): NotionWriteException {
        try {
            block()
        } catch (e: NotionWriteException) {
            assertEquals(kind, e.kind)
            return e
        }
        fail("expected NotionWriteException($kind)")
        throw AssertionError()
    }

    @Test fun discoversDatabaseThroughDataSource() = runTest {
        val info = provider().get(NotionIds.dashed(db))
        assertEquals(db, info.databaseId)
        assertEquals(listOf(ds), info.dataSourceIds)
        assertEquals("名前", info.titleProperty)
        assertEquals(NotionPropType.DATE, info.properties["日時"])
        assertEquals(setOf("担当", "関連", "添付", "合計", "場所"), info.deniedForLlm)
        // exactly: fetch(db) then fetch(collection://ds), through the raw host with the server prefix
        assertEquals(listOf("notion1__notion-fetch", "notion1__notion-fetch"), world.host.calls.map { it.name })
        assertEquals(NotionIds.dashed(db), world.host.calls[0].args["id"]!!.jsonPrimitive.content)
        assertEquals("collection://${NotionIds.dashed(ds)}", world.host.calls[1].args["id"]!!.jsonPrimitive.content)
        assertEquals(info, store.saved)
    }

    @Test fun cachesUntilTtlAndForceRefresh() = runTest {
        val p = provider()
        p.get(db)
        p.get(db)
        assertEquals(2, world.host.calls.size)
        clock.now = clock.now.plusSeconds(6 * 3600 - 1)
        p.get(db)
        assertEquals(2, world.host.calls.size)
        clock.now = clock.now.plusSeconds(2)
        p.get(db)
        assertEquals(4, world.host.calls.size)
        p.get(db, forceRefresh = true)
        assertEquals(6, world.host.calls.size)
    }

    @Test fun invalidateDropsMemoryCache() = runTest {
        val p = provider()
        p.get(db)
        world.schemaOutput = NotionSchemaParserTest.DDL_COLLECTION
        assertEquals("名前", p.get(db).titleProperty)
        p.invalidate()
        assertEquals("Name", p.get(db).titleProperty)
    }

    @Test fun differentDatabaseIsNotServedFromCache() = runTest {
        val p = provider()
        p.get(db)
        expectFailure(NotionWriteException.Kind.PERMANENT) { p.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") }
    }

    @Test fun noDataSourceReadsSchemaFromDatabaseOutput() = runTest {
        world.dbOutput = NotionSchemaParserTest.DDL_COLLECTION.replace("collection://", "table:")
        val info = provider().get(db)
        assertEquals(emptyList<String>(), info.dataSourceIds)
        assertEquals("Name", info.titleProperty)
        assertEquals(1, world.host.calls.size)
    }

    @Test fun unparseableSchemaIsPermanent() = runTest {
        world.schemaOutput = "garbage"
        val e = expectFailure(NotionWriteException.Kind.PERMANENT) { provider().get(db) }
        assertEquals("データベースの構造を読み取れませんでした", e.message)
    }

    @Test fun notFoundIsPermanentAndOfflineIsTransient() = runTest {
        world.override = { _, _ -> ToolResult("Could not find database with ID", true) }
        expectFailure(NotionWriteException.Kind.PERMANENT) { provider().get(db) }
        world.override = { _, _ -> ToolResult("ツールの実行に失敗しました", true) }
        expectFailure(NotionWriteException.Kind.TRANSIENT) { provider().get(db) }
        world.override = { _, _ -> throw java.io.IOException("secret-token-123") }
        val e = expectFailure(NotionWriteException.Kind.TRANSIENT) { provider().get(db) }
        assertTrue(e.message!!, !e.message!!.contains("secret"))
    }

    @Test fun lastFailureKindIsRememberedAndClearedOnSuccess() = runTest {
        val p = provider()
        assertNull(p.lastFailure(db))
        world.schemaOutput = "garbage"
        expectFailure(NotionWriteException.Kind.PERMANENT) { p.get(db) }
        assertEquals(NotionDatabaseInfoProvider.Failure.UNREADABLE, p.lastFailure(db))
        world.schemaOutput = NotionSchemaParserTest.SQLITE_COLLECTION
        p.get(db, forceRefresh = true)
        assertNull(p.lastFailure(db))
        world.override = { _, _ -> ToolResult("Could not find database with ID", true) }
        expectFailure(NotionWriteException.Kind.PERMANENT) { p.get(db, forceRefresh = true) }
        assertEquals(NotionDatabaseInfoProvider.Failure.PERMANENT, p.lastFailure(db))
        world.override = { _, _ -> ToolResult("ツールの実行に失敗しました", true) }
        expectFailure(NotionWriteException.Kind.TRANSIENT) { p.get(db, forceRefresh = true) }
        assertEquals(NotionDatabaseInfoProvider.Failure.TRANSIENT, p.lastFailure(db))
        p.invalidate()
        assertNull(p.lastFailure(db))
    }

    @Test fun failureIsScopedToItsDatabase() = runTest {
        val other = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val p = provider()
        world.schemaOutput = "garbage"
        expectFailure(NotionWriteException.Kind.PERMANENT) { p.get(db) }
        assertEquals(NotionDatabaseInfoProvider.Failure.UNREADABLE, p.lastFailure(db))
        assertNull(p.lastFailure(other))
        assertNull(p.lastFailure("not an id"))
    }

    @Test fun staleServedTransientFailureRecordsNothing() = runTest {
        provider().get(db)
        val fresh = provider() // memory empty, store filled
        world.override = { _, _ -> ToolResult("ツールがタイムアウトしました", true) }
        assertEquals(store.saved, fresh.get(db))
        assertNull(fresh.lastFailure(db))
    }

    @Test fun transientWithNoCacheIsRecordedAsTransient() = runTest {
        val p = provider()
        world.override = { _, _ -> ToolResult("ツールがタイムアウトしました", true) }
        expectFailure(NotionWriteException.Kind.TRANSIENT) { p.get(db) }
        assertEquals(NotionDatabaseInfoProvider.Failure.TRANSIENT, p.lastFailure(db))
    }

    @Test fun cachedReadsMemoryThenStoreWithoutNetwork() = runTest {
        provider().get(db)
        val fresh = provider()
        val calls = world.host.calls.size
        assertEquals(store.saved, fresh.cached(db))
        assertNull(fresh.cached("zzzz"))
        assertEquals(calls, world.host.calls.size)
    }

    @Test fun invalidDatabaseIdIsPermanent() = runTest {
        expectFailure(NotionWriteException.Kind.PERMANENT) { provider().get("not an id") }
        assertTrue(world.host.calls.isEmpty())
    }

    @Test fun transientFailureFallsBackToStoredInfo() = runTest {
        provider().get(db)
        val fresh = provider() // e.g. after a process restart: memory empty, store filled
        world.override = { _, _ -> ToolResult("ツールがタイムアウトしました", true) }
        assertEquals(store.saved, fresh.get(db))
        val before = world.host.calls.size
        fresh.get(db) // stale fallback is cached for a short while: no hammering
        assertEquals(before, world.host.calls.size)
        clock.now = clock.now.plusSeconds(2 * 60)
        fresh.get(db)
        assertTrue(world.host.calls.size > before)
        // forceRefresh never falls back
        expectFailure(NotionWriteException.Kind.TRANSIENT) { fresh.get(db, forceRefresh = true) }
        // a permanent failure never falls back
        world.override = { _, _ -> ToolResult("Could not find database", true) }
        expectFailure(NotionWriteException.Kind.PERMANENT) { provider().get(db) }
    }

    @Test fun storeFailureDoesNotBreakDiscovery() = runTest {
        val broken = object : DatabaseInfoStore {
            override suspend fun load(databaseId: String): DatabaseInfo? = throw IllegalStateException("io")
            override suspend fun save(info: DatabaseInfo) = throw IllegalStateException("io")
            override suspend fun clear() {}
        }
        assertEquals("名前", provider(broken).get(db).titleProperty)
    }

    @Test fun otherDatabaseNeverReplacesCurrentOrPersists() = runTest {
        val dbB = "e".repeat(32)
        world.override = { _, args ->
            val id = args["id"]!!.jsonPrimitive.content
            if (NotionIds.normalize(id) == dbB) ToolResult(NotionSchemaParserTest.DDL_COLLECTION.replace("collection://", "t:"), false) else null
        }
        var current: String? = db
        val p = NotionDatabaseInfoProvider(world.host, world.serverId, store, ttl = 6.hours, clock = clock, currentDatabaseId = { current })
        val a = p.get(db)
        assertEquals(1, store.saves)
        val calls = world.host.calls.size
        val b = p.get(dbB)
        assertEquals("Name", b.titleProperty)
        assertEquals(1, store.saves) // B (not current) is never persisted
        assertEquals(a, store.saved)
        assertEquals(a, p.get(db)) // A is still cached in memory
        assertEquals(calls + 1, world.host.calls.size)
        // once B becomes current it is persisted
        current = dbB
        p.get(dbB, forceRefresh = true)
        assertEquals(dbB, store.saved!!.databaseId)
    }

    @Test fun ttlDefaultIsSixHours() {
        assertEquals(6.hours, NotionDatabaseInfoProvider.DEFAULT_TTL)
        assertTrue(NotionDatabaseInfoProvider.STALE_RETRY <= 5.minutes)
    }

    // ---------------- DataStore-backed store ----------------

    @Test fun settingsStoreRoundTripCorruptAndClear() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val file = File.createTempFile("settings", ".preferences_pb").also { it.delete() }
        try {
            val ds = PreferenceDataStoreFactory.create(corruptionHandler = settingsCorruptionHandler, scope = scope, produceFile = { file })
            val s = SettingsDatabaseInfoStore(SettingsStore(ds))
            assertNull(s.load(db))
            val info = DatabaseInfo(db, listOf(ds()), "名前", mapOf("名前" to NotionPropType.TITLE, "関連" to NotionPropType.RELATION))
            s.save(info)
            assertEquals(info, s.load(db))
            assertEquals(info, s.load(NotionIds.dashed(db)))
            assertNull(s.load("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
            ds.edit { it[stringPreferencesKey("notion.databaseInfo")] = "{not json" }
            assertNull(s.load(db))
            ds.edit { it[stringPreferencesKey("notion.databaseInfo")] = """{"databaseId":"$db","dataSourceIds":["../x"],"titleProperty":"a","properties":{}}""" }
            assertNull(s.load(db)) // ids must be 32-hex
            s.save(info)
            s.clear()
            assertNull(s.load(db))
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    private fun ds() = ds
}
