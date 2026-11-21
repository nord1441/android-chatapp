package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.mcp.ToolHost
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

enum class NotionPropType {
    TITLE, TEXT, DATE, SELECT, MULTI_SELECT, NUMBER, CHECKBOX, URL, EMAIL, PHONE, PEOPLE, FILES, RELATION, ROLLUP,
    FORMULA, STATUS, UNIQUE_ID, CREATED_TIME, LAST_EDITED_TIME, OTHER,
}

/** The dedicated database's structure. Ids are dashless lowercase 32-hex. */
@Serializable
data class DatabaseInfo(
    val databaseId: String,
    val dataSourceIds: List<String>,
    val titleProperty: String,
    val properties: Map<String, NotionPropType>,
) {
    /**
     * Properties the LLM may never write (spec B1): people, files, relation and rollup typed ones, plus every property
     * whose type was not recognised ([NotionPropType.OTHER]; writability is a positive match).
     */
    val deniedForLlm: Set<String> get() = properties.filterValues { it in DENIED_FOR_LLM }.keys
}

private val DENIED_FOR_LLM = setOf(
    NotionPropType.PEOPLE, NotionPropType.FILES, NotionPropType.RELATION, NotionPropType.ROLLUP, NotionPropType.OTHER,
)

/** Persistent cache of the last discovered [DatabaseInfo] (one database). */
interface DatabaseInfoStore {
    suspend fun load(databaseId: String): DatabaseInfo?
    suspend fun save(info: DatabaseInfo)
    suspend fun clear()
}

/** [DatabaseInfoStore] as one JSON string in [SettingsStore]; anything corrupt or for another database loads as null. */
class SettingsDatabaseInfoStore(private val settings: SettingsStore) : DatabaseInfoStore {
    override suspend fun load(databaseId: String): DatabaseInfo? {
        val db = NotionIds.normalize(databaseId) ?: return null
        val raw = settings.notionDatabaseInfoJson() ?: return null
        val info = try {
            JSON.decodeFromString(DatabaseInfo.serializer(), raw)
        } catch (_: Exception) {
            return null
        }
        val valid = info.databaseId == db && info.dataSourceIds.all { HEX32.matches(it) } &&
            info.properties[info.titleProperty] == NotionPropType.TITLE
        return if (valid) info else null
    }

    override suspend fun save(info: DatabaseInfo) = settings.setNotionDatabaseInfoJson(JSON.encodeToString(DatabaseInfo.serializer(), info))

    override suspend fun clear() = settings.setNotionDatabaseInfoJson(null)

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
        val HEX32 = Regex("[0-9a-f]{32}")
    }
}

/**
 * Discovers and caches the dedicated database's structure by calling `notion-fetch` on the RAW hub (app-initiated,
 * never LLM-steered: the only inputs are the configured database id and ids parsed from Notion's own output).
 * Fetches the database, then its data sources' `collection://` schemas ([NotionSchemaParser]); with several data
 * sources the property maps are merged (a name that is people/files/relation/rollup anywhere stays denied).
 *
 * Cached in memory for [ttl] and persisted in [store]. When a refresh fails TRANSIENTLY (offline), the last known
 * info (memory, then store) is served and retried after [STALE_RETRY]; [get] with forceRefresh never falls back.
 */
class NotionDatabaseInfoProvider(
    private val rawHost: ToolHost,
    serverId: String,
    private val store: DatabaseInfoStore,
    private val ttl: Duration = DEFAULT_TTL,
    private val clock: Clock,
    private val callTimeout: Duration = 60.seconds,
    /** The current dedicated database: only its info is persisted (null = no restriction). */
    private val currentDatabaseId: (() -> String?)? = null,
) {
    private class Entry(val info: DatabaseInfo, val validUntil: Instant)

    private val fetchTool = "${serverId}__notion-fetch"
    private val mutex = Mutex()
    private val generation = AtomicLong()
    /** Keyed by database id, so looking up another database never evicts the current one. Guarded by [entries]. */
    private val entries = object : LinkedHashMap<String, Entry>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > MAX_ENTRIES
    }

    /** Why the last discovery failed (kept in memory, cleared by a successful discovery or [invalidate]). */
    enum class Failure { UNREADABLE, PERMANENT, TRANSIENT }

    private val failures = java.util.concurrent.ConcurrentHashMap<String, Failure>()

    /**
     * The last discovery failure for [databaseId] (null when none, or after a later success). Only failures that
     * produced NO info are recorded (a stale entry served after a transient failure is not a failure). No network.
     */
    fun lastFailure(databaseId: String): Failure? = NotionIds.normalize(databaseId)?.let { failures[it] }

    /**
     * The cached info for [databaseId] from memory (even if past its ttl) or the persisted store; never touches the
     * network. Null when nothing is cached.
     */
    suspend fun cached(databaseId: String): DatabaseInfo? {
        val db = NotionIds.normalize(databaseId) ?: return null
        return entry(db)?.info ?: quietly { store.load(db) }
    }

    /** The in-memory cached info for [databaseId] (even if past its ttl); no store, no network, not suspending. */
    fun peek(databaseId: String): DatabaseInfo? = NotionIds.normalize(databaseId)?.let { entry(it)?.info }

    private fun record(db: String, e: NotionWriteException) {
        try { android.util.Log.w("NotionDbInfo", "discovery failed (${e.kind}): ${e.message}") } catch (_: Throwable) { }
        failures[db] = when {
            e.kind == NotionWriteException.Kind.PERMANENT && e.message == NotionSchemaParser.UNREADABLE -> Failure.UNREADABLE
            e.kind == NotionWriteException.Kind.PERMANENT -> Failure.PERMANENT
            else -> Failure.TRANSIENT
        }
    }

    private fun entry(db: String): Entry? = synchronized(entries) { entries[db] }

    private fun remember(db: String, gen: Long, e: Entry) = synchronized(entries) { if (gen == generation.get()) entries[db] = e }

    /** Only the CURRENT database's info is persisted (R18a); without a current-id source there is no restriction. */
    private fun isCurrent(db: String): Boolean {
        val source = currentDatabaseId ?: return true
        return source()?.let { NotionIds.normalize(it) } == db
    }

    suspend fun get(databaseId: String, forceRefresh: Boolean = false): DatabaseInfo {
        val db = NotionIds.normalize(databaseId)
            ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "データベースIDが正しくありません")
        if (!forceRefresh) fresh(db)?.let { return it }
        return mutex.withLock {
            if (!forceRefresh) fresh(db)?.let { return@withLock it }
            val gen = generation.get()
            try {
                val info = discover(db)
                failures.remove(db)
                remember(db, gen, Entry(info, clock.instant().plus(ttl.toJavaDuration())))
                if (isCurrent(db)) quietly { store.save(info) }
                info
            } catch (e: NotionWriteException) {
                if (forceRefresh || e.kind != NotionWriteException.Kind.TRANSIENT) { record(db, e); throw e }
                val stale = entry(db)?.info ?: quietly { store.load(db) } ?: run { record(db, e); throw e }
                remember(db, gen, Entry(stale, clock.instant().plus(STALE_RETRY.toJavaDuration())))
                stale
            }
        }
    }

    /** Drops the in-memory cache (B3: database change, logout). An in-flight refresh will not repopulate it. */
    fun invalidate() {
        synchronized(entries) {
            generation.incrementAndGet()
            entries.clear()
            failures.clear()
        }
    }

    private fun fresh(db: String): DatabaseInfo? =
        entry(db)?.takeIf { clock.instant().isBefore(it.validUntil) }?.info

    private suspend fun discover(db: String): DatabaseInfo {
        val dbOut = fetch(NotionIds.dashed(db))
        val sources = NotionSchemaParser.dataSourceIds(dbOut)
        if (sources.size > MAX_DATA_SOURCES) {
            throw NotionWriteException(NotionWriteException.Kind.PERMANENT, NotionSchemaParser.UNREADABLE)
        }
        if (sources.isEmpty()) {
            val s = NotionSchemaParser.schema(dbOut)
            return DatabaseInfo(db, emptyList(), s.titleProperty, s.properties)
        }
        var title: String? = null
        val merged = LinkedHashMap<String, NotionPropType>()
        for (ds in sources) {
            val s = NotionSchemaParser.schema(fetch("collection://" + NotionIds.dashed(ds)))
            if (title == null) title = s.titleProperty
            for ((name, type) in s.properties) {
                val prev = merged[name]
                merged[name] = if (prev == null || prev == type) type else if (prev in DENIED_FOR_LLM) prev else type
            }
        }
        return DatabaseInfo(db, sources, title!!, merged)
    }

    private suspend fun fetch(id: String): String =
        NotionToolCall.call(rawHost, fetchTool, buildJsonObject { put("id", id) }.toString(), callTimeout)

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        val DEFAULT_TTL: Duration = 6.hours
        val STALE_RETRY: Duration = 1.minutes
        private const val MAX_DATA_SOURCES = 8
        private const val MAX_ENTRIES = 4
    }
}
