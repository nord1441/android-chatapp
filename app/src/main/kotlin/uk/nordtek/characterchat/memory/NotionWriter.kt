package uk.nordtek.characterchat.memory

import java.time.Instant

/**
 * The app's own Notion writes (spec §10). The real implementation (Task 16B) routes every call through
 * [NotionScopePolicy]; callers pass text that is already neutralized with [NotionText].
 *
 * Failures should be reported as [NotionWriteException]. Implementations must not leak a CancellationException
 * except when the caller is cancelled (wrap internal `withTimeout` as TRANSIENT); a leaked one is nevertheless
 * treated by MemoryRecorder as a TRANSIENT failure when the caller is still active.
 */
interface NotionWriter {
    /** Creates the (empty) session page in the user's database and returns its page id (dashless 32-hex lowercase). */
    suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant): String

    /** Appends one bullet (already neutralized by the caller) to the end of the page. */
    suspend fun appendSummary(pageId: String, text: String, at: Instant)

    /** Idempotent: makes sure the DB has the properties the app writes. Called by settings (not by the recorder). */
    suspend fun ensureDatabaseProperties(databaseId: String)
}

/** [Kind.TRANSIENT] is retried with backoff; [Kind.PERMANENT] fails the op immediately. */
class NotionWriteException(val kind: Kind, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Kind { TRANSIENT, PERMANENT }
}
