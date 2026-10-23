package uk.nordtek.characterchat.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.PendingOpDao
import uk.nordtek.characterchat.data.PendingOpEntity
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class FlushResult { DONE, RETRY } // RETRY = something transient is left in the queue

/**
 * Long-term memory (spec §10): one Notion page per session, one summary bullet appended per turn, through a
 * persistent queue so a failure never blocks the chat and ops are replayed in order.
 *
 * Design:
 * - A session's first turn queues CREATE_PAGE (creates an EMPTY page) followed by a normal APPEND carrying the
 *   first summary; every later turn queues one APPEND. The APPEND resolves its page id from the session row when
 *   it runs (rows are only soft-deleted, so a locally deleted session's ops still complete).
 * - Delivery is AT-LEAST-ONCE: if the process dies after Notion accepted an op but before its row is removed,
 *   the op runs again (a duplicate bullet or page is possible; a lost one is not).
 * - [flush] is serialized by a [Mutex]: a concurrent caller waits for the running pass and then runs its own
 *   pass (usually finding nothing to do), so no op ever executes twice concurrently.
 * - Turns are serialized by a second, fair [Mutex] held from reading the session through summarizing to the
 *   enqueue transaction, so overlapping turns are queued in call order and only one CREATE_PAGE is ever pending.
 *   A slow summary delays later turns' enqueue (never their order). The inline flush runs AFTER that lock is
 *   released. `withLock` releases the lock on cancellation and on any exception, so record() never leaves it held.
 * - Cancellation: only the CALLER's cancellation propagates. A CancellationException raised while the caller is
 *   still active (e.g. a writer's internal `withTimeout`) is a TRANSIENT failure in [flush] and a summarizer
 *   failure in [onTurnComplete].
 */
class MemoryRecorder(
    private val writer: NotionWriter,
    private val summarizer: Summarizer,
    private val chats: ChatRepository,
    private val pending: PendingOpDao,
    private val databaseId: () -> String?,
    private val scheduler: FlushScheduler,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val mutex = Mutex()
    private val turnMutex = Mutex()

    /**
     * Records one finished turn. Never throws, except [CancellationException] when the caller is cancelled. Any
     * other Throwable (Errors included) is swallowed on purpose: memory recording is best effort and must never
     * break the chat. It suspends on the summarizer (and on earlier turns of this recorder) and, when the queue
     * was empty, on one inline flush attempt, so callers launch it off the chat's path.
     */
    suspend fun onTurnComplete(
        session: SessionRow, characterName: String, llmLabel: String, userText: String, assistantText: String, now: Instant,
    ) {
        try {
            val wasEmpty = turnMutex.withLock { enqueueTurn(session, characterName, llmLabel, userText, assistantText, now) }
                ?: return
            schedule()
            // Inline only when nothing older is queued, so this turn can never overtake earlier ops.
            if (wasEmpty && flush() == FlushResult.RETRY) schedule() // re-arm in case a running worker ignored the KEEP enqueue
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
        } catch (_: Throwable) {
            // Swallowed by contract (see KDoc).
        }
    }

    /** Summarizes and queues the turn; returns whether the queue was empty before, or null when not configured. */
    private suspend fun enqueueTurn(
        session: SessionRow, characterName: String, llmLabel: String, userText: String, assistantText: String, now: Instant,
    ): Boolean? {
        val db = databaseId()?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        val current = chats.get(session.id) ?: session // the caller's row may predate a page created by an earlier turn
        // Whether a CREATE is really inserted is decided inside the enqueue transaction; ask for a title whenever
        // the session has no page yet so a CREATE can always be built.
        val needsPage = current.notionPageId == null
        val summary = summarizer.summarize(userText, assistantText, wantTitle = needsPage)
        val text = summary?.text?.let(NotionText::summary)?.takeIf { it.isNotBlank() }
            ?: fallbackSummary(userText, assistantText)
        val created = clock.millis()
        val create = if (!needsPage) null else run {
            val title = summary?.title?.let(NotionText::title)?.takeIf { it.isNotBlank() }
                ?: NotionText.title("$characterName ${TITLE_TIME.format(now.atZone(zone))}")
            val payload = CreatePagePayload(
                databaseId = db, title = title, characterName = NotionText.title(characterName),
                llmLabel = NotionText.title(llmLabel), startedAt = current.startedAt.toEpochMilli(),
            )
            PendingOpEntity(sessionId = session.id, kind = PendingKind.CREATE_PAGE,
                payloadJson = JSON.encodeToString(payload), createdAt = created)
        }
        val append = PendingOpEntity(sessionId = session.id, kind = PendingKind.APPEND,
            payloadJson = JSON.encodeToString(AppendPayload(text, now.toEpochMilli())), createdAt = created)
        return pending.enqueueTurn(create, append)
    }

    private fun schedule() {
        try {
            scheduler.schedule()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // WorkManager unavailable: the queue is persisted and the next turn / app start reschedules.
        }
    }

    private fun fallbackSummary(userText: String, assistantText: String): String {
        val raw = "ユーザー: ${userText.ellipsize(FALLBACK_PART)}\nキャラ: ${assistantText.ellipsize(FALLBACK_PART)}"
        val n = NotionText.summary(raw)
        return if (n.codePointCount(0, n.length) <= FALLBACK_MAX) n else n.substring(0, n.offsetByCodePoints(0, FALLBACK_MAX - 1)) + "…"
    }

    /** Runs PENDING ops in id order (see class doc). DONE when nothing PENDING is left that could still run. */
    suspend fun flush(): FlushResult = mutex.withLock {
        val blocked = HashSet<Long>() // sessions with a transient failure: their later ops wait (order kept)
        val seen = HashSet<Long>()
        while (true) {
            // Re-read each step: ops enqueued meanwhile are picked up, and cascaded FAILED ops are never stale.
            val op = pending.listPending().firstOrNull { it.sessionId !in blocked && it.id !in seen } ?: break
            seen += op.id
            if (!execute(op)) blocked += op.sessionId
        }
        if (blocked.isEmpty()) FlushResult.DONE else FlushResult.RETRY
    }

    /** False when the op stays PENDING after a transient failure (its session must stop for this pass). */
    private suspend fun execute(op: PendingOpEntity): Boolean {
        try {
            when (op.kind) {
                PendingKind.CREATE_PAGE -> {
                    val p = decode<CreatePagePayload>(op)
                    val id = writer.createSessionPage(p.databaseId, p.title, p.characterName, p.llmLabel, Instant.ofEpochMilli(p.startedAt))
                    val pageId = NotionIds.normalize(id)
                        ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "invalid page id")
                    pending.completeCreatePage(op.id, op.sessionId, pageId, p.title, NotionIds.normalize(p.databaseId))
                }
                PendingKind.APPEND -> {
                    val p = decode<AppendPayload>(op)
                    val pageId = chats.get(op.sessionId)?.notionPageId
                        ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "page not created")
                    writer.appendSummary(pageId, p.summaryText, Instant.ofEpochMilli(p.at))
                    pending.delete(op.id)
                }
            }
            return true
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e // the caller was cancelled: leave the op untouched
            return failed(op, e) // foreign (e.g. the writer's own timeout): transient
        } catch (e: Exception) {
            return failed(op, e)
        }
    }

    /** Records a failed attempt; false when the op stays PENDING (transient), true when it is now FAILED. */
    private suspend fun failed(op: PendingOpEntity, e: Exception): Boolean {
        val attempts = op.attempts + 1
        val error = errorText(e)
        val permanent = (e as? NotionWriteException)?.kind == NotionWriteException.Kind.PERMANENT || attempts >= MAX_ATTEMPTS
        if (!permanent) {
            pending.updateState(op.id, PendingStatus.PENDING, attempts, error)
            return false
        }
        pending.fail(op.id, op.sessionId, attempts, error, cascade = op.kind == PendingKind.CREATE_PAGE, cascadeError = DEPENDENT_ERROR)
        return true
    }

    private inline fun <reified T> decode(op: PendingOpEntity): T = try {
        JSON.decodeFromString<T>(op.payloadJson)
    } catch (e: Exception) {
        throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "corrupt payload", e)
    }

    /** Re-queues every FAILED op (see [PendingOpDao.retryFailed]); the caller schedules a flush. Returns how many. */
    suspend fun retryFailed(): Int = pending.retryFailed()

    fun pendingCount(): Flow<Int> = pending.observeCount()

    fun failedOps(): Flow<List<PendingOpEntity>> = pending.observeFailed()

    companion object {
        const val MAX_ATTEMPTS = 8
        private const val FALLBACK_PART = 120
        private const val FALLBACK_MAX = 300
        private const val ERROR_MAX = 160
        private const val DEPENDENT_ERROR = "ページを作成できなかったため実行できません"
        private val TITLE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Short, inert error text. Messages of foreign exceptions are never stored (they may carry secrets). */
        private fun errorText(e: Exception): String = when (e) {
            is NotionWriteException -> NotionText.title("${e.kind}: ${e.message.orEmpty()}").take(ERROR_MAX)
            else -> e.javaClass.simpleName.ifEmpty { "Exception" }.take(ERROR_MAX)
        }

        private fun String.ellipsize(max: Int): String =
            if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max)) + "…"
    }
}
