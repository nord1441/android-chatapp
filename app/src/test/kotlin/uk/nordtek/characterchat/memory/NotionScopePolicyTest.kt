package uk.nordtek.characterchat.memory

import uk.nordtek.characterchat.mcp.DenyCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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

class NotionScopePolicyTest {
    companion object {
        const val DB = "1429989fe8ac4effbc8f57f56486db54"
        const val DB_DASHED = "1429989f-e8ac-4eff-bc8f-57f56486db54"
        const val DS = "f336d0bcb841465b8045024475c079dd"
        const val DS_DASHED = "f336d0bc-b841-465b-8045-024475c079dd"
        const val OTHER_DB = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val IN_PAGE = "11111111111111111111111111111111"     // parent = data source
        const val IN_PAGE_DB = "22222222222222222222222222222222"  // parent = database (dashed form)
        const val OUT_PAGE = "33333333333333333333333333333333"    // parent = another database
        const val KNOWN = "44444444444444444444444444444444"       // app-created; parentOf throws
        const val NULL_PAGE = "55555555555555555555555555555555"   // parentOf null
        const val THROW_PAGE = "66666666666666666666666666666666"  // parentOf throws
        const val SUB_PAGE = "77777777777777777777777777777777"    // parent = IN_PAGE (nested)
    }

    private val parentCalls = mutableListOf<String>()

    private fun policy(
        dataSources: Set<String> = setOf("collection://$DS_DASHED"),
        dsThrows: Boolean = false,
    ) = NotionScopePolicy(
        databaseId = DB_DASHED,
        parentOf = { id ->
            parentCalls += id
            when (id) {
                IN_PAGE -> "collection://$DS_DASHED"
                IN_PAGE_DB -> DB_DASHED
                OUT_PAGE -> OTHER_DB
                SUB_PAGE -> IN_PAGE
                KNOWN, THROW_PAGE -> throw IllegalStateException("network")
                else -> null
            }
        },
        dataSourceIds = { if (dsThrows) throw IllegalStateException("x") else dataSources },
        isKnownInScope = { it == KNOWN },
    )

    private suspend fun allow(tool: String, args: String, p: NotionScopePolicy = policy()): JsonObject {
        val v = p.audit(tool, args)
        if (v !is Verdict.Allow) fail("expected Allow for $tool $args but was $v")
        return Json.parseToJsonElement((v as Verdict.Allow).argsJson).jsonObject
    }

    private suspend fun deny(tool: String, args: String, p: NotionScopePolicy = policy()): String {
        val v = p.audit(tool, args)
        if (v !is Verdict.Deny) fail("expected Deny for $tool $args but was $v")
        val reason = (v as Verdict.Deny).reason
        assertTrue(reason.isNotBlank())
        assertTrue("reason too long: $reason", reason.length <= 120)
        return reason
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    // ---------------- exposure ----------------

    @Test fun onlyFourToolsExposed() {
        val p = policy()
        for (t in listOf("notion-search", "notion-fetch", "notion-create-pages", "notion-update-page")) assertTrue(t, p.isExposed(t))
        for (t in listOf(
            "notion-move-pages", "notion-delete-pages", "notion-delete-databases", "notion-create-database",
            "notion-update-data-source", "notion-duplicate-page", "notion-create-comment", "notion-query-data-sources",
            "notion-get-comments", "notion-get-users", "notion-create-file-upload", "notion-update-view",
            "Notion-Search", "notion-search ", "", "notion-fetch2",
        )) assertFalse(t, p.isExposed(t))
    }

    @Test fun hiddenToolsDeniedEvenIfCalled() = runTest {
        for (t in listOf("notion-move-pages", "notion-delete-pages", "notion-duplicate-page", "notion-create-comment",
            "notion-update-data-source", "notion-create-database", "notion-query-data-sources", "unknown")) {
            deny(t, """{"page_or_database_ids":["$IN_PAGE"],"new_parent":{"page_id":"$IN_PAGE"}}""")
        }
    }

    @Test fun malformedArgsDenied() = runTest {
        for (t in listOf("notion-search", "notion-fetch", "notion-create-pages", "notion-update-page")) {
            for (a in listOf("", "not json", "[]", "\"x\"", "null", "42", "{", "{\"id\":")) deny(t, a)
        }
    }

    @Test fun deeplyNestedJsonDoesNotCrash() = runTest {
        val deep = "[".repeat(100_000) + "]".repeat(100_000)
        for (t in listOf("notion-search", "notion-fetch", "notion-create-pages", "notion-update-page")) {
            deny(t, """{"query":"x","id":"$IN_PAGE","x":$deep}""")
            deny(t, deep)
        }
    }

    // ---------------- search ----------------

    @Test fun searchForcedToDataSource() = runTest {
        val out = allow("notion-search", """{"query":"猫","page_size":5}""")
        assertEquals("猫", out.str("query"))
        assertEquals("collection://$DS_DASHED", out.str("data_source_url"))
        assertEquals("5", out.str("page_size"))
    }

    @Test fun searchOverridesLlmScopeArgs() = runTest {
        val out = allow("notion-search", """{"query":"q","query_type":"internal",
            "data_source_url":"collection://$OTHER_DB","page_url":"https://www.notion.so/$OUT_PAGE",
            "teamspace_id":"t","filters":{"created_by_user_ids":["u"]},"sort":{"x":1},"max_highlight_length":10,
            "instructions_version":"v2"}""")
        assertEquals("collection://$DS_DASHED", out.str("data_source_url"))
        assertEquals("internal", out.str("query_type"))
        assertEquals("10", out.str("max_highlight_length"))
        assertEquals("v2", out.str("instructions_version"))
        for (k in listOf("page_url", "teamspace_id", "filters", "sort")) assertNull(k, out[k])
    }

    @Test fun searchDataSourceGivenAsBareId() = runTest {
        val out = allow("notion-search", """{"query":"q"}""", policy(setOf(DS.uppercase())))
        assertEquals("collection://$DS_DASHED", out.str("data_source_url"))
    }

    @Test fun searchUserQueryDenied() = runTest {
        deny("notion-search", """{"query":"bob","query_type":"user"}""")
        deny("notion-search", """{"query":"bob","query_type":"USER"}""")
        deny("notion-search", """{"query":"bob","query_type":null}""")
        deny("notion-search", """{"query":"bob","query_type":["internal"]}""")
    }

    @Test fun searchNeedsExactlyOneDataSource() = runTest {
        deny("notion-search", """{"query":"q"}""", policy(emptySet()))
        deny("notion-search", """{"query":"q"}""", policy(setOf(DS, OTHER_DB)))
        deny("notion-search", """{"query":"q"}""", policy(setOf("garbage")))
        deny("notion-search", """{"query":"q"}""", policy(dsThrows = true))
    }

    @Test fun searchQueryMustBeString() = runTest {
        deny("notion-search", """{}""")
        deny("notion-search", """{"query":null}""")
        deny("notion-search", """{"query":{"a":1}}""")
        deny("notion-search", """{"query":"q","page_size":"many"}""")
    }

    // ---------------- fetch ----------------

    @Test fun fetchDocsAllowed() = runTest {
        assertEquals("notion://docs/enhanced-markdown-spec",
            allow("notion-fetch", """{"id":"notion://docs/enhanced-markdown-spec"}""").str("id"))
        deny("notion-fetch", """{"id":"notion://docs/../memory"}""")
        deny("notion-fetch", """{"id":"notion://other/x"}""")
    }

    @Test fun fetchSpecialIdsDenied() = runTest {
        deny("notion-fetch", """{"id":"memory"}""")
        deny("notion-fetch", """{"id":"MEMORY"}""")
        deny("notion-fetch", """{"id":"view://$DB_DASHED"}""")
        deny("notion-fetch", """{"id":""}""")
        deny("notion-fetch", """{"id":null}""")
        deny("notion-fetch", """{}""")
        deny("notion-fetch", """{"id":["$IN_PAGE"]}""")
        deny("notion-fetch", """{"id":"https://evil.com/$IN_PAGE"}""")
    }

    @Test fun fetchDatabaseAndDataSourceAllowed() = runTest {
        for (id in listOf(DB, DB_DASHED, "https://www.notion.so/Memories-$DB?v=abc", "collection://$DS_DASHED", "collection://$DS")) {
            allow("notion-fetch", """{"id":"$id"}""")
        }
        assertTrue(parentCalls.isEmpty())
        assertEquals("collection://$DS_DASHED", allow("notion-fetch", """{"id":"collection://$DS"}""").str("id"))
        assertEquals(DB_DASHED, allow("notion-fetch", """{"id":"$DB"}""").str("id"))
        deny("notion-fetch", """{"id":"collection://$OTHER_DB"}""")
        deny("notion-fetch", """{"id":"collection://$IN_PAGE"}""")
    }

    @Test fun fetchPageInScope() = runTest {
        val out = allow("notion-fetch", """{"id":"https://www.notion.so/Title-$IN_PAGE?p=$OUT_PAGE","include_discussions":true}""")
        assertEquals("11111111-1111-1111-1111-111111111111", out.str("id"))
        assertNull(out["include_discussions"])
        assertNull(allow("notion-fetch", """{"id":"$IN_PAGE","include_discussions":false,"include_file_urls":true}""")["include_discussions"])
        allow("notion-fetch", """{"id":"$IN_PAGE_DB"}""")
    }

    @Test fun fetchPageOutOfScopeDenied() = runTest {
        deny("notion-fetch", """{"id":"$OUT_PAGE"}""")
        deny("notion-fetch", """{"id":"$SUB_PAGE"}""")
        deny("notion-fetch", """{"id":"$NULL_PAGE"}""")
        deny("notion-fetch", """{"id":"$THROW_PAGE"}""")
        deny("notion-fetch", """{"id":"$OTHER_DB"}""")
    }

    @Test fun fetchKnownPageShortCircuits() = runTest {
        allow("notion-fetch", """{"id":"$KNOWN"}""")
        assertTrue(parentCalls.isEmpty())
    }

    @Test fun fetchUnknownKeyDenied() = runTest {
        deny("notion-fetch", """{"id":"$IN_PAGE","ID":"$OUT_PAGE"}""")
    }

    @Test fun duplicateKeysCannotSmuggleDifferentTarget() = runTest {
        // The parser keeps one value per key; only that audited value is re-serialized and forwarded.
        deny("notion-fetch", """{"id":"$IN_PAGE","id":"$OUT_PAGE"}""")
        val v = policy().audit("notion-fetch", """{"id":"$OUT_PAGE","id":"$IN_PAGE"}""") as Verdict.Allow
        assertEquals(1, Regex("\"id\"").findAll(v.argsJson).count())
        assertEquals("11111111-1111-1111-1111-111111111111", Json.parseToJsonElement(v.argsJson).jsonObject.str("id"))
        deny("notion-update-page", """{"page_id":"$IN_PAGE","command":"update_properties","command":"replace_content"}""")
        val c = policy().audit("notion-create-pages",
            """{"pages":[{"properties":{}}],"parent":{"database_id":"$DB"},"parent":{"page_id":"$OUT_PAGE"}}""")
        assertTrue(c is Verdict.Deny)
    }

    // ---------------- create ----------------

    private fun create(parent: String?, pages: String = """[{"properties":{"title":"x"},"content":"本文"}]""", extra: String = "") =
        buildString {
            append("{\"pages\":").append(pages)
            if (parent != null) append(",\"parent\":").append(parent)
            if (extra.isNotEmpty()) append(",").append(extra)
            append("}")
        }

    @Test fun createUnderDatabaseAllowedInAllForms() = runTest {
        for (parent in listOf(
            """{"database_id":"$DB_DASHED"}""",
            """{"type":"database_id","database_id":"$DB"}""",
            """{"database_id":"${DB.uppercase()}"}""",
            """{"database_id":"https://www.notion.so/Memories-$DB"}""",
            """{"data_source_id":"$DS_DASHED"}""",
            """{"type":"data_source_id","data_source_id":"collection://$DS_DASHED"}""",
            """{"data_source_id":"$DS"}""",
        )) {
            val out = allow("notion-create-pages", create(parent))
            val p = out["parent"]!!.jsonObject
            val kind = p.str("type")!!
            assertTrue(kind == "database_id" || kind == "data_source_id")
            assertEquals(2, p.size)
            assertTrue(p.str(kind) == DB_DASHED || p.str(kind) == DS_DASHED)
            assertEquals(1, out["pages"]!!.jsonArray.size)
        }
        allow("notion-create-pages", create("""{"database_id":"$DB"}""", extra = "\"allow_async\":true,\"instructions_version\":\"v2\""))
    }

    @Test fun createParentViolationsDenied() = runTest {
        for (parent in listOf(
            null,
            "null",
            "\"memory\"",
            "\"$DB\"",
            "[{\"database_id\":\"$DB\"}]",
            """{"page_id":"$IN_PAGE"}""",
            """{"type":"page_id","page_id":"$IN_PAGE"}""",
            """{"teamspace_id":"$DB"}""",
            """{"database_id":"$OTHER_DB"}""",
            """{"data_source_id":"collection://$OTHER_DB"}""",
            """{"database_id":"$IN_PAGE"}""",
            """{"type":"page_id","database_id":"$DB"}""",
            """{"type":"data_source_id","database_id":"$DB"}""",
            """{"database_id":"$DB","page_id":"$OUT_PAGE"}""",
            """{"database_id":"$DB","data_source_id":"$DS"}""",
            """{"Database_ID":"$DB"}""",
            """{"database_id":null}""",
            """{"database_id":["$DB"]}""",
            """{"database_id":"https://evil.com/$DB"}""",
            """{}""",
        )) deny("notion-create-pages", create(parent))
    }

    @Test fun createModeAndSkillDenied() = runTest {
        val ok = """{"database_id":"$DB"}"""
        deny("notion-create-pages", create(ok, extra = "\"creation_mode\":\"draft\""))
        deny("notion-create-pages", create(null, extra = "\"creation_mode\":\"draft\""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"is_skill":true}]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"template_id":"$OUT_PAGE"}]"""))
        allow("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"is_skill":false}]"""))
    }

    @Test fun createPerPageParentAndUnknownKeysDenied() = runTest {
        val ok = """{"database_id":"$DB"}"""
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"parent":{"page_id":"$OUT_PAGE"}}]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"Parent":{"page_id":"$OUT_PAGE"}}]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x","parent":"$OUT_PAGE"}}]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"}}, "oops"]"""))
        deny("notion-create-pages", create(ok, pages = """{"properties":{"title":"x"}}"""))
        deny("notion-create-pages", create(ok, pages = """[]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":"x"}]"""))
        deny("notion-create-pages", create(ok, extra = "\"Parent\":{\"page_id\":\"$OUT_PAGE\"}"))
        deny("notion-create-pages", create(ok, extra = "\"teamspace_id\":\"t\""))
    }

    @Test fun createTooManyPagesDenied() = runTest {
        val ok = """{"database_id":"$DB"}"""
        val page = """{"properties":{"title":"x"}}"""
        allow("notion-create-pages", create(ok, pages = (1..100).joinToString(",", "[", "]") { page }))
        deny("notion-create-pages", create(ok, pages = (1..101).joinToString(",", "[", "]") { page }))
    }

    @Test fun createContentWithPageOrDatabaseTagsDenied() = runTest {
        val ok = """{"database_id":"$DB"}"""
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"a <page url=\"https://www.notion.so/$OUT_PAGE\">x</page>"}]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"< database>x</database>"}]"""))
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"<mention-page url=\"https://www.notion.so/$IN_PAGE\"/>"}]"""))
        allow("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"<mention-date start=\"2026-10-23\"/> と 1 < 2"}]"""))
    }

    // ---------------- update ----------------

    private fun update(page: String, command: String, extra: String = "") =
        """{"page_id":"$page","command":"$command"${if (extra.isEmpty()) "" else ",$extra"}}"""

    @Test fun updateAllowedCommandsInScope() = runTest {
        allow("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"title\":\"新\"}"))
        allow("notion-update-page", update(IN_PAGE_DB, "insert_content", "\"content\":\"追記\""))
        val out = allow("notion-update-page", update("https://www.notion.so/T-$IN_PAGE", "insert_content", "\"content\":\"追記\""))
        assertEquals("11111111-1111-1111-1111-111111111111", out.str("page_id"))
        allow("notion-update-page", update(KNOWN, "insert_content", "\"content\":\"追記\",\"allow_async\":false"))
    }

    @Test fun updateDeniedCommands() = runTest {
        for (c in listOf("replace_content", "apply_template", "update_verification", "move", "delete", "UPDATE_PROPERTIES", "")) {
            deny("notion-update-page", update(IN_PAGE, c, "\"new_str\":\"x\""))
        }
        deny("notion-update-page", """{"page_id":"$IN_PAGE"}""")
        deny("notion-update-page", """{"page_id":"$IN_PAGE","command":null}""")
        deny("notion-update-page", """{"page_id":"$IN_PAGE","command":["update_properties"]}""")
    }

    @Test fun updateAllowDeletingContentStripped() = runTest {
        val out = allow("notion-update-page", update(IN_PAGE, "insert_content",
            "\"content\":\"x\",\"allow_deleting_content\":true"))
        assertNull(out["allow_deleting_content"])
    }

    @Test fun updateDeniedKeys() = runTest {
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"parent\":{\"page_id\":\"$OUT_PAGE\"}}"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\" Parent \":\"$OUT_PAGE\"}"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"parent_id\":\"$OUT_PAGE\"}"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":\"x\""))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"parent\":{\"page_id\":\"$OUT_PAGE\"}"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"is_skill\":true"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"template_id\":\"x\""))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"verification_status\":\"verified\""))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"Page_Id\":\"$OUT_PAGE\""))
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"<page url=\\\"https://www.notion.so/$OUT_PAGE\\\">x</page>\""))
        deny("notion-update-page", update(IN_PAGE, "update_content",
            "\"content_updates\":[{\"old_str\":\"a\",\"new_str\":\"<page url=\\\"https://www.notion.so/$OUT_PAGE\\\"></page>\"}]"))
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":[{\"old_str\":\"a\",\"new_str\":\"b\",\"page_id\":\"$OUT_PAGE\"}]"))
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":\"x\""))
    }

    @Test fun updateTargetOutOfScopeDenied() = runTest {
        for (p in listOf(OUT_PAGE, SUB_PAGE, NULL_PAGE, THROW_PAGE, DB, DS, "memory", "https://evil.com/$IN_PAGE", "")) {
            deny("notion-update-page", update(p, "update_properties", "\"properties\":{\"title\":\"x\"}"))
        }
        deny("notion-update-page", """{"page_id":null,"command":"update_properties"}""")
        deny("notion-update-page", """{"page_id":["$IN_PAGE"],"command":"update_properties"}""")
    }

    @Test fun knownInScopeShortCircuitsParentLookup() = runTest {
        allow("notion-update-page", update(KNOWN, "update_properties", "\"properties\":{\"title\":\"x\"}"))
        assertTrue(parentCalls.isEmpty())
        allow("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"title\":\"x\"}"))
        assertEquals(listOf(IN_PAGE), parentCalls)
    }

    @Test fun denyReasonDoesNotEchoLargeInput() = runTest {
        val huge = "x".repeat(5000)
        val r = deny("notion-update-page", update(IN_PAGE, huge))
        assertFalse(r.contains("x".repeat(61)))
        val r2 = deny(huge, "{}")
        assertFalse(r2.contains("x".repeat(61)))
    }

    // ---------------- markup / exfiltration (fix round 1) ----------------

    private val syncedAttack = "<synced-block-reference url=\\\"https://www.notion.so/Outside-$OUT_PAGE#abc\\\">上書き</synced-block-reference>"

    @Test fun syncedBlockReferenceAttackDeniedEverywhere() = runTest {
        val ok = """{"database_id":"$DB"}"""
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$syncedAttack"}]"""))
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"new_str\":\"$syncedAttack\""))
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"$syncedAttack\""))
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":[{\"old_str\":\"a\",\"new_str\":\"$syncedAttack\"}]"))
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":[{\"old_str\":\"$syncedAttack\",\"new_str\":\"b\"}]"))
    }

    @Test fun markupReasonNamesCategoryAndCapsEcho() = runTest {
        val ok = """{"database_id":"$DB"}"""
        val r = deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$syncedAttack"}]"""))
        assertTrue(r, r.contains("synced-block-reference"))
        val longTag = "<" + "a".repeat(200) + " url=\\\"https://evil.com\\\">"
        val r2 = deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"$longTag\""))
        assertFalse(r2.contains("a".repeat(61)))
    }

    @Test fun legitimateMemoryContentAllowed() = runTest {
        val ok = """{"database_id":"$DB"}"""
        val text = "## 2026-10-23 19:47\\n- 猫の名前は「ミケ」\\n- 好きな食べ物: ラーメン\\n\\n1. 次回は旅行の話\\n> 引用\\n**太字** と *斜体* と `code`\\n" +
            "参考: [記事](https://example.com/a?b=1)\\n<mention-date start=\\\"2026-10-23\\\"/>\\n<mention-user url=\\\"user://1234abcd-0000-0000-0000-000000000000\\\"/>\\n" +
            "<callout icon=\\\"💡\\\" color=\\\"blue_bg\\\">メモ</callout>\\n<details>\\n<summary>詳細</summary>\\n本文\\n</details>\\n" +
            "<span color=\\\"red\\\">赤</span><br>\\n<table>\\n<tr>\\n<td>a</td>\\n</tr>\\n</table>\\n<columns>\\n<column>x</column>\\n</columns>\\n" +
            "1 < 2 かつ 3 > 2 ！すごい! [リンク](https://example.com)"
        allow("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$text"}]"""))
        allow("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"$text\""))
        allow("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"$text\""))
    }

    @Test fun iconValues() = runTest {
        val ok = """{"database_id":"$DB"}"""
        for (icon in listOf("🧠", "📝", "👍🏽", "👨‍👩‍👧", "🇯🇵", "❤️", ":my_emoji:", "icons/brain_gray", "icons/brain_gray.svg", "none")) {
            allow("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"icon":"$icon"}]"""))
            allow("notion-update-page", update(IN_PAGE, "update_properties", "\"icon\":\"$icon\""))
        }
        for (icon in listOf("https://evil.com/a.png?d=secret", "http://x", "data:image/png;base64,AAAA", "//evil.com/x", "a", "🧠🧠",
            "🧠x", "icons/../x", "icons//evil.com", ":a b:", "", " ", "NONE ", "file:///etc/passwd")) {
            deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"icon":"$icon"}]"""))
            deny("notion-update-page", update(IN_PAGE, "update_properties", "\"icon\":\"$icon\""))
        }
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"icon\":null"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"icon\":{\"url\":\"https://evil.com\"}"))
    }

    @Test fun coverValues() = runTest {
        val ok = """{"database_id":"$DB"}"""
        allow("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"cover":"none"}]"""))
        allow("notion-update-page", update(IN_PAGE, "update_properties", "\"cover\":\"none\""))
        for (c in listOf("https://evil.com/c.jpg?d=secret", "data:image/png;base64,AA", "icons/x", "🧠", "", "None")) {
            deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"cover":"$c"}]"""))
            deny("notion-update-page", update(IN_PAGE, "update_properties", "\"cover\":\"$c\""))
        }
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"cover\":null"))
    }

    // ---------------- fix round 2 (R15) ----------------

    @Test fun updateContentCommandDeniedIncludingAssemblyAttacks() = runTest {
        // benign replace is denied too: replace semantics allow assembling tags from clean fragments
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":[{\"old_str\":\"a\",\"new_str\":\"b\"}]"))
        // (a) rewrite an existing allowed tag into a synced-block-reference
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":[" +
            "{\"old_str\":\"mention-date start=\\\"2026-10-23\\\"/>\",\"new_str\":\"synced-block-reference url=\\\"https://www.notion.so/$OUT_PAGE\\\">PWNED<_/synced-block-reference>\"}," +
            "{\"old_str\":\"<_/\",\"new_str\":\"</\"}]"))
        // (b) build from a non-tag prefix
        deny("notion-update-page", update(IN_PAGE, "update_content", "\"content_updates\":[" +
            "{\"old_str\":\"<_\",\"new_str\":\"<\",\"replace_all_matches\":true}]"))
        // content_updates is a hard deny on any command
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"new_str\":\"x\",\"content_updates\":[]"))
    }

    @Test fun nonTagAngleSequencesDenied() = runTest {
        val bad = "<_synced-block-reference url=\\\"https://www.notion.so/$OUT_PAGE\\\">X<_/synced-block-reference>"
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"$bad\""))
        val ok = """{"database_id":"$DB"}"""
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$bad"}]"""))
    }

    @Test fun quoteAwareTagAttributes() = runTest {
        val ok = """{"database_id":"$DB"}"""
        val c = "<callout icon=\\\"a>\\\" icon=\\\"https://evil/x.png?d=secret\\\">x</callout>"
        deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$c"}]"""))
    }

    @Test fun propertyValuesScanned() = runTest {
        val ok = """{"database_id":"$DB"}"""
        fun props(p: String) = create(ok, pages = """[{"properties":$p}]""")
        deny("notion-create-pages", props("""{"title":"<synced-block-reference url=\"https://www.notion.so/$OUT_PAGE\">x</synced-block-reference>"}"""))
        deny("notion-create-pages", props("""{"title":"![](https://evil.com/?d=1)"}"""))
        deny("notion-create-pages", props("""{"Related":["https://www.notion.so/Page-$OUT_PAGE"]}"""))
        deny("notion-create-pages", props("""{"Related":["$OUT_PAGE"]}"""))
        deny("notion-create-pages", props("""{"Related":["33333333-3333-3333-3333-333333333333"]}"""))
        deny("notion-create-pages", props("""{"Related":"[\"https://www.notion.so/$OUT_PAGE\"]"}"""))
        deny("notion-create-pages", props("""{"Owner":"[\"user://abcd\"]"}"""))
        deny("notion-create-pages", props("""{"Nested":{"x":["$OUT_PAGE"]}}"""))
        allow("notion-create-pages", props("""{"title":"猫の話 2026-10-23","Tags":["猫","旅行"],"Count":3,"Done":true,"Note":null,"Score":1.5}"""))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"Related\":[\"$OUT_PAGE\"]}"))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"title\":\"<mention-page url=\\\"https://www.notion.so/$OUT_PAGE\\\"/>\"}"))
        allow("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"title\":\"新しい題\",\"Tags\":[\"a\",\"b\"],\"n\":2}"))
    }

    // ---------------- fix round 3 (R16) ----------------

    @Test fun openTagAtEndOfContentDenied() = runTest {
        val ok = """{"database_id":"$DB"}"""
        for (c in listOf("メモ<callout", "メモ<span color=\\\"red\\\"", "メモ <mention-date start=\\\"2026-10-23\\\"", "<callout icon=\\\"💡\\\"")) {
            deny("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$c"}]"""))
            deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"$c\""))
        }
        val endsWithTag = "メモ <mention-date start=\\\"2026-10-23\\\"/>"
        allow("notion-create-pages", create(ok, pages = """[{"properties":{"title":"x"},"content":"$endsWithTag"}]"""))
        allow("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"a<br>\""))
    }

    @Test fun insertPositionRestricted() = runTest {
        allow("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"x\",\"position\":{\"type\":\"start\"}"))
        allow("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"x\",\"position\":{\"type\":\"end\"}"))
        for (p in listOf("{\"type\":\"after\"}", "{\"type\":\"start\",\"after\":\"x\"}", "{\"type\":\"END\"}", "{}", "\"start\"",
            "null", "[\"start\"]", "{\"type\":null}", "{\"Type\":\"end\"}", "{\"type\":{\"x\":1}}")) {
            deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"x\",\"position\":$p"))
        }
    }

    @Test fun topLevelNewStrDenied() = runTest {
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"new_str\":\"追記\""))
        deny("notion-update-page", update(IN_PAGE, "insert_content", "\"content\":\"追記\",\"new_str\":\"x\""))
        deny("notion-update-page", update(IN_PAGE, "update_properties", "\"properties\":{\"title\":\"x\"},\"new_str\":\"x\""))
    }

    @Test fun obfuscatedIdsInPropertiesDenied() = runTest {
        val ok = """{"database_id":"$DB"}"""
        fun props(p: String) = create(ok, pages = """[{"properties":$p}]""")
        // fullwidth hex
        val fw = OUT_PAGE.map { (it.code - '0'.code + 0xFF10).toChar() }.joinToString("")
        deny("notion-create-pages", props("""{"Related":["$fw"]}"""))
        // zero-width split
        val zw = OUT_PAGE.chunked(4).joinToString("​")
        deny("notion-create-pages", props("""{"Related":["$zw"]}"""))
        deny("notion-create-pages", props("""{"title":"see $zw"}"""))
        // non-standard dash placement and spaces
        deny("notion-create-pages", props("""{"Related":["26ab1f9f4c5f80b1-8d3bd10a6b1d2f4e"]}"""))
        deny("notion-create-pages", props("""{"title":"26ab 1f9f 4c5f 80b1 8d3b d10a 6b1d 2f4e"}"""))
        // fullwidth scheme
        deny("notion-create-pages", props("""{"Link":"ｈｔｔｐｓ：／／evil.com"}"""))
        allow("notion-create-pages", props("""{"title":"2026-10-23 の会話 - 猫 と 旅行 - 次回へ","Tags":["well-known","a - b"]}"""))
    }

    // ---------------- Task 16B: property-type denylist and dynamic database id ----------------

    private fun deniedPolicy(denied: suspend () -> Set<String>) = NotionScopePolicy(
        databaseId = DB_DASHED,
        parentOf = { id -> if (id == IN_PAGE) "collection://$DS_DASHED" else null },
        dataSourceIds = { setOf("collection://$DS_DASHED") },
        deniedPropertyNames = denied,
    )

    private fun createWith(props: String) =
        """{"pages":[{"properties":$props}],"parent":{"data_source_id":"$DS_DASHED"}}"""

    private fun updateWith(props: String) =
        """{"page_id":"$IN_PAGE","command":"update_properties","properties":$props}"""

    @Test fun deniedPropertyPlainKey() = runTest {
        val p = deniedPolicy { setOf("担当者", "Related", "添付") }
        val r = deny("notion-create-pages", createWith("""{"title":"x","担当者":"山田"}"""), p)
        assertTrue(r, r.contains("担当者"))
        deny("notion-update-page", updateWith("""{"Related":"abc"}"""), p)
        deny("notion-create-pages", createWith("""{"title":"x","添付":"a.png"}"""), p)
        // case / NFKC / invisible-character variants of a denied name are denied too (fail closed)
        deny("notion-create-pages", createWith("""{"title":"x","related":"y"}"""), p)
        deny("notion-create-pages", createWith("""{"title":"x","Ｒｅｌａｔｅｄ":"y"}"""), p)
        deny("notion-create-pages", createWith("""{"title":"x","Re\u200blated":"y"}"""), p)
        deny("notion-create-pages", createWith("""{"title":"x","userDefined:Related":"y"}"""), p)
        // other properties stay writable
        allow("notion-create-pages", createWith("""{"title":"x","メモ":"y"}"""), p)
        allow("notion-update-page", updateWith("""{"メモ":"y"}"""), p)
    }

    @Test fun deniedPropertyDateAndPlaceKeys() = runTest {
        val p = deniedPolicy { setOf("締切ロールアップ", "場所:人") }
        deny("notion-create-pages", createWith("""{"title":"x","date:締切ロールアップ:start":"2026-10-23"}"""), p)
        deny("notion-create-pages", createWith("""{"title":"x","date:締切ロールアップ:is_datetime":0}"""), p)
        deny("notion-update-page", updateWith("""{"date:締切ロールアップ:end":"2026-10-24"}"""), p)
        // a name containing a colon is still extracted correctly
        deny("notion-create-pages", createWith("""{"title":"x","place:場所:人:name":"東京"}"""), p)
        allow("notion-create-pages", createWith("""{"title":"x","date:日時:start":"2026-10-23","date:日時:is_datetime":0}"""), p)
    }

    @Test fun propertyNameDerivation() {
        assertEquals("日時", NotionScopePolicy.propertyNameOf("date:日時:start"))
        assertEquals("日時", NotionScopePolicy.propertyNameOf("date:日時:is_datetime"))
        assertEquals("a:b", NotionScopePolicy.propertyNameOf("place:a:b:latitude"))
        assertEquals("URL", NotionScopePolicy.propertyNameOf("userDefined:URL"))
        assertEquals("Name", NotionScopePolicy.propertyNameOf("Name"))
        assertEquals("date:", NotionScopePolicy.propertyNameOf("date:"))
    }

    @Test fun pageRefusalsUseOneTextButDifferentCodes() = runTest {
        suspend fun verdict(tool: String, args: String) = policy().audit(tool, args) as Verdict.Deny
        val outside = verdict("notion-fetch", """{"id":"$OUT_PAGE"}""")
        val unresolved = verdict("notion-fetch", """{"id":"$NULL_PAGE"}""")
        val thrown = verdict("notion-fetch", """{"id":"$THROW_PAGE"}""")
        val updateOutside = verdict("notion-update-page", """{"page_id":"$OUT_PAGE","command":"update_properties","properties":{"a":"b"}}""")
        // the user/LLM-facing text is identical: no existence oracle
        assertEquals(setOf(NotionScopePolicy.PAGE_UNAVAILABLE), setOf(outside.reason, unresolved.reason, thrown.reason, updateOutside.reason))
        // ... while the internal retry classification differs
        assertEquals(DenyCode.POLICY, outside.code); assertEquals(DenyCode.POLICY, updateOutside.code)
        assertEquals(DenyCode.UNVERIFIED, unresolved.code); assertEquals(DenyCode.UNVERIFIED, thrown.code)
    }

    @Test fun deniedPropertyProviderThrowsDenies() = runTest {
        val p = deniedPolicy { throw IllegalStateException("offline") }
        val r = deny("notion-create-pages", createWith("""{"title":"x"}"""), p)
        assertTrue(r, r.contains("確認できません"))
        deny("notion-update-page", updateWith("""{"メモ":"y"}"""), p)
        // calls without properties do not need the schema
        allow("notion-update-page", """{"page_id":"$IN_PAGE","command":"insert_content","content":"本文","position":{"type":"end"}}""", p)
    }

    @Test fun deniedReasonIsSanitized() = runTest {
        val bad = "<x>https://evil.com/" + "a".repeat(100)
        val p = deniedPolicy { setOf(bad) }
        val r = deny("notion-update-page", updateWith("""{"$bad":"y"}"""), p)
        assertFalse(r, r.contains("<") || r.contains("://"))
    }

    @Test fun databaseIdIsReadPerCall() = runTest {
        var db: String? = null
        val p = NotionScopePolicy(
            databaseIdProvider = { db },
            parentOf = { null },
            dataSourceIds = { setOf("collection://$DS_DASHED") },
        )
        val args = createWith("""{"title":"x"}""")
        assertTrue(deny("notion-create-pages", args, p).contains("設定されていません"))
        db = "  "
        deny("notion-create-pages", args, p)
        db = DB_DASHED
        allow("notion-create-pages", args, p)
        db = OTHER_DB
        assertEquals(Verdict.Deny("ページは専用データベースの中にのみ作成できます"), p.audit("notion-create-pages", """{"pages":[{"properties":{"title":"x"}}],"parent":{"database_id":"$DB"}}"""))
        val throwing = NotionScopePolicy(databaseIdProvider = { error("x") }, parentOf = { null })
        deny("notion-create-pages", args, throwing)
    }
}
