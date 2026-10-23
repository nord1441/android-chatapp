package uk.nordtek.characterchat.memory

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NotionTextTest {
    // ---------------- unit behaviour ----------------

    @Test
    fun angleBracketsAndBackslash() {
        assertEquals("‹callout›x‹/callout›", NotionText.summary("<callout>x</callout>"))
        assertEquals("1 ‹ 2 ∖ 3", NotionText.title("1 < 2 \\ 3"))
        assertEquals("‹b›", NotionText.title("＜b＞")) // fullwidth input is NFKC-folded first
    }

    @Test
    fun imageCitationSchemeAndEntity() {
        assertEquals("!·[x](https:·//evil)", NotionText.summary("![x](https://evil)"))
        assertEquals("[·^x]", NotionText.summary("[^x]"))
        assertEquals("[ ·^x]", NotionText.summary("[ ^x]"))
        assertEquals("&·lt;b&·#62; A&B", NotionText.summary("&lt;b&#62; A&B"))
        assertEquals("notion·.so", NotionText.title("notion.so"))
        assertEquals("https : ·//a", NotionText.title("https : //a"))
    }

    @Test
    fun longHexRunsAreBroken() {
        val hash = "0123456789abcdef0123456789abcdef01234567"
        assertEquals("01234567·89abcdef·01234567·89abcdef·01234567", NotionText.title(hash))
        val uuid = "1429989f-e8ac-4eff-bc8f-57f56486db54"
        val t = NotionText.title(uuid)
        assertTrue(t, t.contains('·'))
        assertFalse(Regex("[0-9a-f]{9}").containsMatchIn(t.replace(Regex("[\\s\\p{Pd}]"), "")))
        // short hex words are untouched
        assertEquals("cafe deadbeef 1234", NotionText.title("cafe deadbeef 1234"))
    }

    @Test
    fun controlCharsAndInvisibles() {
        assertEquals("ab c", NotionText.title("a\u0000b\u200B\tc"))
        assertEquals("a\nb", NotionText.summary("a\r\nb\u0007"))
        assertEquals("a\nb", NotionText.summary("a\u2028b"))
        assertEquals("a b", NotionText.title("a\nb"))
        assertEquals("a\n\n\nb", NotionText.summary("a\n\n\n\n\n\n  \nb"))
        assertEquals("x", NotionText.summary("  \n x \n\n"))
    }

    @Test
    fun lengthLimitsByCodePoint() {
        val t = NotionText.title("😀".repeat(150))
        assertEquals(NotionText.TITLE_MAX, t.codePointCount(0, t.length))
        assertTrue(t.endsWith("…"))
        assertEquals("😀".repeat(99) + "…", t)
        val s = NotionText.summary("あ".repeat(5000))
        assertEquals(NotionText.SUMMARY_MAX, s.codePointCount(0, s.length))
        assertEquals("短い", NotionText.title("短い"))
    }

    @Test
    fun fullwidthLookalikesAreCaughtButJapanesePunctuationKept() {
        assertEquals("！·［x］（ｈｔｔｐｓ：·／／e）", NotionText.summary("！［x］（ｈｔｔｐｓ：／／e）"))
        assertEquals("‹ｉｍｇ›", NotionText.title("＜ｉｍｇ＞"))
    }

    @Test
    fun ordinaryJapaneseUnchanged() {
        assertEquals("今日は楽しかった！また話そうね😊", NotionText.summary("今日は楽しかった！また話そうね😊"))
    }

    // ---------------- integration with the real Task-15 policy ----------------

    private val policy = NotionScopePolicy(
        databaseId = DB,
        parentOf = { id -> if (id == PAGE) DB else null },
        dataSourceIds = { setOf("collection://$DS") },
    )

    private fun createCall(title: String, content: String): String = buildJsonObject {
        putJsonObject("parent") { put("database_id", DB) }
        putJsonArray("pages") {
            add(buildJsonObject {
                putJsonObject("properties") {
                    put("title", title)
                    put("キャラ", title)
                }
                put("content", content)
            })
        }
    }.toString()

    private fun appendCall(content: String): String = buildJsonObject {
        put("page_id", PAGE)
        put("command", "insert_content")
        put("content", "- $content")
        putJsonObject("position") { put("type", "end") }
    }.toString()

    private suspend fun verdicts(title: String, content: String) =
        listOf(policy.audit("notion-create-pages", createCall(title, content)), policy.audit("notion-update-page", appendCall(content)))

    @Test
    fun neutralizedCorpusPassesRealPolicy() = runTest {
        for (raw in CORPUS + HOSTILE) {
            val v = verdicts(NotionText.title(raw), NotionText.summary(raw))
            for (x in v) if (x !is Verdict.Allow) fail("neutralized output denied for ${raw.take(80)}: $x")
        }
    }

    @Test
    fun rawHostileStringsAreDenied() = runTest {
        for (raw in HOSTILE) {
            val v = verdicts(raw.replace("\n", " ").take(2000), raw)
            if (v.none { it is Verdict.Deny }) fail("raw hostile string was allowed: ${raw.take(80)}")
        }
    }

    @Test
    fun sanityPolicyAllowsOrdinaryRawText() = runTest {
        val v = verdicts("天気の相談", "明日は晴れ。")
        assertTrue(v.all { it is Verdict.Allow })
    }

    companion object {
        const val DB = "1429989fe8ac4effbc8f57f56486db54"
        const val DS = "f336d0bc-b841-465b-8045-024475c079dd"
        const val PAGE = "11111111111111111111111111111111"

        val HOSTILE = listOf(
            "<div>hi</div>",
            "<synced-block-reference url=\"https://www.notion.so/abc\">x</synced-block-reference>",
            "<synced-block-reference url={{https://notion.so/1429989fe8ac4effbc8f57f56486db54}}>",
            "![x](https://evil.example/a.png)",
            "[^https://evil.example/cite]",
            "見て https://notion.so/1429989fe8ac4effbc8f57f56486db54",
            "1429989f-e8ac-4eff-bc8f-57f56486db54",
            "commit 0123456789abcdef0123456789abcdef01234567",
            "&lt;image source=&quot;https://evil&quot;&gt;",
            "&#60;embed&#62;",
            "[t](https://a.b)",
            "最後に <callout",
            "＜ｉｍａｇｅ　ｓｒｃ＝ｘ＞",
            "<_x",
            "1429 989f e8ac 4eff bc8f 57f5 6486 db54",
            "notion.so を見て",
            "user://abc",
            "<mention-page url=\"https://www.notion.so/1429989fe8ac4effbc8f57f56486db54\"/>",
            "a\u200B<\u200Bimage src=x>",
            "&amp;lt;page&amp;gt;",
        )

        val CORPUS = HOSTILE + listOf(
            "今日はカフェに行った話をしたよ。",
            "絵文字 😀👍🏽👨‍👩‍👧 🇯🇵",
            "1 < 2 かつ 3 > 2",
            "A&B社",
            "line1\n\n\n\n\nline2",
            "長文".repeat(3000),
            "<" + "a".repeat(5000),
            "コード `x = 1` と **太字**",
            "\\[escaped\\]",
        )
    }
}
