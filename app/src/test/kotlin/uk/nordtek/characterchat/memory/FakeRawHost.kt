package uk.nordtek.characterchat.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import uk.nordtek.characterchat.llm.ToolDef
import uk.nordtek.characterchat.mcp.ToolHost
import uk.nordtek.characterchat.mcp.ToolResult
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Records every call that reaches the (raw, unwrapped) hub and answers from [handler]. */
class FakeRawHost(var handler: suspend (name: String, args: JsonObject) -> ToolResult = { _, _ -> ToolResult("ok", false) }) : ToolHost {
    data class Call(val name: String, val args: JsonObject)

    val calls = mutableListOf<Call>()

    override suspend fun listTools(): List<ToolDef> = emptyList()

    override suspend fun call(name: String, argsJson: String): ToolResult {
        val args = Json.parseToJsonElement(argsJson).jsonObject
        calls += Call(name, args)
        return handler(name, args)
    }

    fun named(bare: String) = calls.filter { it.name.endsWith("__$bare") }
}

class MutableClock(var now: Instant, private val zoneId: ZoneId = ZoneOffset.UTC) : Clock() {
    override fun getZone(): ZoneId = zoneId
    override fun withZone(zone: ZoneId): Clock = MutableClock(now, zone)
    override fun instant(): Instant = now
}

/** Schema with every column the app writes plus denied-typed ones. */
val FULL_SCHEMA = """
    <data-source url="{{collection://${NotionSchemaParserTest.DS_DASHED}}">
    <data-source-state>
    {"schema":{"名前":{"type":"title"},"日時":{"type":"date"},"キャラ":{"type":"rich_text"},"LLM":{"type":"rich_text"},
     "担当":{"type":"person"},"関連":{"type":"relation"},"メモ":{"type":"rich_text"}}}
    </data-source-state>
    </data-source>
""".trimIndent()

/** A scripted Notion world over [FakeRawHost]: one database with one data source, and pages with known parents. */
class FakeNotion(
    val serverId: String = "notion1",
    var schemaOutput: String = FULL_SCHEMA,
    var dbOutput: String = NotionSchemaParserTest.DB_FETCH,
) {
    /** page id (32 hex) -> parent url as notion-fetch would print it */
    val parents = mutableMapOf<String, String>()
    var nextPage = 1
    /** Overrides any tool; return null to fall through to the default behaviour. */
    var override: suspend (bare: String, args: JsonObject) -> ToolResult? = { _, _ -> null }

    val host = FakeRawHost { name, args ->
        val bare = name.removePrefix("${serverId}__")
        override(bare, args) ?: when (bare) {
            "notion-fetch" -> fetch(args["id"]!!.jsonPrimitive.content)
            "notion-create-pages" -> {
                val id = "%032x".format(0xabc000 + nextPage++)
                parents[id] = "collection://${NotionSchemaParserTest.DS_DASHED}"
                ToolResult("""{"pages":[{"id":"${NotionIds.dashed(id)}","url":"https://www.notion.so/$id"}]}""", false)
            }
            "notion-update-page" -> ToolResult("""{"page_id":"${args["page_id"]!!.jsonPrimitive.content}"}""", false)
            "notion-update-data-source" -> ToolResult("ok", false)
            else -> ToolResult("未知のツールです", true)
        }
    }

    fun fetch(id: String): ToolResult {
        val n = NotionIds.normalize(id) ?: return ToolResult("invalid id", true)
        return when {
            id.startsWith("collection://") && n == NotionSchemaParserTest.DS -> ToolResult(schemaOutput, false)
            n == NotionSchemaParserTest.DB -> ToolResult(dbOutput, false)
            n in parents -> ToolResult(
                "<page url=\"https://www.notion.so/$n\">\n<ancestor-path>\n<parent-data-source url=\"${parents[n]}\" title=\"t\"/>\n</ancestor-path>\n<properties>{}</properties>\n<content>x</content>\n</page>",
                false,
            )
            else -> ToolResult("Could not find page with ID: $n", true)
        }
    }
}
