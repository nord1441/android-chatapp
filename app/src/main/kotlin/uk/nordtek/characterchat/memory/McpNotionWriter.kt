package uk.nordtek.characterchat.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import uk.nordtek.characterchat.mcp.ToolHost
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The app's own Notion writes (spec §10), via the Notion MCP server's tools.
 *
 * - [createSessionPage] / [appendSummary] go through [policyHost] (the [PolicyToolHost] the LLM uses), so the app is
 *   held to the same scope rules; every string sent is (re-)neutralized with [NotionText] (idempotent).
 * - [ensureDatabaseProperties] is app-initiated and deliberately bypasses the LLM policy (R6): it calls
 *   `notion-update-data-source` on [rawHost] with a statement composed ONLY of constants and checked by
 *   [isSafeStatement] before sending; the data source id comes from Notion's own schema output.
 *
 * Every failure is a [NotionWriteException] (mapping in [NotionToolCall]); caller cancellation propagates.
 * [clock] is kept for parity with the other memory classes (all times are passed in explicitly).
 */
class McpNotionWriter(
    private val policyHost: ToolHost,
    private val rawHost: ToolHost,
    serverId: String,
    private val info: NotionDatabaseInfoProvider,
    @Suppress("unused") private val clock: Clock,
    private val callTimeout: Duration = 60.seconds,
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** The CURRENT configured dedicated database (null = no restriction, used by unit tests of the bare writer). */
    private val currentDatabaseId: (() -> String?)? = null,
    /** The database the app recorded for a page (null = unknown), to reject appends to pages of a previous database. */
    private val pageDatabaseOf: suspend (pageId: String) -> String? = { null },
) : NotionWriter {
    private val createTool = "${serverId}__notion-create-pages"
    private val updateTool = "${serverId}__notion-update-page"
    private val ddlTool = "${serverId}__notion-update-data-source"

    override suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant): String {
        // A CREATE queued before the user switched databases must not touch (or fetch) the old database.
        currentDatabaseId?.let { current ->
            val wanted = NotionIds.normalize(databaseId)
            if (wanted == null || current()?.let { NotionIds.normalize(it) } != wanted) throw databaseChanged()
        }
        val db = info.get(databaseId)
        val props = buildJsonObject {
            put(db.titleProperty, NotionText.title(title))
            if (db.properties[PROP_DATE] == NotionPropType.DATE && db.titleProperty != PROP_DATE) {
                put("date:$PROP_DATE:start", ISO_OFFSET.format(startedAt.atZone(zone)))
                put("date:$PROP_DATE:is_datetime", 1)
            }
            for ((name, value) in listOf(PROP_CHARACTER to characterName, PROP_LLM to llmLabel)) {
                if (name != db.titleProperty && db.properties[name] in TEXTLIKE) put(name, NotionText.title(value))
            }
        }
        val args = buildJsonObject {
            put("pages", buildJsonArray { add(buildJsonObject { put("properties", props) }) })
            putJsonObject("parent") {
                val ds = db.dataSourceIds.firstOrNull()
                if (ds != null) put("data_source_id", NotionIds.dashed(ds)) else put("database_id", NotionIds.dashed(db.databaseId))
            }
            put("allow_async", false)
        }
        val out = NotionToolCall.call(policyHost, createTool, args.toString(), callTimeout)
        val id = pageIdFrom(out)
        if (id == null || id == db.databaseId || id in db.dataSourceIds) {
            throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "ページIDを取得できませんでした")
        }
        return id
    }

    override suspend fun appendSummary(pageId: String, text: String, at: Instant) {
        val id = NotionIds.normalize(pageId)
            ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "ページIDが正しくありません")
        // An APPEND to a page the app created in a previous database fails for good (not "unverifiable" -> retried).
        currentDatabaseId?.let { current ->
            val recorded = pageDatabaseOf(id)?.let { NotionIds.normalize(it) }
            if (recorded != null && recorded != current()?.let { NotionIds.normalize(it) }) throw databaseChanged()
        }
        val args = buildJsonObject {
            put("page_id", NotionIds.dashed(id))
            put("command", "insert_content")
            put("content", bullet(text, at))
            putJsonObject("position") { put("type", "end") }
            put("allow_async", false)
        }
        NotionToolCall.call(policyHost, updateTool, args.toString(), callTimeout)
    }

    private fun databaseChanged() = NotionWriteException(NotionWriteException.Kind.PERMANENT, "データベースが変更されました")

    /** `- yyyy-MM-dd HH:mm  first line` with every further non-blank line indented by two spaces (one bullet). */
    private fun bullet(text: String, at: Instant): String {
        val lines = NotionText.summary(text).split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val head = "- ${MINUTE.format(at.atZone(zone))}"
        if (lines.isEmpty()) return head
        return "$head  ${lines[0]}" + lines.drop(1).joinToString("") { "\n  $it" }
    }

    override suspend fun ensureDatabaseProperties(databaseId: String) {
        val db = info.get(databaseId, forceRefresh = true)
        val ds = db.dataSourceIds.firstOrNull()
            ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "データソースを特定できません")
        // Existing columns of another type are left alone (createSessionPage then skips them).
        val missing = REQUIRED.filter { (name, _) -> name !in db.properties }
        if (missing.isEmpty()) return
        val statements = missing.joinToString("; ") { (name, type) -> "ADD COLUMN \"$name\" $type" }
        if (!isSafeStatement(statements)) {
            throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "内部エラー（列の追加）")
        }
        val args = buildJsonObject {
            put("data_source_id", NotionIds.dashed(ds))
            put("statements", statements)
        }
        NotionToolCall.call(rawHost, ddlTool, args.toString(), callTimeout)
        info.get(databaseId, forceRefresh = true)
    }

    companion object {
        const val PROP_DATE = "日時"
        const val PROP_CHARACTER = "キャラ"
        const val PROP_LLM = "LLM"

        private val REQUIRED = listOf(PROP_DATE to "DATE", PROP_CHARACTER to "RICH_TEXT", PROP_LLM to "RICH_TEXT")
        private val TEXTLIKE = setOf(NotionPropType.TEXT, NotionPropType.SELECT)
        private val ISO_OFFSET = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
        private val MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val ADD = "ADD COLUMN \"(日時|キャラ|LLM)\" (DATE|RICH_TEXT)"
        private val SAFE_STATEMENT = Regex("^($ADD)(; $ADD)*$")
        private val NOTION_URL = Regex("https://(?:[a-z0-9-]+\\.)*notion\\.(?:so|site)/[^\\s\"'<>)\\]}]*", RegexOption.IGNORE_CASE)

        /** True when [info] already has every column the app writes (no schema change needed). */
        fun hasRequiredColumns(info: DatabaseInfo): Boolean = REQUIRED.all { (name, _) -> name in info.properties }

        /** Hard guard for the app's DDL: only `ADD COLUMN` of the three app columns with their types. */
        fun isSafeStatement(s: String): Boolean = SAFE_STATEMENT.matches(s)

        /**
         * The created page's id from a `notion-create-pages` result: JSON `pages[0].id` / `[0].id` (or their `url`),
         * a `{"text": …}` envelope, else the first notion.so / notion.site URL in the text. Null for an async task
         * or when nothing usable is found.
         */
        fun pageIdFrom(content: String): String? = pageIdFrom(content, depth = 0)

        private fun pageIdFrom(content: String, depth: Int): String? {
            val t = content.trim()
            if (t.startsWith("{") || t.startsWith("[")) {
                val el = try {
                    Json.parseToJsonElement(t)
                } catch (_: Exception) {
                    null
                }
                if (el != null) {
                    val first = when (el) {
                        is JsonArray -> el.firstOrNull()
                        is JsonObject -> (el["pages"] as? JsonArray)?.firstOrNull()
                        else -> null
                    } as? JsonObject
                    if (first != null) return idOf(first)
                    val text = (el as? JsonObject)?.get("text")
                    if (depth == 0 && text is JsonPrimitive && text.isString) return pageIdFrom(text.content, depth + 1)
                    return null // JSON without a page (e.g. an async task): never guess from embedded URLs
                }
            }
            return NOTION_URL.find(t)?.value?.let { NotionIds.normalize(it) }
        }

        private fun idOf(page: JsonObject): String? {
            fun str(e: JsonElement?) = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
            str(page["id"])?.let { return NotionIds.normalize(it) }
            return str(page["url"])?.let { NotionIds.normalize(it) }
        }
    }
}
