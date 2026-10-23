package uk.nordtek.characterchat.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads a Notion MCP `notion-fetch` response for a database / data source.
 *
 * Assumed format (NOT verified against a live server; see docs/superpowers/manual-checks.md, Task 16B):
 * - fetching a DATABASE prints one `<data-source url="collection://<uuid>">` tag per data source (the url may be
 *   wrapped in `{{…}}`);
 * - fetching `collection://<uuid>` prints the schema either as JSON (a `<data-source-state>` block holding
 *   `{"schema": {name: {"type": …}}}`, or the whole response being such an object) and/or as one `<sqlite-table>`
 *   block holding a `CREATE TABLE` statement whose columns are quoted property names with SQLite types and `--`
 *   comments, or Notion DDL types (`TITLE`, `RICH_TEXT`, `DATE`, `RELATION(…)`, …).
 *
 * Hardening (as [NotionFetchParser]): only the structured header — text before the first `<content>`,
 * `<properties>` or `<rows>` — is read, so row / page body text cannot forge structure; a schema block must occur
 * exactly once; data-source tags must be clean `name="value"` attribute lists with exactly one url. Anything
 * unexpected in [schema] throws [NotionWriteException] PERMANENT (fail closed).
 */
object NotionSchemaParser {
    data class Schema(val titleProperty: String, val properties: Map<String, NotionPropType>)

    const val UNREADABLE = "データベースの構造を読み取れませんでした"

    private const val MAX_INPUT = 4_000_000
    private const val MAX_PROPERTIES = 500
    private val BODY_START = Regex("<\\s*(content|properties|rows)\\b", RegexOption.IGNORE_CASE)
    private val DATA_SOURCE_TAG =
        Regex("<\\s*data-source((?:\\s+[A-Za-z_][-A-Za-z0-9_:.]*\\s*=\\s*\"[^\"<>]*\")*)\\s*/?\\s*>", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("\\s*([A-Za-z_][-A-Za-z0-9_:.]*)\\s*=\\s*\"([^\"]*)\"")
    private val TAG_END = Regex("\\s*/?\\s*")
    private val CURLY = Regex("^\\{\\{(.*)\\}\\}$")

    private fun block(name: String) = Regex("<\\s*$name\\s*>", RegexOption.IGNORE_CASE) to
        Regex("<\\s*/\\s*$name\\s*>", RegexOption.IGNORE_CASE)
    private val STATE = block("data-source-state")
    private val SQLITE = block("sqlite-table")
    private val CREATE = Regex("\\bCREATE\\s+TABLE\\b", RegexOption.IGNORE_CASE)

    // ---------------------------------------------------------------- data sources

    /** Normalized 32-hex ids of the data sources listed in the header, distinct and in order (may be empty). */
    fun dataSourceIds(fetchOutput: String): List<String> {
        val header = header(fetchOutput) ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (m in DATA_SOURCE_TAG.findAll(header)) {
            val url = singleUrl(m.groupValues[1]) ?: continue
            val u = (CURLY.matchEntire(url.trim())?.groupValues?.get(1) ?: url).trim()
            if (!u.lowercase().startsWith("collection://")) continue
            NotionIds.normalize(u)?.let { out += it }
        }
        return out.toList()
    }

    private fun singleUrl(attrs: String): String? {
        var pos = 0
        val urls = ArrayList<String>()
        while (true) {
            val m = ATTR.matchAt(attrs, pos) ?: break
            if (m.groupValues[1].equals("url", ignoreCase = true)) urls += m.groupValues[2]
            pos = m.range.last + 1
        }
        if (!TAG_END.matches(attrs.substring(pos))) return null
        return urls.singleOrNull()
    }

    // ---------------------------------------------------------------- schema

    /** The data source's title property and property types; throws PERMANENT [NotionWriteException] when unreadable. */
    fun schema(fetchOutput: String): Schema {
        val result = try {
            parseSchema(fetchOutput)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null
        }
        return result ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, UNREADABLE)
    }

    private fun parseSchema(raw: String): Schema? {
        if (raw.length > MAX_INPUT) return null
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("{")) {
            val obj = Json.parseToJsonElement(trimmed) as? JsonObject ?: return null
            val text = obj["text"]
            if (text == null) return fromJson(obj)
            if (text !is JsonPrimitive || !text.isString) return null
        }
        val header = header(raw) ?: return null
        singleBlock(header, STATE)?.let { state ->
            val json = try {
                Json.parseToJsonElement(state.trim()) as? JsonObject
            } catch (_: Exception) {
                null
            }
            json?.let(::fromJson)?.let { return it }
        }
        return singleBlock(header, SQLITE)?.let(::fromCreateTable)
    }

    /** Text before the body (after unwrapping a JSON `{"text": …}` envelope), or null. */
    private fun header(raw: String): String? {
        if (raw.length > MAX_INPUT) return null
        val text = unwrap(raw) ?: return null
        return BODY_START.find(text)?.let { text.substring(0, it.range.first) } ?: text
    }

    private fun unwrap(raw: String): String? {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return raw
        val obj = try {
            Json.parseToJsonElement(trimmed) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val t = obj["text"] as? JsonPrimitive ?: return null
        return if (t.isString) t.content else null
    }

    /** Content of the block named by [tags]; null when absent; throws when present more than once (forgery). */
    private fun singleBlock(header: String, tags: Pair<Regex, Regex>): String? {
        val opens = tags.first.findAll(header).toList()
        val closes = tags.second.findAll(header).toList()
        if (opens.isEmpty() && closes.isEmpty()) return null
        require(opens.size == 1 && closes.size == 1) { "ambiguous block" }
        val start = opens[0].range.last + 1
        val end = closes[0].range.first
        require(end >= start) { "bad block" }
        return header.substring(start, end)
    }

    // ---------------------------------------------------------------- JSON form

    private fun fromJson(obj: JsonObject): Schema? {
        val map = (obj["schema"] as? JsonObject) ?: (obj["properties"] as? JsonObject) ?: obj
        if (map.isEmpty() || map.size > MAX_PROPERTIES) return null
        val props = LinkedHashMap<String, NotionPropType>()
        for ((name, v) in map) {
            val typeName = typeNameOf(v) ?: return null
            if (name.isBlank()) return null
            props[name] = typeOf(typeName)
        }
        return withTitle(props)
    }

    private fun typeNameOf(v: JsonElement): String? = when {
        v is JsonPrimitive && v.isString -> v.content
        v is JsonObject -> (v["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        else -> null
    }

    // ---------------------------------------------------------------- CREATE TABLE form

    private val QUOTED_COLUMN = Regex("^\"((?:[^\"]|\"\")+)\"\\s*([A-Za-z_]+)?")
    private val BARE_COLUMN = Regex("^([A-Za-z_][A-Za-z0-9_]*)\\s+([A-Za-z_]+)")
    private val SKIP_BARE = setOf("url", "createdtime", "id", "primary", "unique", "check", "foreign", "constraint")
    private val EXPANDED = Regex("^(date|place):(.+):([A-Za-z_]+)$", RegexOption.IGNORE_CASE)
    private val USER_DEFINED = Regex("^userDefined:(.+)$", RegexOption.IGNORE_CASE)
    private val QUOTED_TEXT = Regex("\"[^\"]*\"|'[^']*'|\\[[^\\]]*]")

    private fun fromCreateTable(block: String): Schema? {
        val create = CREATE.find(block) ?: return null
        val open = block.indexOf('(', create.range.last)
        if (open < 0) return null
        val body = block.substring(open + 1)
        val props = LinkedHashMap<String, NotionPropType>()
        for (rawLine in splitColumns(body)) {
            val (def, comment) = rawLine
            val line = def.trim().trimEnd(',').trim()
            if (line.isEmpty() || line == ")" || line == ");") continue
            val q = QUOTED_COLUMN.find(line)
            val (column, sqlType) = if (q != null) {
                q.groupValues[1].replace("\"\"", "\"") to q.groupValues[2]
            } else {
                val b = BARE_COLUMN.find(line) ?: continue
                if (b.groupValues[1].lowercase() in SKIP_BARE) continue
                b.groupValues[1] to b.groupValues[2]
            }
            val expanded = EXPANDED.find(column)
            val (name, type) = when {
                expanded != null && expanded.groupValues[1].equals("date", true) -> expanded.groupValues[2] to NotionPropType.DATE
                expanded != null -> expanded.groupValues[2] to NotionPropType.OTHER
                else -> (USER_DEFINED.find(column)?.groupValues?.get(1) ?: column) to columnType(sqlType, comment)
            }
            if (name.isBlank()) return null
            val prev = props[name]
            if (prev != null && prev != type) return null
            props[name] = type
            if (props.size > MAX_PROPERTIES) return null
        }
        return withTitle(props)
    }

    /**
     * Splits the column list into (definition, comment) pairs: commas and newlines outside quotes separate
     * definitions; `--` starts a comment that runs to the end of the line. Stops at the closing parenthesis.
     */
    private fun splitColumns(body: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val def = StringBuilder()
        var depth = 0
        var i = 0
        var lastFlushed = -1
        fun flush(comment: String = "") {
            if (def.isNotBlank()) {
                out += def.toString() to comment
                lastFlushed = out.size - 1
            } else if (comment.isNotEmpty() && lastFlushed >= 0 && out[lastFlushed].second.isEmpty()) {
                // comment after the separating comma belongs to the previous column
                out[lastFlushed] = out[lastFlushed].first to comment
            }
            def.clear()
        }
        while (i < body.length) {
            val c = body[i]
            when {
                c == '"' || c == '\'' -> {
                    val end = closingQuote(body, i)
                    def.append(body, i, end + 1)
                    i = end
                }
                c == '-' && body.startsWith("--", i) -> {
                    val eol = body.indexOf('\n', i).let { if (it < 0) body.length else it }
                    flush(body.substring(i + 2, eol).trim())
                    lastFlushed = -1
                    i = eol
                }
                c == '(' -> { depth++; def.append(c) }
                c == ')' -> {
                    if (depth == 0) { flush(); return out }
                    depth--
                    def.append(c)
                }
                (c == ',' && depth == 0) -> {
                    flush()
                }
                c == '\n' -> {
                    if (def.isNotBlank()) flush()
                    lastFlushed = -1
                }
                else -> def.append(c)
            }
            i++
        }
        flush()
        return out
    }

    /** Index of the quote closing the one at [start] (`""` / `''` are escapes); the last index when unclosed. */
    private fun closingQuote(s: String, start: Int): Int {
        val q = s[start]
        var i = start + 1
        while (i < s.length) {
            if (s[i] == q) {
                if (i + 1 < s.length && s[i + 1] == q) { i += 2; continue }
                return i
            }
            i++
        }
        return s.length - 1
    }

    private fun columnType(sqlType: String, comment: String): NotionPropType {
        val direct = typeOf(sqlType)
        if (direct != NotionPropType.OTHER && direct != NotionPropType.TEXT) return direct
        if (sqlType.equals("RICH_TEXT", true)) return NotionPropType.TEXT
        val c = comment.lowercase()
        if ("__yes__" in c || "checkbox" in c) return NotionPropType.CHECKBOX
        val bare = QUOTED_TEXT.replace(c, " ")
        return when {
            Regex("\\btitle\\b").containsMatchIn(bare) -> NotionPropType.TITLE
            Regex("\\b(user|users|people|person)\\b").containsMatchIn(bare) -> NotionPropType.PEOPLE
            Regex("\\bfiles?\\b").containsMatchIn(bare) -> NotionPropType.FILES
            Regex("\\brelation\\b|\\bpage urls?\\b").containsMatchIn(bare) -> NotionPropType.RELATION
            Regex("\\brollup\\b").containsMatchIn(bare) -> NotionPropType.ROLLUP
            Regex("\\bformula\\b").containsMatchIn(bare) -> NotionPropType.FORMULA
            Regex("\\bstatus\\b").containsMatchIn(bare) -> NotionPropType.STATUS
            Regex("\\bmulti[-_ ]?select\\b|\\bany of\\b").containsMatchIn(bare) -> NotionPropType.MULTI_SELECT
            Regex("\\bselect\\b|\\bone of\\b").containsMatchIn(bare) -> NotionPropType.SELECT
            Regex("\\bemail\\b").containsMatchIn(bare) -> NotionPropType.EMAIL
            Regex("\\bphone\\b").containsMatchIn(bare) -> NotionPropType.PHONE
            sqlType.uppercase() in setOf("INTEGER", "REAL", "FLOAT", "DOUBLE", "NUMERIC") -> NotionPropType.NUMBER
            sqlType.equals("TEXT", true) || sqlType.isEmpty() -> NotionPropType.TEXT
            else -> NotionPropType.OTHER
        }
    }

    // ---------------------------------------------------------------- shared

    private fun withTitle(props: Map<String, NotionPropType>): Schema? {
        if (props.isEmpty()) return null
        val title = props.filterValues { it == NotionPropType.TITLE }.keys.singleOrNull() ?: return null
        return Schema(title, props)
    }

    /** Notion API type names and DDL type names to [NotionPropType]; unknown -> OTHER. */
    internal fun typeOf(raw: String): NotionPropType = when (raw.trim().lowercase().replace('-', '_').replace(' ', '_')) {
        "title" -> NotionPropType.TITLE
        "rich_text", "text" -> NotionPropType.TEXT
        "date" -> NotionPropType.DATE
        "select" -> NotionPropType.SELECT
        "multi_select" -> NotionPropType.MULTI_SELECT
        "number" -> NotionPropType.NUMBER
        "checkbox" -> NotionPropType.CHECKBOX
        "url" -> NotionPropType.URL
        "email" -> NotionPropType.EMAIL
        "phone_number", "phone" -> NotionPropType.PHONE
        "people", "person" -> NotionPropType.PEOPLE
        "files", "file" -> NotionPropType.FILES
        "relation" -> NotionPropType.RELATION
        "rollup" -> NotionPropType.ROLLUP
        "formula" -> NotionPropType.FORMULA
        "status" -> NotionPropType.STATUS
        "unique_id", "auto_increment_id" -> NotionPropType.UNIQUE_ID
        "created_time" -> NotionPropType.CREATED_TIME
        "last_edited_time" -> NotionPropType.LAST_EDITED_TIME
        else -> NotionPropType.OTHER
    }
}
