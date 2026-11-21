package uk.nordtek.characterchat.memory.backup

import org.junit.Assert.assertEquals
import org.junit.Test
import uk.nordtek.characterchat.chat.MessageRow
import uk.nordtek.characterchat.memory.backup.BackupTranscript.Line
import java.time.Instant

class CatchUpPlannerTest {
    private fun local(vararg texts: String, from: Int = 0): List<MessageRow> = texts.mapIndexed { i, t ->
        MessageRow(
            id = 100L + i, sessionId = 1, role = if ((from + i) % 2 == 0) "user" else "assistant", text = t, emotion = "joy",
            createdAt = Instant.ofEpochMilli(1_000L + from + i), seq = from + i, llmLabel = "P:long-label",
        )
    }

    private fun page(vararg texts: String, from: Int = 0): List<Line> = texts.mapIndexed { i, t ->
        Line(from + i, if ((from + i) % 2 == 0) "user" else "assistant", t, null, 1_000L + from + i, null)
    }

    @Test
    fun identicalOrShorterPage_isInSync() {
        assertEquals(CatchUpPlan.InSync, CatchUpPlanner.plan(local("a", "b", "c"), page("a", "b", "c")))
        assertEquals(CatchUpPlan.InSync, CatchUpPlanner.plan(local("a", "b", "c"), page("a", "b")))
        assertEquals(CatchUpPlan.InSync, CatchUpPlanner.plan(local("a", "b", "c"), emptyList()))
        assertEquals(CatchUpPlan.InSync, CatchUpPlanner.plan(emptyList(), emptyList()))
    }

    @Test
    fun longerPageWithTheSamePrefix_appendsOnlyTheMissingLines() {
        val p = page("a", "b", "c", "d", "e")
        assertEquals(CatchUpPlan.Append(p.drop(2)), CatchUpPlanner.plan(local("a", "b"), p))
        assertEquals(CatchUpPlan.Append(p), CatchUpPlanner.plan(emptyList(), p))
    }

    @Test
    fun anyDifferingField_divergesAtTheFirstDifferentSeq() {
        val p = page("a", "b", "c", "d")
        val base = local("a", "b", "c", "d")
        fun diverge(l: List<MessageRow>, at: Int, pg: List<Line> = p) =
            assertEquals(CatchUpPlan.Diverge(at, pg.drop(at)), CatchUpPlanner.plan(l, pg))
        diverge(local("a", "b", "X", "d"), 2)                                                          // text
        diverge(base.mapIndexed { i, m -> if (i == 1) m.copy(role = "user") else m }, 1)                  // role
        diverge(base.mapIndexed { i, m -> if (i == 3) m.copy(createdAt = Instant.ofEpochMilli(5)) else m }, 3) // time
        diverge(local("a", "X"), 1)                                                                    // page longer than local
        diverge(local("a", "X", "c", "d", "e", "f"), 1)                                                // local longer than page
        diverge(local("X", "b"), 0)
    }

    @Test
    fun emotionAndLlmLabelAreNotCompared() {
        val p = page("a", "b")
        val l = local("a", "b").map { it.copy(emotion = "angry", llmLabel = null) }
        assertEquals(CatchUpPlan.InSync, CatchUpPlanner.plan(l, p))
    }

    @Test
    fun overlongLocalText_isComparedInTheFormTheBackupWrites() {
        val long = "a".repeat(BackupTranscript.Limits().maxMessageChars + 500)
        val written = BackupTranscript.fitText(long)
        val l = local(long)
        assertEquals(CatchUpPlan.InSync, CatchUpPlanner.plan(l, page(written)))
        assertEquals(CatchUpPlan.Diverge(0, page("a")), CatchUpPlanner.plan(l, page("a")))
    }

    @Test
    fun pageSeqsThatAreNotContiguousFromZero_areAGap() {
        val missing = listOf(Line(0, "user", "a", null, 1_000, null), Line(1, "assistant", "b", null, 1_001, null), Line(3, "assistant", "d", null, 1_003, null))
        assertEquals(CatchUpPlan.Gap, CatchUpPlanner.plan(local("a"), missing))
        assertEquals(CatchUpPlan.Gap, CatchUpPlanner.plan(local("a"), page("b", "c", from = 1)))
        // a gap is a gap even when the lines present would diverge
        assertEquals(CatchUpPlan.Gap, CatchUpPlanner.plan(local("zzz"), missing))
    }
}
