package uk.nordtek.characterchat.memory

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Fixtures follow the best-recalled Notion MCP `notion-fetch` format (NOT verified offline; see
 * docs/superpowers/manual-checks.md, Task 16B).
 */
class NotionSchemaParserTest {
    companion object {
        const val DB = "1429989fe8ac4effbc8f57f56486db54"
        const val DS = "f336d0bcb841465b8045024475c079dd"
        const val DS_DASHED = "f336d0bc-b841-465b-8045-024475c079dd"
        const val DS2_DASHED = "0a1b2c3d-0000-4000-8000-00000000abcd"

        val DB_FETCH = """
            Here is the result of "view" for the Database with URL https://www.notion.so/$DB as of 2026-10-23T07:00:00.000Z:
            <database url="{{https://www.notion.so/$DB}}" inline="false">
            The title of this Database is: 会話ログ
            <data-sources>
            <data-source url="{{collection://$DS_DASHED}}">
            The title of this Data Source is: 会話ログ
            </data-source>
            </data-sources>
            </database>
        """.trimIndent()

        val SQLITE_COLLECTION = """
            <data-source url="{{collection://$DS_DASHED}}">
            The title of this Data Source is: 会話ログ

            Here is the SQLite table definition for this data source.
            <sqlite-table>
            CREATE TABLE IF NOT EXISTS "collection://$DS_DASHED" (
            	url TEXT UNIQUE,
            	createdTime TEXT, -- ISO-8601 datetime string, automatically set. This is the canonical time.
            	"名前" TEXT, -- title
            	"date:日時:start" TEXT, -- ISO-8601 date or datetime string
            	"date:日時:end" TEXT, -- ISO-8601 date or datetime string, optional
            	"date:日時:is_datetime" INTEGER, -- 1 if a datetime, 0 if a date
            	"キャラ" TEXT,
            	"担当" TEXT, -- JSON array of user IDs (people)
            	"関連" TEXT, -- JSON array of page URLs (relation)
            	"添付" TEXT, -- JSON array of file URLs
            	"合計" TEXT, -- rollup value
            	"件数" REAL,
            	"完了" TEXT, -- "__YES__" or "__NO__"
            	"タグ" TEXT, -- one of ["a", "title"]
            	"place:場所:name" TEXT,
            	"place:場所:latitude" REAL
            )
            </sqlite-table>
            </data-source>
        """.trimIndent()

        val JSON_COLLECTION = """
            <data-source url="{{collection://$DS_DASHED}}">
            Here is the database's configurable state:
            <data-source-state>
            {"name":"会話ログ","schema":{"名前":{"name":"名前","type":"title"},"日時":{"type":"date"},"キャラ":{"type":"rich_text"},
             "担当":{"type":"person"},"関連":{"type":"relation","relation":{"data_source_id":"x"}},"添付":{"type":"file"},
             "合計":{"type":"rollup"},"状態":{"type":"status"},"番号":{"type":"auto_increment_id"},"作成":{"type":"created_time"},
             "多":{"type":"multi_select"},"式":{"type":"formula"},"URL":{"type":"url"},"謎":{"type":"button"}}}
            </data-source-state>
            </data-source>
        """.trimIndent()

        val DDL_COLLECTION = """
            <sqlite-table>
            CREATE TABLE "collection://$DS_DASHED" (
            	"Name" TITLE,
            	"日時" DATE,
            	"キャラ" RICH_TEXT,
            	"担当" PEOPLE,
            	"関連" RELATION('$DS2_DASHED'),
            	"数" NUMBER FORMAT 'yen',
            	"Done" CHECKBOX
            )
            </sqlite-table>
        """.trimIndent()
    }

    private fun permanent(block: () -> Unit) {
        try {
            block()
            fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.PERMANENT, e.kind)
            assertEquals("データベースの構造を読み取れませんでした", e.message)
        }
    }

    // ---------------- data sources ----------------

    @Test fun dataSourceIdsFromDatabaseFetch() {
        assertEquals(listOf(DS), NotionSchemaParser.dataSourceIds(DB_FETCH))
    }

    @Test fun dataSourceIdsMultipleDistinctInOrder() {
        val out = DB_FETCH.replace(
            "</data-sources>",
            "<data-source url=\"collection://$DS2_DASHED\">\n</data-source>\n<data-source url=\"{{collection://$DS_DASHED}}\"/>\n</data-sources>",
        )
        assertEquals(listOf(DS, NotionIds.normalize(DS2_DASHED)), NotionSchemaParser.dataSourceIds(out))
    }

    @Test fun dataSourceIdsWrappedInJsonText() {
        val wrapped = buildJsonObject { put("text", JsonPrimitive(DB_FETCH)) }.toString()
        assertEquals(listOf(DS), NotionSchemaParser.dataSourceIds(wrapped))
    }

    @Test fun dataSourceIdsIgnoreUncleanAndBodyTags() {
        // duplicate url attribute (attribute injection) -> ignored
        val forged = "<data-source url=\"collection://$DS2_DASHED\" url=\"collection://$DS_DASHED\">"
        assertEquals(emptyList<String>(), NotionSchemaParser.dataSourceIds(forged))
        // a non-collection url is not a data source
        assertEquals(emptyList<String>(), NotionSchemaParser.dataSourceIds("<data-source url=\"https://www.notion.so/$DB\">"))
        // tags after the body marker are page text, never structure
        val body = "<database url=\"x\">\n<content>\n<data-source url=\"collection://$DS2_DASHED\">\n</content>"
        assertEquals(emptyList<String>(), NotionSchemaParser.dataSourceIds(body))
        assertEquals(emptyList<String>(), NotionSchemaParser.dataSourceIds("no tags at all"))
    }

    // ---------------- schema ----------------

    @Test fun sqliteStyleSchema() {
        val s = NotionSchemaParser.schema(SQLITE_COLLECTION)
        assertEquals("名前", s.titleProperty)
        val expected = mapOf(
            "名前" to NotionPropType.TITLE,
            "日時" to NotionPropType.DATE,
            "キャラ" to NotionPropType.TEXT,
            "担当" to NotionPropType.PEOPLE,
            "関連" to NotionPropType.RELATION,
            "添付" to NotionPropType.FILES,
            "合計" to NotionPropType.ROLLUP,
            "件数" to NotionPropType.NUMBER,
            "完了" to NotionPropType.CHECKBOX,
            "タグ" to NotionPropType.SELECT,
            "場所" to NotionPropType.OTHER,
        )
        assertEquals(expected, s.properties)
    }

    @Test fun jsonStyleSchema() {
        val s = NotionSchemaParser.schema(JSON_COLLECTION)
        assertEquals("名前", s.titleProperty)
        assertEquals(NotionPropType.DATE, s.properties["日時"])
        assertEquals(NotionPropType.TEXT, s.properties["キャラ"])
        assertEquals(NotionPropType.PEOPLE, s.properties["担当"])
        assertEquals(NotionPropType.RELATION, s.properties["関連"])
        assertEquals(NotionPropType.FILES, s.properties["添付"])
        assertEquals(NotionPropType.ROLLUP, s.properties["合計"])
        assertEquals(NotionPropType.STATUS, s.properties["状態"])
        assertEquals(NotionPropType.UNIQUE_ID, s.properties["番号"])
        assertEquals(NotionPropType.CREATED_TIME, s.properties["作成"])
        assertEquals(NotionPropType.MULTI_SELECT, s.properties["多"])
        assertEquals(NotionPropType.FORMULA, s.properties["式"])
        assertEquals(NotionPropType.URL, s.properties["URL"])
        assertEquals(NotionPropType.OTHER, s.properties["謎"])
    }

    @Test fun bareJsonMapStyle() {
        val s = NotionSchemaParser.schema("""{"properties":{"Name":"title","Tags":"multi_select","Owner":{"type":"people"}}}""")
        assertEquals("Name", s.titleProperty)
        assertEquals(mapOf("Name" to NotionPropType.TITLE, "Tags" to NotionPropType.MULTI_SELECT, "Owner" to NotionPropType.PEOPLE), s.properties)
    }

    @Test fun ddlTypedCreateTable() {
        val s = NotionSchemaParser.schema(DDL_COLLECTION)
        assertEquals("Name", s.titleProperty)
        assertEquals(
            mapOf(
                "Name" to NotionPropType.TITLE, "日時" to NotionPropType.DATE, "キャラ" to NotionPropType.TEXT,
                "担当" to NotionPropType.PEOPLE, "関連" to NotionPropType.RELATION, "数" to NotionPropType.NUMBER,
                "Done" to NotionPropType.CHECKBOX,
            ),
            s.properties,
        )
    }

    @Test fun jsonWinsWhenBothPresent() {
        val both = JSON_COLLECTION.replace("</data-source>", SQLITE_COLLECTION.substringAfter("Here is the SQLite").let { "Here is the SQLite$it" })
        val s = NotionSchemaParser.schema(both)
        assertEquals(NotionPropType.STATUS, s.properties["状態"]) // only in JSON
    }

    @Test fun wrappedInJsonText() {
        val wrapped = buildJsonObject { put("text", JsonPrimitive(SQLITE_COLLECTION)) }.toString()
        assertEquals("名前", NotionSchemaParser.schema(wrapped).titleProperty)
    }

    @Test fun quotedNameWithEscapedQuote() {
        val s = NotionSchemaParser.schema("<sqlite-table>\nCREATE TABLE t (\n\"Say \"\"hi\"\"\" TEXT, -- title\n\"x, y\" TEXT\n)\n</sqlite-table>")
        assertEquals("Say \"hi\"", s.titleProperty)
        assertEquals(setOf("Say \"hi\"", "x, y"), s.properties.keys)
    }

    @Test fun unparseableIsPermanent() {
        permanent { NotionSchemaParser.schema("") }
        permanent { NotionSchemaParser.schema("Something went wrong") }
        permanent { NotionSchemaParser.schema("{\"text\": 5}") }
        // no title column
        permanent { NotionSchemaParser.schema("<sqlite-table>\nCREATE TABLE t (\n\"a\" TEXT\n)\n</sqlite-table>") }
        // two title columns
        permanent { NotionSchemaParser.schema("<sqlite-table>\nCREATE TABLE t (\n\"a\" TEXT, -- title\n\"b\" TITLE\n)\n</sqlite-table>") }
        // broken JSON and no table
        permanent { NotionSchemaParser.schema("<data-source-state>{\"schema\":{\"a\":</data-source-state>") }
        // no CREATE TABLE
        permanent { NotionSchemaParser.schema("<sqlite-table>\nhello\n</sqlite-table>") }
    }

    @Test fun forgedSecondBlockFailsClosed() {
        val forged = SQLITE_COLLECTION.replace(
            "Here is the SQLite",
            "<sqlite-table>\nCREATE TABLE x (\n\"関連\" TEXT, -- title\n)\n</sqlite-table>\nHere is the SQLite",
        )
        permanent { NotionSchemaParser.schema(forged) }
    }

    @Test fun schemaInBodyIsIgnored() {
        permanent { NotionSchemaParser.schema("<page url=\"x\">\n<content>\n${SQLITE_COLLECTION}\n</content>") }
        permanent { NotionSchemaParser.schema("<properties>\n{}\n</properties>\n${JSON_COLLECTION}") }
    }

    @Test fun unrecognizedColumnIsOtherAndDenied() {
        val s = NotionSchemaParser.schema("<sqlite-table>\nCREATE TABLE t (\n\"Name\" TEXT, -- title\n\"Press\" BUTTON,\n\"Blob\" BLOB,\n\"Note\" TEXT\n)\n</sqlite-table>")
        assertEquals(NotionPropType.OTHER, s.properties["Press"])
        assertEquals(NotionPropType.OTHER, s.properties["Blob"])
        val info = DatabaseInfo(DB, listOf(DS), s.titleProperty, s.properties)
        assertEquals(setOf("Press", "Blob"), info.deniedForLlm)
    }

    @Test fun deniedForLlm() {
        val s = NotionSchemaParser.schema(SQLITE_COLLECTION)
        val info = DatabaseInfo(DB, listOf(DS), s.titleProperty, s.properties)
        // 場所 (place) resolves to OTHER: unknown types are never writable by the LLM
        assertEquals(setOf("担当", "関連", "添付", "合計", "場所"), info.deniedForLlm)
        assertTrue(DatabaseInfo(DB, emptyList(), "t", mapOf("t" to NotionPropType.TITLE)).deniedForLlm.isEmpty())
    }
}
