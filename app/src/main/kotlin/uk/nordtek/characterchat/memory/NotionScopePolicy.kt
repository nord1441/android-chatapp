package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import uk.nordtek.characterchat.mcp.DenyCode

sealed interface Verdict {
    /** Allowed; forward exactly [argsJson] (re-serialized from what was audited, possibly rewritten). */
    data class Allow(val argsJson: String) : Verdict

    /** Refused; [reason] is short Japanese text safe to show to the LLM and the user. */
    data class Deny(val reason: String, val code: DenyCode = DenyCode.POLICY) : Verdict
}

/**
 * The app-side security boundary for the Notion MCP server (spec §8 ツール権限ポリシー): the LLM may only
 * search/view, create pages and update pages inside the dedicated database. Everything is fail-closed:
 * unknown tools, unknown argument keys, malformed JSON, unresolvable parents and internal errors all deny.
 *
 * Tool names here are BARE Notion tool names (no hub prefix). Ids handed to [parentOf] and
 * [isKnownInScope] are normalized 32-hex ids. [dataSourceIds] returns the dedicated database's data source
 * ids (`collection://<uuid>` or bare uuid).
 */
class NotionScopePolicy(
    private val databaseIdProvider: suspend () -> String?,
    private val parentOf: suspend (pageId: String) -> String?,
    private val dataSourceIds: suspend () -> Set<String> = { emptySet() },
    private val isKnownInScope: suspend (pageId: String) -> Boolean = { false },
    private val deniedPropertyNames: suspend () -> Set<String> = { emptySet() },
) {
    /** Fixed dedicated database (the Task 15 form). */
    constructor(
        databaseId: String,
        parentOf: suspend (pageId: String) -> String?,
        dataSourceIds: suspend () -> Set<String> = { emptySet() },
        isKnownInScope: suspend (pageId: String) -> Boolean = { false },
        deniedPropertyNames: suspend () -> Set<String> = { emptySet() },
    ) : this({ databaseId }, parentOf, dataSourceIds, isKnownInScope, deniedPropertyNames)

    fun isExposed(toolName: String): Boolean = toolName in EXPOSED

    suspend fun audit(toolName: String, argsJson: String): Verdict = try {
        auditUnchecked(toolName, argsJson)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Verdict.Deny(GENERIC, DenyCode.UNVERIFIED)
    } catch (_: StackOverflowError) {
        Verdict.Deny(GENERIC, DenyCode.UNVERIFIED)
    }

    private suspend fun auditUnchecked(toolName: String, argsJson: String): Verdict {
        if (!isExposed(toolName)) return Verdict.Deny("このツールは使用できません（${safe(toolName)}）")
        // Read per call: the user can change (or clear) the dedicated database at any time.
        val db = databaseIdProvider()?.let { NotionIds.normalize(it) } ?: return Verdict.Deny("専用データベースが設定されていません")
        if (argsJson.length > MAX_ARGS_CHARS || nestingDepth(argsJson) > MAX_DEPTH) return Verdict.Deny(BAD_ARGS)
        val args = try {
            Json.parseToJsonElement(argsJson) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return Verdict.Deny(BAD_ARGS)
        return when (toolName) {
            "notion-search" -> search(args)
            "notion-fetch" -> fetch(args, db)
            "notion-create-pages" -> create(args, db)
            "notion-update-page" -> update(args, db)
            else -> Verdict.Deny(GENERIC, DenyCode.UNVERIFIED)
        }
    }

    // ---------------------------------------------------------------- search

    private suspend fun search(args: JsonObject): Verdict {
        unknownKey(args, SEARCH_KEYS)?.let { return it }
        val query = args.string("query") ?: return Verdict.Deny(BAD_ARGS)
        val queryType = args["query_type"]
        if (queryType != null && (queryType as? JsonPrimitive)?.takeIf { it.isString }?.content != "internal") {
            return Verdict.Deny("ユーザー検索は使用できません")
        }
        for (k in listOf("page_size", "max_highlight_length")) if (k in args && !isNumber(args[k])) return Verdict.Deny(BAD_ARGS)
        if ("instructions_version" in args && args.string("instructions_version") == null) return Verdict.Deny(BAD_ARGS)
        val ds = dataSourceIds().map { NotionIds.normalize(it) }
        if (ds.any { it == null } || ds.toSet().size != 1) return Verdict.Deny("検索範囲（専用データベース）を特定できません")
        val out = LinkedHashMap<String, JsonElement>()
        out["query"] = JsonPrimitive(query)
        if (queryType != null) out["query_type"] = queryType
        out["data_source_url"] = JsonPrimitive(COLLECTION + NotionIds.dashed(ds.single()!!))
        for (k in listOf("page_size", "max_highlight_length", "instructions_version")) args[k]?.let { out[k] = it }
        return Verdict.Allow(JsonObject(out).toString())
    }

    // ---------------------------------------------------------------- fetch

    private suspend fun fetch(args: JsonObject, db: String): Verdict {
        unknownKey(args, FETCH_KEYS)?.let { return it }
        for ((k, v) in args) if (k != "id" && k != "instructions_version" && v !is JsonPrimitive) return Verdict.Deny(BAD_ARGS)
        if ("instructions_version" in args && args.string("instructions_version") == null) return Verdict.Deny(BAD_ARGS)
        val raw = args.string("id")?.trim() ?: return Verdict.Deny(BAD_ARGS)
        val lower = raw.lowercase()
        val id: String = when {
            lower.startsWith(DOCS) -> {
                if (!DOCS_ID.matches(raw)) return Verdict.Deny(BAD_ARGS)
                raw
            }
            lower.isEmpty() || lower == "memory" || lower.startsWith("view://") -> return Verdict.Deny(PAGE_UNAVAILABLE)
            lower.startsWith(COLLECTION) -> {
                val n = NotionIds.normalize(raw) ?: return Verdict.Deny(BAD_ARGS)
                if (n !in allowedParents(db)) return Verdict.Deny(PAGE_UNAVAILABLE)
                COLLECTION + NotionIds.dashed(n)
            }
            else -> {
                val n = NotionIds.normalize(raw) ?: return Verdict.Deny(BAD_ARGS)
                if (n !in allowedParents(db)) pageScope(n, db)?.let { return it }
                NotionIds.dashed(n)
            }
        }
        // Comments are out of policy: never ask for discussions.
        return Verdict.Allow(JsonObject(args - "include_discussions" + ("id" to JsonPrimitive(id))).toString())
    }

    // ---------------------------------------------------------------- create

    private suspend fun create(args: JsonObject, db: String): Verdict {
        if ("creation_mode" in args) return Verdict.Deny("下書きページは作成できません")
        unknownKey(args, CREATE_KEYS)?.let { return it }
        if ("allow_async" in args && !isBoolean(args["allow_async"])) return Verdict.Deny(BAD_ARGS)
        if ("instructions_version" in args && args.string("instructions_version") == null) return Verdict.Deny(BAD_ARGS)

        val pages = args["pages"] as? JsonArray ?: return Verdict.Deny(BAD_ARGS)
        if (pages.isEmpty()) return Verdict.Deny(BAD_ARGS)
        if (pages.size > MAX_PAGES) return Verdict.Deny("一度に作成できるページは${MAX_PAGES}件までです")
        for (p in pages) checkNewPage(p)?.let { return it }

        val parent = args["parent"] as? JsonObject ?: return Verdict.Deny(CREATE_PARENT)
        if (parent.keys.any { it !in PARENT_KEYS }) return Verdict.Deny(CREATE_PARENT)
        val idKeys = parent.keys.filter { it != "type" }
        if (idKeys.size != 1) return Verdict.Deny(CREATE_PARENT)
        val kind = idKeys.single()
        if ("type" in parent && parent.string("type") != kind) return Verdict.Deny(CREATE_PARENT)
        val n = parent.string(kind)?.let { NotionIds.normalize(it) } ?: return Verdict.Deny(CREATE_PARENT)
        if (n !in allowedParents(db)) return Verdict.Deny(CREATE_PARENT)
        val canonical = JsonObject(mapOf("type" to JsonPrimitive(kind), kind to JsonPrimitive(NotionIds.dashed(n))))
        return Verdict.Allow(JsonObject(args + ("parent" to canonical)).toString())
    }

    private suspend fun checkNewPage(el: JsonElement): Verdict? {
        val page = el as? JsonObject ?: return Verdict.Deny(BAD_ARGS)
        if ("template_id" in page) return Verdict.Deny("テンプレートは使用できません")
        if ("is_skill" in page && (page["is_skill"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull != false) {
            return Verdict.Deny("スキルページは作成できません")
        }
        unknownKey(page, PAGE_KEYS)?.let { return it }
        if ("properties" in page) checkProperties(page["properties"])?.let { return it }
        if ("content" in page) checkContent(page["content"])?.let { return it }
        if ("icon" in page) checkIcon(page["icon"])?.let { return it }
        if ("cover" in page) checkCover(page["cover"])?.let { return it }
        if ("preserve_internal_links" in page && !isBoolean(page["preserve_internal_links"])) return Verdict.Deny(BAD_ARGS)
        return null
    }

    // ---------------------------------------------------------------- update

    private suspend fun update(args: JsonObject, db: String): Verdict {
        // content_updates (update_content) is denied outright: replace semantics let clean fragments assemble tags.
        for (k in listOf("is_skill", "template_id", "verification_status", "verification_expiry_days", "content_updates")) {
            if (k in args) return Verdict.Deny("この更新方法は使用できません")
        }
        unknownKey(args, UPDATE_KEYS)?.let { return it }
        val command = args.string("command")
        if (command !in UPDATE_COMMANDS) return Verdict.Deny("この更新方法は使用できません")
        if ("properties" in args) checkProperties(args["properties"])?.let { return it }
        if ("content" in args) checkContent(args["content"])?.let { return it }
        if ("position" in args && !isStartOrEnd(args["position"])) return Verdict.Deny("挿入位置は先頭か末尾のみ指定できます")
        if ("icon" in args) checkIcon(args["icon"])?.let { return it }
        if ("cover" in args) checkCover(args["cover"])?.let { return it }
        if ("allow_async" in args && !isBoolean(args["allow_async"])) return Verdict.Deny(BAD_ARGS)
        if ("instructions_version" in args && args.string("instructions_version") == null) return Verdict.Deny(BAD_ARGS)

        val n = args.string("page_id")?.let { NotionIds.normalize(it) } ?: return Verdict.Deny(BAD_ARGS)
        if (n in allowedParents(db)) return Verdict.Deny(PAGE_UNAVAILABLE)
        pageScope(n, db)?.let { return it }
        val out = LinkedHashMap<String, JsonElement>(args)
        out.remove("allow_deleting_content")
        out["page_id"] = JsonPrimitive(NotionIds.dashed(n))
        return Verdict.Allow(JsonObject(out).toString())
    }

    // ---------------------------------------------------------------- shared checks

    private suspend fun allowedParents(db: String): Set<String> =
        dataSourceIds().mapNotNullTo(linkedSetOf(db)) { NotionIds.normalize(it) }

    /** Null when the page [id32] is directly inside the dedicated database, otherwise the Deny verdict. */
    private suspend fun pageScope(id32: String, db: String): Verdict? {
        if (guarded { isKnownInScope(id32) } == true) return null
        val parent = guarded { parentOf(id32) }?.let { NotionIds.normalize(it) }
            ?: return Verdict.Deny(PAGE_UNAVAILABLE, DenyCode.UNVERIFIED)
        return if (parent in allowedParents(db)) null else Verdict.Deny(PAGE_UNAVAILABLE)
    }

    private suspend fun <T> guarded(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun checkProperties(el: JsonElement?): Verdict? {
        val props = el as? JsonObject ?: return Verdict.Deny(BAD_ARGS)
        if (props.keys.any { PARENT_LIKE.matches(it) }) return Verdict.Deny("親の変更は許可されていません")
        for (v in props.values) checkPropertyValue(v)?.let { return it }
        if (props.isNotEmpty()) checkPropertyNames(props.keys)?.let { return it }
        return null
    }

    /**
     * People / files / relation / rollup properties of the dedicated DB (from its schema) may not be written by the
     * LLM. A key names its property directly or through the expanded forms `date:NAME:start|end|is_datetime`,
     * `place:NAME:…` and `userDefined:NAME`. If the denied set cannot be determined, deny (fail closed).
     */
    private suspend fun checkPropertyNames(keys: Set<String>): Verdict? {
        val denied = guarded { deniedPropertyNames() }?.map(::propertyKey)?.toSet()
            ?: return Verdict.Deny("プロパティの種類を確認できません", DenyCode.UNVERIFIED)
        if (denied.isEmpty()) return null
        for (key in keys) {
            val name = propertyNameOf(key)
            if (propertyKey(key) in denied || propertyKey(name) in denied) {
                return Verdict.Deny("このプロパティは変更できません（${safe(name).take(20)}）")
            }
        }
        return null
    }

    /**
     * Property values: every string goes through [NotionMarkup]; strings or array elements that look like
     * Notion ids, URLs or `scheme://` references (relation / person / link-to-outside attempts) are denied.
     * Property NAMES are checked separately against [deniedPropertyNames] (Task 16B).
     */
    private fun checkPropertyValue(el: JsonElement): Verdict? = when (el) {
        is JsonObject -> el.values.firstNotNullOfOrNull(::checkPropertyValue)
        is JsonArray -> el.firstNotNullOfOrNull { e ->
            if (e is JsonPrimitive && e.isString && NotionIds.normalize(e.content) != null) Verdict.Deny(RELATION)
            else checkPropertyValue(e)
        }
        is JsonPrimitive -> when {
            !el.isString -> null
            looksLikeReference(el.content) -> Verdict.Deny(RELATION)
            else -> NotionMarkup.violation(el.content)?.let { Verdict.Deny(it) }
        }
    }

    /** Every LLM-authored markdown string goes through the [NotionMarkup] allowlist. */
    private fun checkContent(el: JsonElement?): Verdict? {
        val p = el as? JsonPrimitive ?: return Verdict.Deny(BAD_ARGS)
        if (!p.isString) return Verdict.Deny(BAD_ARGS)
        return NotionMarkup.violation(p.content)?.let { Verdict.Deny(it) }
    }

    /** `position` must be exactly `{"type":"start"}` or `{"type":"end"}`. */
    private fun isStartOrEnd(el: JsonElement?): Boolean {
        val o = el as? JsonObject ?: return false
        return o.size == 1 && o.string("type").let { it == "start" || it == "end" }
    }

    /** ID/URL check on the raw, the normalized, and the normalized dash/whitespace-free form. */
    private fun looksLikeReference(s: String): Boolean {
        val n = NotionMarkup.normalized(s)
        return ID_LIKE.containsMatchIn(s) || ID_LIKE.containsMatchIn(n) || ID_LIKE.containsMatchIn(n.replace(DASH_OR_SPACE, ""))
    }

    /** Icons: a single emoji, `:custom:` emoji, `icons/<name>` or "none". URLs (an exfiltration channel) are denied. */
    private fun checkIcon(el: JsonElement?): Verdict? {
        val v = (el as? JsonPrimitive)?.takeIf { it.isString }?.content
        val ok = v != null && (v == "none" || CUSTOM_EMOJI.matches(v) || NOTION_ICON.matches(v) || isSingleEmoji(v))
        return if (ok) null else Verdict.Deny("アイコンは絵文字かNotionのアイコンのみ使用できます")
    }

    /** Covers: only "none" (external cover images are an exfiltration channel). */
    private fun checkCover(el: JsonElement?): Verdict? =
        if ((el as? JsonPrimitive)?.takeIf { it.isString }?.content == "none") null
        else Verdict.Deny("カバー画像は使用できません")

    private fun unknownKey(o: JsonObject, allowed: Set<String>): Verdict? =
        o.keys.firstOrNull { it !in allowed }?.let { Verdict.Deny("許可されていない引数があります（${safe(it)}）") }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun isBoolean(el: JsonElement?): Boolean =
        el is JsonPrimitive && el !is JsonNull && !el.isString && el.booleanOrNull != null

    private fun isNumber(el: JsonElement?): Boolean =
        el is JsonPrimitive && el !is JsonNull && !el.isString && el.booleanOrNull == null && el.doubleOrNull != null

    companion object {
        val EXPOSED: Set<String> = setOf("notion-search", "notion-fetch", "notion-create-pages", "notion-update-page")

        private const val COLLECTION = "collection://"
        private const val DOCS = "notion://docs/"
        private const val MAX_ARGS_CHARS = 2_000_000
        private const val MAX_DEPTH = 64
        private const val MAX_PAGES = 100

        private val SEARCH_KEYS = setOf(
            "query", "query_type", "data_source_url", "page_url", "teamspace_id", "filters", "sort",
            "page_size", "max_highlight_length", "instructions_version",
        )
        private val FETCH_KEYS = setOf("id", "include_discussions", "include_file_urls", "include_transcript", "instructions_version")
        private val CREATE_KEYS = setOf("pages", "parent", "allow_async", "instructions_version")
        private val PAGE_KEYS = setOf("properties", "content", "icon", "cover", "preserve_internal_links", "is_skill")
        private val PARENT_KEYS = setOf("type", "database_id", "data_source_id")
        private val UPDATE_KEYS = setOf(
            "page_id", "command", "properties", "content", "position",
            "icon", "cover", "allow_async", "instructions_version", "allow_deleting_content",
        )
        private val DASH_OR_SPACE = Regex("[\\s\\p{Pd}]")
        private val UPDATE_COMMANDS = setOf("update_properties", "insert_content")
        /** Values that reference Notion objects or users (relation / person attempts). */
        private val ID_LIKE = Regex(
            "[0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|notion\\.(?:so|site)|[a-z]+://",
            RegexOption.IGNORE_CASE,
        )

        private val DOCS_ID = Regex("notion://docs/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")
        private val PARENT_LIKE = Regex("\\s*parent(?:[\\s_-]*id)?\\s*", RegexOption.IGNORE_CASE)
        private val CUSTOM_EMOJI = Regex(":[A-Za-z0-9_-]{1,64}:")
        private val NOTION_ICON = Regex("icons/[A-Za-z0-9_-]{1,64}(?:\\.svg)?")

        /** Deny reason for internal errors (also used by PolicyToolHost); writers treat it as TRANSIENT. */
        const val GENERIC_REASON = "安全性を確認できませんでした"
        private const val GENERIC = GENERIC_REASON
        private const val BAD_ARGS = "引数の形式が正しくありません"
        /**
         * The ONE text for every page-level refusal (page outside the dedicated DB, unknown, or not resolvable), so the
         * wording is no existence oracle. The retry classification lives in [DenyCode], not in this text.
         */
        const val PAGE_UNAVAILABLE = "このページは操作できません（専用データベース内のページとして確認できませんでした）"
        private const val RELATION = "プロパティにページ・ユーザーへの参照やURLは使用できません"
        private const val CREATE_PARENT = "ページは専用データベースの中にのみ作成できます"

        /** One emoji grapheme: a symbol / regional-indicator pair, plus modifiers, VS, keycap, tags and ZWJ joins. */
        internal fun isSingleEmoji(s: String): Boolean {
            if (s.isEmpty() || s.length > 32) return false
            val cps = s.codePoints().toArray()
            val first = cps[0]
            val regional = first in 0x1F1E6..0x1F1FF
            if (!regional && Character.getType(first) != Character.OTHER_SYMBOL.toInt()) return false
            var prev = first
            var regionals = if (regional) 1 else 0
            for (cp in cps.drop(1)) {
                val ok = when {
                    cp == 0xFE0F || cp == 0xFE0E || cp == 0x20E3 || cp == 0x200D -> true
                    cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007F -> true
                    cp in 0x1F1E6..0x1F1FF -> regional && ++regionals <= 2
                    prev == 0x200D -> Character.getType(cp) == Character.OTHER_SYMBOL.toInt()
                    else -> false
                }
                if (!ok) return false
                prev = cp
            }
            return prev != 0x200D
        }

        private val EXPANDED_KEY = Regex("(?:date|place):(.+):[A-Za-z_]+", RegexOption.IGNORE_CASE)
        private val USER_DEFINED = Regex("userDefined:(.+)", RegexOption.IGNORE_CASE)

        /** The property NAME a `properties` key addresses (`date:NAME:start` -> `NAME`, `userDefined:NAME` -> `NAME`). */
        internal fun propertyNameOf(key: String): String {
            EXPANDED_KEY.matchEntire(key)?.let { return it.groupValues[1] }
            USER_DEFINED.matchEntire(key)?.let { return it.groupValues[1] }
            return key
        }

        /** Comparison form of a property name: NFKC, invisible characters dropped, trimmed, case-folded (fail closed). */
        private fun propertyKey(name: String): String =
            NotionMarkup.normalized(name).trim().lowercase()

        /** Echo-safe fragment of untrusted text: word characters only, at most 60 chars. */
        internal fun safe(s: String): String =
            s.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(60).ifEmpty { "?" }

        /** Max bracket nesting outside string literals, computed iteratively (no recursion). */
        internal fun nestingDepth(json: String): Int {
            var depth = 0
            var max = 0
            var inString = false
            var escaped = false
            for (c in json) {
                if (inString) {
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                    continue
                }
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> { depth++; if (depth > max) max = depth }
                    '}', ']' -> depth--
                }
            }
            return max
        }
    }
}
