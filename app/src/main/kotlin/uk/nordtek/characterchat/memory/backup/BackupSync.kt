package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.MessageRow
import uk.nordtek.characterchat.data.BackupStateDao
import uk.nordtek.characterchat.data.BackupStateEntity
import uk.nordtek.characterchat.data.BackupStatus
import uk.nordtek.characterchat.memory.FlushResult
import uk.nordtek.characterchat.memory.FlushScheduler
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionText
import uk.nordtek.characterchat.memory.NotionWriteException
import java.time.Clock
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What the sync may do right now; read on every pass (settings and the Notion connection can change at any time). */
interface BackupConfig {
    fun enabled(): Boolean
    fun databaseId(): String?
    /** Only sessions started at/after this epoch millis are backed up (0 = everything). */
    fun notBefore(): Long

    /** Catch up with the other devices' pages (and write only what was confirmed) before writing; off = write blindly as before. */
    fun pullEnabled(): Boolean = false
}

/**
 * Brings this device up to date with the backup database before [BackupSync] writes. [confirmed] holds the sessions
 * with a page whose page was checked this pass (up to date or caught up): only those may be written to; null = there is
 * nothing to gate on (the listing is unusable), so everything is written as before and the hash chain protects the pages.
 * Sessions without a page are always writable. [transientFailure] makes the pass a RETRY.
 */
fun interface CatchUp {
    suspend fun run(db: String): CatchUpOutcome
}

data class CatchUpOutcome(val confirmed: Set<Long>?, val transientFailure: Boolean)

/**
 * State-based chat backup (not a queue): every pass looks at each session whose messages are ahead of its
 * `backup_state.writtenSeq` or whose page is in another database (see [BackupStateDao.dirtySessionIds]), creates the Notion page if it has none, and appends the missing messages in chunks of at
 * most [CHUNK] per call. `writtenSeq` advances only after a chunk was accepted, so a crash in between resends lines;
 * [BackupTranscript.decode] drops the duplicates by seq. A transient failure keeps the session PENDING (other
 * sessions continue, result RETRY); a permanent one or [MAX_ATTEMPTS] makes it FAILED until [retryFailed].
 * Serialized by a [Mutex]. Only the CALLER's cancellation propagates; a foreign one is a transient failure.
 */
class BackupSync(
    private val chats: ChatRepository,
    private val state: BackupStateDao,
    private val writer: BackupWriter,
    private val characterName: suspend (Long) -> String?,
    private val config: BackupConfig,
    private val scheduler: FlushScheduler,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val catchUp: CatchUp? = null,
) {
    private val mutex = Mutex()

    /** DONE = nothing transient left (FAILED sessions do not count); RETRY = at least one session must be retried. */
    suspend fun syncAll(): FlushResult = mutex.withLock {
        if (!config.enabled()) return FlushResult.DONE
        val db = config.databaseId()?.trim()?.takeIf { it.isNotEmpty() } ?: return FlushResult.DONE
        var retry = false
        // catching up comes first (same lock): a session with a page is only written after its page was checked
        var confirmed: Set<Long>? = null
        if (config.pullEnabled() && catchUp != null) {
            try {
                val outcome = catchUp.run(db)
                confirmed = outcome.confirmed
                if (outcome.transientFailure) retry = true
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                confirmed = emptySet(); retry = true
            } catch (_: Exception) {
                confirmed = emptySet(); retry = true
            }
        }
        for (id in state.dirtySessionIds(config.notBefore(), key(db))) {
            if (confirmed != null && id !in confirmed && hasPageIn(id, db)) continue
            if (!syncOne(id, db)) retry = true
        }
        if (retry) FlushResult.RETRY else FlushResult.DONE
    }

    /** True when the session's page is in [db] (a session whose page is in another database gets a fresh page there). */
    private suspend fun hasPageIn(id: Long, db: String): Boolean {
        val st = state.get(id) ?: return false
        return st.pageId != null && st.databaseId?.let(::key) == key(db)
    }

    /** Wakes the background worker only. */
    fun requestSync() {
        try {
            scheduler.schedule()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // WorkManager unavailable: the next turn / app start asks again.
        }
    }

    /** Puts every FAILED session back to PENDING; the caller requests a sync. Returns how many. */
    suspend fun retryFailed(): Int = state.retryFailed()

    /** False when the session must be retried later (transient failure). */
    private suspend fun syncOne(id: Long, db: String): Boolean {
        try {
            syncSession(id, db)
            return true
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            return safeFailed(id, e)
        } catch (e: Exception) {
            return safeFailed(id, e)
        }
    }

    /** The bookkeeping itself may fail (database): then this session is just retried, the pass goes on. */
    private suspend fun safeFailed(id: Long, e: Exception): Boolean =
        try {
            failed(id, e)
        } catch (c: CancellationException) {
            if (!currentCoroutineContext().isActive) throw c
            false
        } catch (_: Exception) {
            false
        }

    private suspend fun syncSession(id: Long, db: String) {
        val session = chats.liveSession(id) ?: return
        val dbKey = key(db)
        var st = state.get(id) ?: BackupStateEntity(id, pageId = null, databaseId = null)
        if (st.pageId != null && st.databaseId?.let(::key) != dbKey) {
            st = st.copy(pageId = null, databaseId = null, writtenSeq = -1, knownUpdated = 0, rejectedUpdated = -1, knownCount = 0) // the user switched databases: start over there
        }
        val messages = chats.messagesOf(id)
        val todo = messages.filter { it.seq > st.writtenSeq }
        if (todo.isEmpty()) return
        val bySeq = messages.associateBy { it.seq }

        if (st.pageId == null) {
            val name = characterName(session.characterId) ?: UNKNOWN_CHARACTER
            val title = session.title.ifBlank { "$name ${TITLE_TIME.format(session.startedAt.atZone(zone))}" }
            val llm = messages.lastOrNull { it.role == "assistant" }?.llmLabel.orEmpty()
            val created = writer.createSessionPage(
                db, cut(title, TITLE_MAX), cut(name, NAME_MAX), cut(llm, BackupTranscript.MAX_LLM_CHARS),
                session.startedAt, BackupTranscript.header(session.syncId),
            )
            val pageId = NotionIds.normalize(created)
                ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "invalid page id")
            st = st.copy(pageId = pageId, databaseId = dbKey, writtenSeq = -1, knownUpdated = 0, rejectedUpdated = -1, knownCount = 0)
            state.upsert(st)
        }
        val pageId = checkNotNull(st.pageId)
        for (chunk in todo.chunked(CHUNK)) {
            if (chats.liveSession(id) == null) return // deleted meanwhile: nothing more to do
            val markdown = try {
                BackupTranscript.encode(chunk.map { line(it, bySeq[it.seq - 1]) })
            } catch (e: IllegalArgumentException) {
                throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "transcript line cannot be encoded")
            }
            val last = chunk.last().seq
            writer.appendTranscript(db, pageId, markdown, last + 1, clock.instant())
            // Another device may have written between our last check and this write (its lines then sit on a chain ours does
            // not continue): the page is left unverified, so the next catch-up reads it once and finds out.
            st = st.copy(writtenSeq = last, attempts = 0, status = BackupStatus.PENDING, lastError = null, knownUpdated = 0, knownCount = 0)
            state.upsert(st)
        }
    }

    private fun key(id: String): String = NotionIds.normalize(id) ?: id

    /** Over-long text is cut with a marker and labels are fitted, so any stored message encodes (I1 / T3). */
    private fun line(m: MessageRow, prev: MessageRow? = null): BackupTranscript.Line {
        val (emotion, llm) = BackupTranscript.fitLabels(m.emotion, m.llmLabel)
        // the chain: "" for the first message, else the hash of the previous one as it is written (omitted when it is unknown)
        val prevHash = if (m.seq == 0) "" else prev?.let { BackupTranscript.chainHash(line(it)) }
        return BackupTranscript.Line(m.seq, m.role, BackupTranscript.fitText(m.text), emotion, m.createdAt.toEpochMilli(), llm, prevHash)
    }

    /** Records a failed attempt; false when the session stays PENDING (transient), true when it is now FAILED. */
    private suspend fun failed(id: Long, e: Exception): Boolean {
        val cur = state.get(id) ?: BackupStateEntity(id, pageId = null, databaseId = null)
        val attempts = cur.attempts + 1
        val permanent = (e as? NotionWriteException)?.kind == NotionWriteException.Kind.PERMANENT || attempts >= MAX_ATTEMPTS
        state.upsert(cur.copy(attempts = attempts, status = if (permanent) BackupStatus.FAILED else BackupStatus.PENDING, lastError = errorText(e)))
        return permanent
    }

    companion object {
        const val MAX_ATTEMPTS = 8
        /** Messages per appendTranscript call. */
        const val CHUNK = 50
        private const val TITLE_MAX = 100
        private const val NAME_MAX = 100
        private const val ERROR_MAX = 160
        private const val UNKNOWN_CHARACTER = "不明"
        private val TITLE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        /** Short, inert error text. Messages of foreign exceptions are never stored (they may carry secrets). */
        private fun errorText(e: Exception): String = when (e) {
            is NotionWriteException -> NotionText.title("${e.kind}: ${e.message.orEmpty()}").take(ERROR_MAX)
            else -> e.javaClass.simpleName.ifEmpty { "Exception" }.take(ERROR_MAX)
        }

        /** Plain truncation to [max] code points (property labels, not transcript content). */
        private fun cut(s: String, max: Int): String =
            if (s.codePointCount(0, s.length) <= max) s else s.substring(0, s.offsetByCodePoints(0, max))
    }
}
