package uk.nordtek.characterchat.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import uk.nordtek.characterchat.mcp.ToolResult
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
class NotionToolCallTest {
    @Test
    fun failureLog_carriesToolKindAndLength_neverTheContent() = runBlocking {
        ShadowLog.clear()
        // Notion may echo the request (validation errors): the transcript text must not reach logcat (M1)
        val echoed = "validation_error: body.content should be ... SECRET-TRANSCRIPT-TEXT"
        val host = FakeRawHost { _, _ -> ToolResult(echoed, true) }
        try {
            NotionToolCall.call(host, "notion1__notion-update-page", "{}", 5.seconds)
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.PERMANENT, e.kind)
        }
        val logs = ShadowLog.getLogsForTag("NotionToolCall")
        assertEquals(1, logs.size)
        val msg = logs.single().msg
        assertFalse(msg, msg.contains("SECRET"))
        assertFalse(msg, msg.contains("validation"))
        assertTrue(msg, msg.contains("notion1__notion-update-page"))
        assertTrue(msg, msg.contains("PERMANENT"))
        assertTrue(msg, msg.contains("${echoed.length}"))
    }
}
