package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.nordtek.characterchat.chat.FakeLlmClient
import uk.nordtek.characterchat.llm.LlmEvent
import uk.nordtek.characterchat.llm.LlmMessage

@OptIn(ExperimentalCoroutinesApi::class)
class SummarizerTest {
    private fun client(vararg chunks: String) =
        FakeLlmClient(responses = listOf(chunks.map { LlmEvent.TextDelta(it) } + LlmEvent.Done("end_turn")))

    @Test
    fun summaryWithoutTitle() = runTest {
        val c = client("天気の話を", "した。\n明日は晴れ。")
        val s = Summarizer({ c }, { "model-x" }).summarize("明日の天気は？", "晴れだよ！", wantTitle = false)
        assertEquals(Summary("", "天気の話をした。\n明日は晴れ。"), s)
        val req = c.requests.single()
        assertEquals("model-x", req.model)
        assertTrue(req.tools.isEmpty())
        val user = (req.messages.single() as LlmMessage.User).text
        assertTrue(user.contains("明日の天気は？"))
        assertTrue(user.contains("晴れだよ！"))
        assertTrue(req.system.contains("要約"))
        assertTrue(!req.system.contains("タイトル"))
    }

    @Test
    fun firstLineIsTitleWhenWanted() = runTest {
        val c = client("天気の相談\n", "明日の天気を聞いた。\n晴れの予報。")
        val s = Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = true)
        assertEquals(Summary("天気の相談", "明日の天気を聞いた。\n晴れの予報。"), s)
        assertTrue(c.requests.single().system.contains("タイトル"))
    }

    @Test
    fun tolerantParsing() = runTest {
        val c = client("\n# タイトル：**天気の相談とその後の予定についての長い話の記録**\n\n- 要約: 明日は晴れ。\n")
        val s = Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = true)!!
        assertEquals("天気の相談とその後の予定についての長い話", s.title)
        assertEquals(20, s.title.codePointCount(0, s.title.length))
        assertEquals("明日は晴れ。", s.text)
    }

    @Test
    fun singleLineWithTitleWantedUsesItForBoth() = runTest {
        val c = client("天気の話")
        assertEquals(Summary("天気の話", "天気の話"), Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = true))
    }

    @Test
    fun blankOutputIsNull() = runTest {
        assertNull(Summarizer({ client("  \n \n") }, { "m" }).summarize("u", "a", wantTitle = false))
        assertNull(Summarizer({ client() }, { "m" }).summarize("u", "a", wantTitle = true))
    }

    @Test
    fun noClientIsNull() = runTest {
        assertNull(Summarizer({ null }, { "m" }).summarize("u", "a", wantTitle = false))
    }

    @Test
    fun exceptionIsNull() = runTest {
        val c = FakeLlmClient { flow { emit(LlmEvent.TextDelta("x")); throw IllegalStateException("secret key sk-123") } }
        assertNull(Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = false))
        assertNull(Summarizer({ throw RuntimeException("boom") }, { "m" }).summarize("u", "a", wantTitle = false))
    }

    @Test
    fun timeoutIsNull() = runTest {
        val c = FakeLlmClient { flow<LlmEvent> { awaitCancellation() } }
        assertNull(Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = false))
    }

    @Test
    fun foreignTimeoutCancellationIsNull() = runTest {
        val c = FakeLlmClient { flow<LlmEvent> { kotlinx.coroutines.withTimeout(10) { kotlinx.coroutines.delay(5_000) } } }
        assertNull(Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = false))
        val c2 = FakeLlmClient { flow<LlmEvent> { throw CancellationException("foreign") } }
        assertNull(Summarizer({ c2 }, { "m" }).summarize("u", "a", wantTitle = false))
    }

    @Test
    fun cancellationPropagates() = runTest {
        val c = FakeLlmClient { flow<LlmEvent> { awaitCancellation() } }
        var result: Any? = "unset"
        var caught: Throwable? = null
        val job = launch {
            try {
                result = Summarizer({ c }, { "m" }).summarize("u", "a", wantTitle = false)
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        runCurrent()
        advanceTimeBy(1_000)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(caught is CancellationException)
        assertEquals("unset", result)
    }

    @Test
    fun inputsAreTruncated() = runTest {
        val c = client("ok")
        Summarizer({ c }, { "m" }).summarize("あ".repeat(5000), "い".repeat(5000), wantTitle = false)
        val user = (c.requests.single().messages.single() as LlmMessage.User).text
        assertTrue(user.count { it == 'あ' } <= Summarizer.MAX_INPUT_CHARS)
        assertTrue(user.count { it == 'い' } <= Summarizer.MAX_INPUT_CHARS)
        assertTrue(user.count { it == 'あ' } >= Summarizer.MAX_INPUT_CHARS - 1)
    }
}
