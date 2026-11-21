package uk.nordtek.characterchat.memory.backup

import uk.nordtek.characterchat.chat.MessageRow

/** What a backup page means for one local conversation (see [CatchUpPlanner.plan]). */
sealed interface CatchUpPlan {
    /** The page agrees with the local history and is not ahead of it. */
    data object InSync : CatchUpPlan

    /** The page is ahead: the lines after the local history's last message. */
    data class Append(val lines: List<BackupTranscript.Line>) : CatchUpPlan

    /** Messages from seq [at] on differ; [pageTail] is the page's side of it (lines from seq [at]). */
    data class Diverge(val at: Int, val pageTail: List<BackupTranscript.Line>) : CatchUpPlan

    /** The page's seqs are not 0.. without holes: it cannot be imported (all or nothing). */
    data object Gap : CatchUpPlan
}

object CatchUpPlanner {
    /**
     * [local] is the conversation's messages in seq order (seq 0..n-1), [page] the decoded lines (ascending seq).
     * Role, text and time are compared, the text in the form the backup writes ([BackupTranscript.fitText]); the
     * emotion tag and the LLM label are not (the label can be shortened on write).
     */
    fun plan(local: List<MessageRow>, page: List<BackupTranscript.Line>): CatchUpPlan {
        if (page.withIndex().any { (i, l) -> l.seq != i }) return CatchUpPlan.Gap
        for (i in 0 until minOf(local.size, page.size)) {
            val m = local[i]
            val p = page[i]
            if (m.role != p.role || BackupTranscript.fitText(m.text) != p.text || m.createdAt.toEpochMilli() != p.createdAt) {
                return CatchUpPlan.Diverge(i, page.drop(i))
            }
        }
        return if (page.size > local.size) CatchUpPlan.Append(page.drop(local.size)) else CatchUpPlan.InSync
    }
}
