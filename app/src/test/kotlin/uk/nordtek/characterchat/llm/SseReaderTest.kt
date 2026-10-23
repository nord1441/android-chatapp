package uk.nordtek.characterchat.llm

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class SseReaderTest {
    private fun src(s: String) = Buffer().writeUtf8(s)

    @Test fun lineExactlyAtLimitWorks() {
        val line = "data: " + "a".repeat(14) // 20 bytes
        assertEquals(listOf("a".repeat(14)), SseReader.dataLines(src("$line\n\n"), 20, 1000).toList())
        assertEquals(listOf("a".repeat(14)), SseReader.dataLines(src(line), 20, 1000).toList()) // no trailing newline
        assertEquals(listOf("a".repeat(14)), SseReader.dataLines(src("$line\r\n"), 20, 1000).toList())
    }

    @Test fun lineOneOverLimitThrows() {
        for (text in listOf("data: " + "a".repeat(15) + "\n", "data: " + "a".repeat(15))) {
            try { SseReader.dataLines(src(text), 20, 1000).toList(); fail("expected limit") } catch (_: SseLimitExceededException) {}
        }
    }

    @Test fun totalCapStopsManySmallLines() {
        val text = "data: x\n".repeat(100)
        try { SseReader.dataLines(src(text), 20, 100).toList(); fail("expected limit") } catch (_: SseLimitExceededException) {}
        assertEquals(100, SseReader.dataLines(src(text), 20, 800).toList().size)
    }
}
