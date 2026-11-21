package uk.nordtek.characterchat.memory.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.memory.backup.BackupTranscript.Decoded
import uk.nordtek.characterchat.memory.backup.BackupTranscript.Line
import uk.nordtek.characterchat.memory.backup.BackupTranscript.Limits
import uk.nordtek.characterchat.memory.backup.BackupTranscript.Reject
import kotlin.random.Random

class BackupTranscriptTest {
    private fun line(seq: Int, text: String, role: String = "user", emotion: String? = null, at: Long = 1_700_000_000_000L + seq, llm: String? = null) =
        Line(seq, role, text, emotion, at, llm)

    private fun fence(vararg bodyLines: String, lang: String = "txt") = "```$lang\n" + bodyLines.joinToString("\n") + "\n```"

    private fun decodeOk(content: String, limits: Limits = Limits()): Decoded.Ok =
        BackupTranscript.decode(content, limits) as Decoded.Ok

    private fun rejected(content: String, limits: Limits = Limits()): Reject =
        (BackupTranscript.decode(content, limits) as Decoded.Rejected).reason

    private fun pageOf(vararg blocks: String) = BackupTranscript.header("sid") + "\n\n" + blocks.joinToString("\n\n")

    private val awkward = listOf(
        "```", "</toggle>", "\"quoted\" \\ back", "😀👨‍👩‍👧", "\n\n", "a".repeat(5000), "こんにちは、世界。",
        "https://example.com/a?b=c&d=e", "<script>", "&amp; &#x41;", "cr\r\nlf\u2028ps\u2029 tab\t nul\u0000 del\u007f", "",
    )

    @Test
    fun roundTrip_isExactForAwkwardText() {
        val lines = awkward.mapIndexed { i, t ->
            line(i, t, role = if (i % 2 == 0) "user" else "assistant", emotion = if (i % 3 == 0) "joy" else null, at = 1_700_000_000_123L + i, llm = if (i % 2 == 0) "fugu" else null)
        }
        val page = BackupTranscript.header("sync-1") + "\n\n" + BackupTranscript.encode(lines)
        val ok = decodeOk(page)
        assertEquals("sync-1", ok.syncId)
        assertEquals(lines, ok.lines)
    }

    @Test
    fun longMessage_isSplitAndRejoined() {
        val text = "x".repeat(5000)
        val encoded = BackupTranscript.encode(listOf(line(0, text)))
        val parts = encoded.lines().filter { it.startsWith("{") }
        assertTrue(parts.size >= 4)
        for (p in parts) {
            val t = Json.parseToJsonElement(p).jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(t.length <= 1500)
        }
        assertEquals(text, decodeOk(pageOf(encoded)).lines.single().text)
    }

    @Test
    fun surrogatePairIsNeverSplit() {
        val text = "😀".repeat(1000) // 2000 chars
        assertEquals(text, decodeOk(pageOf(BackupTranscript.encode(listOf(line(0, text))))).lines.single().text)
    }

    @Test
    fun duplicateSeq_keepsFirst() {
        val a = BackupTranscript.encode(listOf(line(1, "first"), line(2, "same")))
        val b = BackupTranscript.encode(listOf(line(1, "different"), line(2, "same"), line(3, "third")))
        val ok = decodeOk(pageOf(a, b))
        assertEquals(listOf("first", "same", "third"), ok.lines.map { it.text })
        assertEquals(listOf(1, 2, 3), ok.lines.map { it.seq })
    }

    @Test
    fun duplicateMultiPartMessage_isDeduplicated() {
        val long = line(0, "y".repeat(4000))
        val once = BackupTranscript.encode(listOf(long, line(1, "next")))
        val ok = decodeOk(pageOf(once, once))
        assertEquals(2, ok.lines.size)
        assertEquals(long.text, ok.lines[0].text)
    }

    @Test
    fun linesAreSortedBySeq() {
        val ok = decodeOk(pageOf(BackupTranscript.encode(listOf(line(5, "e"), line(2, "b")))))
        assertEquals(listOf(2, 5), ok.lines.map { it.seq })
    }

    @Test
    fun decode_rejectsUnknownVersion() {
        val h = fence("{\"v\":${BackupTranscript.VERSION + 1},\"sync\":\"sid\"}")
        assertEquals(Reject.UNKNOWN_VERSION, rejected(h + "\n\n" + BackupTranscript.encode(listOf(line(0, "a")))))
    }

    @Test
    fun decode_rejectsMissingOrBadHeader() {
        assertEquals(Reject.CORRUPT, rejected(""))
        assertEquals(Reject.CORRUPT, rejected("just text, no code block"))
        assertEquals(Reject.CORRUPT, rejected(BackupTranscript.encode(listOf(line(0, "a")))))
        assertEquals(Reject.CORRUPT, rejected(fence("not json")))
        assertEquals(Reject.CORRUPT, rejected(fence("{\"v\":1}")))
    }

    private fun rawLine(seq: Any = 0, p: Any = 0, n: Any = 1, role: Any = "\"user\"", text: String = "\"t\"", at: Any = 1) =
        "{\"seq\":$seq,\"p\":$p,\"n\":$n,\"role\":$role,\"text\":$text,\"emotion\":null,\"at\":$at,\"llm\":null}"

    @Test
    fun decode_rejectsRoleOutsideUserAssistant() {
        for (r in listOf("\"system\"", "\"tool\"", "\"\"", "1", "null")) {
            assertEquals(r, Reject.CORRUPT, rejected(pageOf(fence(rawLine(role = r)))))
        }
        assertTrue(BackupTranscript.decode(pageOf(fence(rawLine(role = "\"assistant\""))), Limits()) is Decoded.Ok)
    }

    @Test
    fun decode_rejectsNegativeOrHugeSeq() {
        val limits = Limits(maxMessages = 10)
        for (s in listOf("-1", "41", "9999999999", "1.5", "\"1\"")) {
            assertEquals(s, Reject.CORRUPT, rejected(pageOf(fence(rawLine(seq = s))), limits))
        }
        assertTrue(BackupTranscript.decode(pageOf(fence(rawLine(seq = "40"))), limits) is Decoded.Ok)
    }

    @Test
    fun decode_rejectsOverLimit() {
        val three = pageOf(BackupTranscript.encode((0..2).map { line(it, "a") }))
        assertEquals(Reject.TOO_LARGE, rejected(three, Limits(maxMessages = 2)))
        assertTrue(BackupTranscript.decode(three, Limits(maxMessages = 3)) is Decoded.Ok)

        val big = pageOf(BackupTranscript.encode(listOf(line(0, "a".repeat(100)))))
        assertEquals(Reject.TOO_LARGE, rejected(big, Limits(maxMessageChars = 99)))
        assertTrue(BackupTranscript.decode(big, Limits(maxMessageChars = 100)) is Decoded.Ok)

        val total = pageOf(BackupTranscript.encode((0..2).map { line(it, "a".repeat(40)) }))
        assertEquals(Reject.TOO_LARGE, rejected(total, Limits(maxTotalChars = 119)))
        assertTrue(BackupTranscript.decode(total, Limits(maxTotalChars = 120)) is Decoded.Ok)
    }

    @Test
    fun decode_rejectsTooManyLines() {
        val many = pageOf(fence(*Array(500) { rawLine(seq = 0) }))
        assertEquals(Reject.TOO_LARGE, rejected(many, Limits(maxMessages = 1, maxMessageChars = 1500, maxTotalChars = 1500)))
    }

    @Test
    fun decode_rejectsGarbageLine() {
        val good = BackupTranscript.encode(listOf(line(0, "a")))
        assertEquals(Reject.CORRUPT, rejected(pageOf(good, fence("garbage"))))
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence(rawLine(seq = 0), "{broken"))))
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence("[1,2]"))))
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence("{\"seq\":0}"))))
    }

    @Test
    fun decode_rejectsIncompleteOrInconsistentParts() {
        // missing part 1 of 2
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence(rawLine(p = 0, n = 2)))))
        // p out of range
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence(rawLine(p = 2, n = 2)))))
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence(rawLine(p = -1, n = 2)))))
        // n changes within one seq
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence(rawLine(p = 0, n = 2), rawLine(p = 1, n = 3)))))
        // role changes within one seq
        assertEquals(Reject.CORRUPT, rejected(pageOf(fence(rawLine(p = 0, n = 2), rawLine(p = 1, n = 2, role = "\"assistant\"")))))
    }

    @Test
    fun decode_toleratesBlankLinesAndWindowsNewlines() {
        val raw = BackupTranscript.encode(listOf(line(0, "a"), line(1, "b")))
        val spaced = raw.replace("\n", "\n\n\n").replace("\n", "\r\n")
        // blank lines inside the fence, CRLF everywhere
        assertEquals(listOf("a", "b"), decodeOk(BackupTranscript.header("sid").replace("\n", "\r\n") + "\r\n\r\n" + spaced).lines.map { it.text })
    }

    @Test
    fun encode_neverEmitsRawBackticksFromText() {
        val out = BackupTranscript.encode(listOf(line(0, "```` ``` ` `x` ```kotlin\ncode\n```")))
        val body = out.lines().filter { it.startsWith("{") }.joinToString("\n")
        assertFalse(body.contains('`'))
        assertFalse(body.contains('<') || body.contains('>') || body.contains('&'))
        assertTrue(out.lines().first().startsWith("```"))
        assertEquals(2, out.lines().count { it.startsWith("```") })
        assertEquals("```` ``` ` `x` ```kotlin\ncode\n```", decodeOk(pageOf(out)).lines.single().text)
    }

    @Test
    fun encode_neverWritesEmptyBlocks_andNoRawNewlinesInsideLines() {
        val out = BackupTranscript.encode(listOf(line(0, "\n\r\u2028\n")))
        val inner = out.lines().drop(1).dropLast(1)
        assertTrue(inner.isNotEmpty() && inner.all { it.isNotBlank() })
        assertEquals("", BackupTranscript.encode(emptyList()))
    }

    @Test
    fun decode_readsRealFetchedPage_headerPlusTwoAppendedBlocks() {
        val fixture = javaClass.classLoader!!.getResourceAsStream("notion-backup/fetch-page-edge-cases.json")!!.readBytes().decodeToString()
        val fetched = Json.parseToJsonElement(fixture).jsonObject["text"]!!.jsonPrimitive.content
        val prefix = fetched.substring(0, fetched.indexOf("<content>") + "<content>".length)
        val a = BackupTranscript.encode(listOf(line(0, "hello ``` <b>"), line(1, "z".repeat(3100), role = "assistant")))
        val b = BackupTranscript.encode(listOf(line(2, "bye")))
        // Notion normalises the language name (text -> txt) and separates blocks with blank lines
        val page = prefix + "\n" + BackupTranscript.header("spike-sync") + "\n\n" + a + "\n\n" + b + "\n</content>\n</page>\n"
        val ok = decodeOk(page)
        assertEquals("spike-sync", ok.syncId)
        assertEquals(listOf("hello ``` <b>", "z".repeat(3100), "bye"), ok.lines.map { it.text })
        // language name is ignored, whatever Notion returns
        assertEquals(ok, decodeOk(page.replace("```txt", "```javascript")))
        // text outside code blocks is ignored
        assertEquals(ok, decodeOk("intro\n" + page + "\ntrailing text\n"))
    }

    @Test
    fun decode_neverThrows_onGarbageAndTruncation() {
        val valid = BackupTranscript.header("sid") + "\n\n" + BackupTranscript.encode(awkward.mapIndexed { i, t -> line(i, t) })
        val rnd = Random(42)
        for (cut in 0..valid.length step 7) BackupTranscript.decode(valid.substring(0, cut))
        repeat(300) {
            val s = StringBuilder(valid)
            repeat(1 + rnd.nextInt(6)) { s.setCharAt(rnd.nextInt(s.length), "{}[]\"`\\,:\n0x".random(rnd)) }
            BackupTranscript.decode(s.toString())
        }
        repeat(300) { BackupTranscript.decode(String(CharArray(rnd.nextInt(200)) { (rnd.nextInt(0x10000)).toChar() })) }
        repeat(100) { BackupTranscript.decode("```txt\n" + "{".repeat(rnd.nextInt(100000)) + "\n```") }
    }

    @Test
    fun encode_boundsEmittedLineLength_afterEscaping() {
        val texts = listOf("<".repeat(4000), "`".repeat(4000), "&>".repeat(2000), "\u0001\n".repeat(2000), "<`\u0000".repeat(1000))
        for (t in texts) {
            val out = BackupTranscript.encode(listOf(line(7, t, emotion = "joy", llm = "fugu")))
            val lines = out.lines().filter { it.startsWith("{") }
            assertTrue(lines.size > 1)
            for (l in lines) assertTrue("len ${l.length}", l.length <= BackupTranscript.MAX_LINE_CHARS)
            assertEquals(t, decodeOk(pageOf(out)).lines.single().text)
        }
        // maximal emotion / llm still fit
        val out = BackupTranscript.encode(listOf(line(1, "<".repeat(3000), emotion = "e".repeat(64), llm = "l".repeat(256))))
        assertTrue(out.lines().filter { it.startsWith("{") }.all { it.length <= BackupTranscript.MAX_LINE_CHARS })
    }

    @Test
    fun decode_rejectsOverlongEmotionAndLlm() {
        fun raw(emotion: String, llm: String) =
            "{\"seq\":0,\"p\":0,\"n\":1,\"role\":\"user\",\"text\":\"t\",\"emotion\":\"$emotion\",\"at\":1,\"llm\":\"$llm\"}"
        assertTrue(BackupTranscript.decode(pageOf(fence(raw("e".repeat(64), "l".repeat(256)))), Limits()) is Decoded.Ok)
        assertEquals(Reject.TOO_LARGE, rejected(pageOf(fence(raw("e".repeat(65), "l")))))
        assertEquals(Reject.TOO_LARGE, rejected(pageOf(fence(raw("e", "l".repeat(257))))))
    }

    @Test
    fun decode_countsEmotionAndLlmInTotal() {
        val page = pageOf(fence(
            "{\"seq\":0,\"p\":0,\"n\":1,\"role\":\"user\",\"text\":\"t\",\"emotion\":\"${"e".repeat(60)}\",\"at\":1,\"llm\":null}",
        ))
        assertEquals(Reject.TOO_LARGE, rejected(page, Limits(maxTotalChars = 60)))
        assertTrue(BackupTranscript.decode(page, Limits(maxTotalChars = 61)) is Decoded.Ok)
    }

    @Test
    fun encode_rejectsOverlongEmotionAndLlm() {
        assertThrowsIae { BackupTranscript.encode(listOf(line(0, "a", emotion = "e".repeat(65)))) }
        assertThrowsIae { BackupTranscript.encode(listOf(line(0, "a", llm = "l".repeat(257)))) }
    }

    @Test
    fun decode_unknownVersion_winsOverShapeChecks() {
        assertEquals(Reject.UNKNOWN_VERSION, rejected(fence("{\"v\":2,\"other\":[1,2]}")))
        assertEquals(Reject.UNKNOWN_VERSION, rejected(fence("{\"v\":2}")))
        assertEquals(Reject.UNKNOWN_VERSION, rejected(fence("{\"v\":99999999999999999999,\"sync\":\"s\"}")))
        assertEquals(Reject.UNKNOWN_VERSION, rejected(fence("{\"v\":3,\"sync\":\"s\"}", "extra second line")))
        assertEquals(Reject.CORRUPT, rejected(fence("{\"v\":0,\"sync\":\"s\"}")))
        assertEquals(Reject.CORRUPT, rejected(fence("{\"v\":-5,\"sync\":\"s\"}")))
        assertEquals(Reject.CORRUPT, rejected(fence("{\"v\":\"2\",\"sync\":\"s\"}")))
    }

    @Test
    fun decode_ignoresTrailingSectionAfterContent_realFixture() {
        val fixture = javaClass.classLoader!!.getResourceAsStream("notion-backup/fetch-page-codeblock.json")!!.readBytes().decodeToString()
        val fetched = Json.parseToJsonElement(fixture).jsonObject["text"]!!.jsonPrimitive.content
        val prefix = fetched.substring(0, fetched.indexOf("<content>") + "<content>".length)
        val suffix = fetched.substring(fetched.indexOf("</content>"))
        assertTrue(suffix.contains("parent-data-source-schema"))
        val body = "\n" + BackupTranscript.header("s") + "\n\n" + BackupTranscript.encode(listOf(line(0, "a"))) + "\n"
        assertEquals(listOf("a"), decodeOk(prefix + body + suffix).lines.map { it.text })
        // a hostile schema section with an unterminated fence / garbage block must not matter
        val hostile = "$suffix\n```sql\nnot json\n"
        assertEquals(listOf("a"), decodeOk(prefix + body + hostile).lines.map { it.text })
    }

    @Test
    fun encode_rejectsLinesThatDecodeWouldReject() {
        assertThrowsIae { BackupTranscript.encode(listOf(line(0, "a", role = "system"))) }
        assertThrowsIae { BackupTranscript.encode(listOf(line(-1, "a"))) }
        assertThrowsIae { BackupTranscript.encode(listOf(line(0, "a".repeat(Limits().maxMessageChars + 1)))) }
        assertTrue(BackupTranscript.encode(listOf(line(0, "a".repeat(Limits().maxMessageChars)))).isNotEmpty())
    }

    @Test
    fun unpairedSurrogates_roundTrip() {
        val t = "a\uD800b\uDC00c\uD83D"
        val out = BackupTranscript.encode(listOf(line(0, t)))
        assertTrue(out.contains("\\ud800"))
        assertEquals(t, decodeOk(pageOf(out)).lines.single().text)
    }

    @Test
    fun decode_rejectsJoinedMessageOverLimit_whenEveryPartFits() {
        val page = pageOf(BackupTranscript.encode(listOf(line(0, "a".repeat(3000)))))
        assertEquals(Reject.TOO_LARGE, rejected(page, Limits(maxMessageChars = 2000)))
        assertTrue(BackupTranscript.decode(page, Limits(maxMessageChars = 3000)) is Decoded.Ok)
    }

    private fun assertThrowsIae(block: () -> Unit) {
        try {
            block()
        } catch (e: IllegalArgumentException) {
            return
        }
        throw AssertionError("expected IllegalArgumentException")
    }

    // ---- I1 / T3: generous limits, and helpers that make every stored value encodable ----------------------------

    @Test
    fun defaultLimits_areTheDocumentedOnes() {
        assertEquals(Limits(maxMessages = 20_000, maxMessageChars = 200_000, maxTotalChars = 8_000_000), Limits())
    }

    @Test
    fun fitText_cutsOverLongTextToTheLimitWithTheMarker() {
        val max = Limits().maxMessageChars
        val long = "a".repeat(250_000)
        val fitted = BackupTranscript.fitText(long)
        assertEquals(max, fitted.length)
        assertTrue(fitted.endsWith(BackupTranscript.TRUNCATION_MARKER))
        assertEquals("a".repeat(max - BackupTranscript.TRUNCATION_MARKER.length), fitted.removeSuffix(BackupTranscript.TRUNCATION_MARKER))
        val exact = "b".repeat(max)
        assertTrue(exact === BackupTranscript.fitText(exact))
        // never splits a surrogate pair at the cut
        val cut = max - BackupTranscript.TRUNCATION_MARKER.length
        val pairs = "a".repeat(cut - 1) + "😀".repeat(10)
        val f = BackupTranscript.fitText(pairs + "x".repeat(max))
        assertEquals("a".repeat(cut - 1) + BackupTranscript.TRUNCATION_MARKER, f)
        assertEquals(long.take(cut) + BackupTranscript.TRUNCATION_MARKER, decodeOk(pageOf(BackupTranscript.encode(listOf(line(0, fitted))))).lines.single().text)
    }

    @Test
    fun fitLabels_makeAnyEmotionAndLlmEncodable() {
        for (c in listOf("`", "<", "&", "\u0000", "\"", "😀")) {
            val (e, l) = BackupTranscript.fitLabels(c.repeat(64), c.repeat(256))
            val out = BackupTranscript.encode(listOf(line(Int.MAX_VALUE / 8, "t", role = "assistant", emotion = e, at = Long.MIN_VALUE, llm = l)))
            val back = decodeOk(pageOf(out), Limits(maxMessages = Int.MAX_VALUE / 8)).lines.single()
            assertEquals(e, back.emotion)
            assertEquals(l, back.llmLabel)
            assertTrue(c, l!!.isNotEmpty() && c.repeat(256).startsWith(l))
            assertFalse(l.last().isHighSurrogate())
        }
        assertEquals("joy" to "ANTHROPIC:claude", BackupTranscript.fitLabels("joy", "ANTHROPIC:claude"))
        assertEquals(null to null, BackupTranscript.fitLabels(null, null))
        assertEquals("e".repeat(64) to "l".repeat(256), BackupTranscript.fitLabels("e".repeat(70), "l".repeat(300)))
    }
}
