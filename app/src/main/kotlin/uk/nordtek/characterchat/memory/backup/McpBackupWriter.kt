package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.memory.DatabaseInfo
import uk.nordtek.characterchat.memory.DatabaseInfoStore
import uk.nordtek.characterchat.memory.FetchParentResolver
import uk.nordtek.characterchat.memory.McpNotionWriter
import uk.nordtek.characterchat.memory.NotionDatabaseInfoProvider
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionPropType
import uk.nordtek.characterchat.memory.NotionToolCall
import uk.nordtek.characterchat.memory.NotionWriteException
import uk.nordtek.characterchat.memory.NotionWriteException.Kind
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** In-memory [DatabaseInfoStore] for the backup database's schema cache (nothing is persisted). Thread-safe. */
class MemoryInfoStore : DatabaseInfoStore {
    @Volatile private var saved: DatabaseInfo? = null
    override suspend fun load(databaseId: String): DatabaseInfo? = saved?.takeIf { it.databaseId == databaseId }
    override suspend fun save(info: DatabaseInfo) { saved = info }
    override suspend fun clear() { saved = null }
}

/**
 * Notion reads/writes for the chat backup database through [rawHost] (deliberately NOT the LLM policy host), so
 * this class enforces the scope itself. Only these tools are ever called: `notion-create-pages`, `notion-update-page`,
 * `notion-fetch`, `notion-query-data-sources` (listing, `view` mode) and `notion-update-data-source` (adding columns).
 *
 * Every call first checks that `databaseId` is the CURRENT [backupDatabaseId] and shares no database or data-source
 * id with the memory database ([memoryDatabaseId], data sources via [memoryInfo]); a mismatch is PERMANENT. Calls on a page also resolve the page's parent via [parents] and
 * require it to be the backup database or one of its data sources (PERMANENT; unresolvable = TRANSIENT, fail closed).
 * Transcript text is passed through unchanged (BackupTranscript already fenced it).
 */
class McpBackupWriter(
    private val rawHost: ToolHost,
    serverId: String,
    private val parents: FetchParentResolver,
    private val info: NotionDatabaseInfoProvider,
    /** The MEMORY database's info provider (the one the LLM policy uses). */
    private val memoryInfo: NotionDatabaseInfoProvider,
    private val backupDatabaseId: () -> String?,
    private val memoryDatabaseId: () -> String?,
    private val callTimeout: Duration = 60.seconds,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : BackupWriter {
    private val createTool = "${serverId}__notion-create-pages"
    private val updateTool = "${serverId}__notion-update-page"
    private val fetchTool = "${serverId}__notion-fetch"
    private val queryTool = "${serverId}__notion-query-data-sources"
    private val ddlTool = "${serverId}__notion-update-data-source"
    /** Restore and sync may run concurrently (M4). */
    private val viewIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    override suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant, header: String): String {
        val db = checkDatabase(databaseId)
        val syncId = (BackupTranscript.decode(header) as? BackupTranscript.Decoded.Ok)?.syncId
            ?: throw NotionWriteException(Kind.PERMANENT, "ヘッダーが正しくありません")
        requireColumns(db, REQUIRED_WRITE)
        val ds = db.dataSourceIds.firstOrNull() ?: throw NotionWriteException(Kind.PERMANENT, "データソースを特定できません")
        val props = buildJsonObject {
            put(db.titleProperty, short(title))
            put("date:$PROP_DATE:start", iso(startedAt))
            put("date:$PROP_DATE:is_datetime", 1)
            for ((name, value) in listOf(PROP_CHARACTER to characterName, PROP_LLM to llmLabel)) {
                if (db.properties[name] in TEXTLIKE) put(name, short(value))
            }
            put(PROP_SESSION, short(syncId))
            put(PROP_COUNT, 0)
            put("date:$PROP_UPDATED:start", iso(startedAt))
            put("date:$PROP_UPDATED:is_datetime", 1)
        }
        val args = buildJsonObject {
            put("parent", buildJsonObject { put("type", "data_source_id"); put("data_source_id", NotionIds.dashed(ds)) })
            put("pages", buildJsonArray { add(buildJsonObject { put("properties", props); put("content", header) }) })
            put("allow_async", false)
        }
        val id = McpNotionWriter.pageIdFrom(NotionToolCall.call(rawHost, createTool, args.toString(), callTimeout))
        if (id == null || id == db.databaseId || id in db.dataSourceIds) throw NotionWriteException(Kind.PERMANENT, "ページIDを取得できませんでした")
        return id
    }

    override suspend fun appendTranscript(databaseId: String, pageId: String, markdown: String, messageCount: Int, at: Instant) {
        val db = checkPage(databaseId, pageId)
        requireColumns(db, listOf(PROP_COUNT to NotionPropType.NUMBER, PROP_UPDATED to NotionPropType.DATE))
        val page = NotionIds.dashed(NotionIds.normalize(pageId)!!)
        val insert = buildJsonObject {
            put("page_id", page)
            put("command", "insert_content")
            put("content", markdown)
            putJsonObject("position") { put("type", "end") }
            put("allow_async", false)
        }
        NotionToolCall.call(rawHost, updateTool, insert.toString(), callTimeout)
        val update = buildJsonObject {
            put("page_id", page)
            put("command", "update_properties")
            putJsonObject("properties") {
                put(PROP_COUNT, messageCount)
                put("date:$PROP_UPDATED:start", iso(at))
                put("date:$PROP_UPDATED:is_datetime", 1)
            }
            put("allow_async", false)
        }
        NotionToolCall.call(rawHost, updateTool, update.toString(), callTimeout)
    }

    override suspend fun listSessions(databaseId: String, cursor: String?): BackupListPage {
        val dbInfo = checkDatabase(databaseId)
        val dbId = dbInfo.databaseId
        val titleProperty = dbInfo.titleProperty
        val data = buildJsonObject {
            put("mode", "view")
            put("view_url", "https://app.notion.com/p/$dbId?v=${viewId(dbId)}")
            put("page_size", PAGE_SIZE)
            if (cursor != null) put("start_cursor", cursor)
        }
        val out = NotionToolCall.call(rawHost, queryTool, buildJsonObject { put("data", data) }.toString(), callTimeout)
        val obj = try { Json.parseToJsonElement(out) as? JsonObject } catch (_: Exception) { null }
        val rows = obj?.get("results") as? JsonArray ?: throw NotionWriteException(Kind.PERMANENT, "一覧を解釈できません")
        val items = rows.mapNotNull { (it as? JsonObject)?.let { r -> summaryOf(r, titleProperty) } }
        val more = (obj["has_more"] as? JsonPrimitive)?.contentOrNull == "true"
        val next = if (more) (obj["next_cursor"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } else null
        return BackupListPage(items, next)
    }

    override suspend fun readPage(databaseId: String, pageId: String): String {
        checkPage(databaseId, pageId)
        val out = NotionToolCall.call(rawHost, fetchTool, buildJsonObject { put("id", NotionIds.dashed(NotionIds.normalize(pageId)!!)) }.toString(), callTimeout)
        return contentOf(out) ?: throw NotionWriteException(Kind.PERMANENT, "本文を読み取れません")
    }

    override suspend fun ensureDatabaseProperties(databaseId: String) {
        val db = checkDatabase(databaseId, forceRefresh = true)
        val ds = db.dataSourceIds.firstOrNull() ?: throw NotionWriteException(Kind.PERMANENT, "データソースを特定できません")
        val missing = COLUMNS.filter { (name, _) -> name !in db.properties }
        if (missing.isEmpty()) return
        val statements = missing.joinToString("; ") { (name, type) -> "ADD COLUMN \"$name\" $type" }
        if (!isSafeStatement(statements)) throw NotionWriteException(Kind.PERMANENT, "内部エラー（列の追加）")
        val args = buildJsonObject {
            put("data_source_id", "collection://" + NotionIds.dashed(ds))
            put("statements", statements)
        }
        NotionToolCall.call(rawHost, ddlTool, args.toString(), callTimeout)
        info.get(databaseId, forceRefresh = true)
    }

    /**
     * [databaseId] must be the configured backup database, never the memory database; returns its info. Ids alone are
     * not enough (C1): a data-source id is accepted by `notion-fetch`, so the id SETS {database} ∪ data sources of the
     * backup and of the memory database must be disjoint, and an id that turns out to be a data source (its own info
     * lists it as one) is refused. Every mismatch is PERMANENT and happens before any write. While a memory database
     * is configured but its data sources cannot be determined (no fetch, nothing cached) the call is refused
     * (TRANSIENT, fail closed).
     */
    private suspend fun checkDatabase(databaseId: String, forceRefresh: Boolean = false): DatabaseInfo {
        val wanted = NotionIds.normalize(databaseId)
        val current = backupDatabaseId()?.let { NotionIds.normalize(it) }
        val memory = memoryDatabaseId()?.let { NotionIds.normalize(it) }
        if (wanted == null || current == null || wanted != current) throw NotionWriteException(Kind.PERMANENT, "バックアップ先のデータベースではありません")
        if (memory != null && memory == current) throw NotionWriteException(Kind.PERMANENT, SAME_AS_MEMORY)
        val db = info.get(wanted, forceRefresh)
        if (db.databaseId in db.dataSourceIds) throw NotionWriteException(Kind.PERMANENT, "データソースではなくデータベースを指定してください")
        if (memory != null && sharesIds(db, memoryInfoOf(memory))) throw NotionWriteException(Kind.PERMANENT, SAME_AS_MEMORY)
        return db
    }

    /** The memory database's info: fetched (stale allowed after a transient failure), else cached; else fail closed. */
    private suspend fun memoryInfoOf(memory: String): DatabaseInfo =
        try {
            memoryInfo.get(memory)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            memoryInfo.cached(memory) ?: throw NotionWriteException(Kind.TRANSIENT, "メモリ用データベースを確認できません")
        }

    private suspend fun checkPage(databaseId: String, pageId: String): DatabaseInfo {
        val db = checkDatabase(databaseId)
        val dbId = db.databaseId
        val page = NotionIds.normalize(pageId) ?: throw NotionWriteException(Kind.PERMANENT, "ページIDが正しくありません")
        val parent = parents.parentOf(page) ?: throw NotionWriteException(Kind.TRANSIENT, "ページの親を確認できません")
        if (parent != dbId && parent !in db.dataSourceIds) throw NotionWriteException(Kind.PERMANENT, "バックアップ先のページではありません")
        return db
    }

    private fun requireColumns(db: DatabaseInfo, wanted: List<Pair<String, NotionPropType>>) {
        if (wanted.any { (name, type) -> db.properties[name] != type && !(type == NotionPropType.TEXT && db.properties[name] == NotionPropType.SELECT) }) {
            throw NotionWriteException(Kind.PERMANENT, "バックアップ用の列がありません")
        }
    }

    private suspend fun viewId(dbId: String): String = viewIds[dbId] ?: run {
        val out = NotionToolCall.call(rawHost, fetchTool, buildJsonObject { put("id", NotionIds.dashed(dbId)) }.toString(), callTimeout)
        val id = viewIdOf(out) ?: throw NotionWriteException(Kind.PERMANENT, "ビューを特定できません")
        id.also { viewIds[dbId] = it }
    }

    private fun summaryOf(row: JsonObject, titleProperty: String): BackupSessionSummary? {
        fun str(k: String) = (row[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val syncId = str(PROP_SESSION)?.takeIf { it.isNotBlank() } ?: return null
        val pageId = str("url")?.let { NotionIds.normalize(it) } ?: return null
        val title = (str(titleProperty) ?: "").replace("\\[", "[").replace("\\]", "]")
        val count = (row[PROP_COUNT] as? JsonPrimitive)?.intOrNull ?: 0
        return BackupSessionSummary(pageId, syncId, title, str(PROP_CHARACTER) ?: "", parseInstant(str("date:$PROP_UPDATED:start")), count)
    }

    private fun parseInstant(s: String?): Instant {
        if (s == null) return Instant.EPOCH
        return try {
            OffsetDateTime.parse(s).toInstant()
        } catch (_: Exception) {
            try { LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant() } catch (_: Exception) { Instant.EPOCH }
        }
    }

    private fun iso(at: Instant) = ISO_OFFSET.format(at.atZone(zone))

    /** Short property values: control characters become spaces, at most [MAX_PROP] code points. */
    private fun short(s: String): String {
        val t = s.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        return if (t.codePointCount(0, t.length) <= MAX_PROP) t else t.substring(0, t.offsetByCodePoints(0, MAX_PROP))
    }

    /** The `text` of a `notion-fetch` JSON envelope, or the plain output itself. */
    private fun textOf(output: String): String? =
        if (output.trimStart().startsWith("{")) {
            try { ((Json.parseToJsonElement(output) as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull } catch (_: Exception) { null }
        } else output

    /**
     * The first `<view url="view://…">` element (also with `{{ }}` around the url) of the database's views section. Only the LAST `<views>` block is
     * read: the description (user text, earlier in the output) may contain anything, including a forged section (M3).
     */
    private fun viewIdOf(output: String): String? {
        val text = textOf(output) ?: return null
        val start = text.lastIndexOf("\n<views>\n").takeIf { it >= 0 } ?: return null
        return VIEW.find(text, start)?.groupValues?.get(1)?.let { NotionIds.normalize(it) }
    }

    /** The text between `<content>` and `</content>` of a `notion-fetch` page result (JSON envelope or plain). */
    private fun contentOf(output: String): String? {
        val text = textOf(output) ?: return null
        val open = text.indexOf("\n<content>\n").takeIf { it >= 0 }?.plus("\n<content>\n".length) ?: return null
        val close = text.lastIndexOf("\n</content>")
        return if (close >= open) text.substring(open, close) else if (close == open - 1) "" else null
    }

    companion object {
        const val PROP_DATE = "日時"
        const val PROP_CHARACTER = "キャラ"
        const val PROP_LLM = "LLM"
        const val PROP_SESSION = "セッションID"
        const val PROP_COUNT = "メッセージ数"
        const val PROP_UPDATED = "最終更新"

        private const val PAGE_SIZE = 100
        private const val SAME_AS_MEMORY = "メモリ用データベースにはバックアップできません"
        private const val MAX_PROP = 200
        private val TEXTLIKE = setOf(NotionPropType.TEXT, NotionPropType.SELECT)
        private val REQUIRED_WRITE = listOf(
            PROP_DATE to NotionPropType.DATE, PROP_SESSION to NotionPropType.TEXT,
            PROP_COUNT to NotionPropType.NUMBER, PROP_UPDATED to NotionPropType.DATE,
        )
        private val COLUMNS = listOf(
            PROP_DATE to "DATE", PROP_CHARACTER to "RICH_TEXT", PROP_LLM to "RICH_TEXT",
            PROP_SESSION to "RICH_TEXT", PROP_COUNT to "NUMBER", PROP_UPDATED to "DATE",
        )
        private val ISO_OFFSET = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
        /** `<view url="view://ID">`; older Notion output wrote it as `<view url="{{view://ID}}">`, so the braces are optional. */
        private val VIEW = Regex("(?m)^<view url=\"(?:\\{\\{)?view://([0-9a-fA-F-]{32,36})(?:\\}\\})?\">$")
        private val ADD = COLUMNS.joinToString("|") { (n, t) -> "ADD COLUMN \"$n\" $t" }
        private val SAFE_STATEMENT = Regex("^($ADD)(; ($ADD))*$")

        /** True when [a] and [b] share the database id or any data-source id (in either role). */
        fun sharesIds(a: DatabaseInfo, b: DatabaseInfo): Boolean {
            val ids = a.dataSourceIds.toHashSet().apply { add(a.databaseId) }
            return b.databaseId in ids || b.dataSourceIds.any { it in ids }
        }

        /** Hard guard for the app's DDL: only `ADD COLUMN` of the six backup columns with their exact types. */
        fun isSafeStatement(s: String): Boolean = SAFE_STATEMENT.matches(s)
    }
}
