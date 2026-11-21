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
        "https://example.com/a?b=c&d=e", "<script>", "&amp; &#x41;", "cr\r\nlf ps  tab\t nul\u0000 del\u007f", "",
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
        val out = BackupTranscript.encode(listOf(line(0, "\n\r \n")))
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
}
