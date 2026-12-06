package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.RestoredMessage
import uk.nordtek.characterchat.data.BackupStateDao
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionWriteException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Per-cycle limits of [BackupCatchUp]. A listing page costs 1 call, reading a page 2 (the page and its parent check). */
data class BackupPullConfig(
    val maxCalls: Int = 20,
    val maxListPages: Int = 5,
    val maxReads: Int = 5,
    /** Conversations older than this (by the page's last update) are not imported automatically. */
    val autoImportWindow: Duration = Duration.ofDays(30),
)

/** What the settings screen shows: when the last successful check was and how many conversations need the manual restore. */
data class PullStatus(val lastCheckedAt: Instant?, val importableCount: Int, val failed: Boolean = false)

/**
 * One catch-up cycle against the backup database (see the design: 追いつき). Runs inside [BackupSync.syncAll]'s lock.
 * The listing says which pages changed; only those are read. Everything read is untrusted: it is decoded with the
 * default limits and a page that is refused changes nothing, is not read again at the same version, and its
 * conversation is not written to. Imports and appends only move `writtenSeq` forward; nothing is ever written back.
 */
class BackupCatchUp(
    private val writer: BackupWriter,
    private val chats: ChatRepository,
    private val state: BackupStateDao,
    private val characters: CharacterRepository,
    private val isBusy: (sessionId: Long) -> Boolean,
    private val config: BackupPullConfig = BackupPullConfig(),
    private val clock: Clock = Clock.systemUTC(),
    /** Reading and decoding a (possibly huge, untrusted) page runs here, never on the caller's thread. */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CatchUp {
    private val _status = MutableStateFlow(PullStatus(lastCheckedAt = null, importableCount = 0))
    val status: StateFlow<PullStatus> = _status

    /** Pages (not conversations we hold) whose import was refused, by the update time seen. In memory: one more read after a restart. */
    private val refusedImports = ConcurrentHashMap<String, Long>()

    private class Budget(val config: BackupPullConfig) {
        var calls = 0
        var reads = 0
        fun canRead() = reads < config.maxReads && calls + READ_COST <= config.maxCalls
        fun spendRead() { reads++; calls += READ_COST }
    }

    private sealed interface Read {
        data class Ok(val decoded: BackupTranscript.Decoded) : Read
        data object Failed : Read
        data object FailedTransient : Read
    }

    override suspend fun run(db: String): CatchUpOutcome {
        val dbKey = NotionIds.normalize(db) ?: db
        val budget = Budget(config)
        val rows = ArrayList<BackupSessionSummary>()
        var complete = false
        try {
            var cursor: String? = null
            var pages = 0
            while (pages < config.maxListPages && budget.calls < config.maxCalls) {
                budget.calls++
                pages++
                val page = writer.listSessions(db, cursor)
                rows += page.items
                cursor = page.nextCursor
                if (cursor == null) { complete = true; break }
            }
        } catch (e: NotionWriteException) {
            diag("listing failed: ${e.kind} ${e.message} cause=${e.cause?.let { it::class.simpleName }}")
            _status.value = _status.value.copy(failed = true)
            val transient = e.kind == NotionWriteException.Kind.TRANSIENT
            // transient: write nothing to pages we could not check, try again later. Permanent (the listing cannot be
            // understood): checking will not start to work by itself, so do not stop the backup too (the chain protects the pages).
            return CatchUpOutcome(if (transient) emptySet() else null, transientFailure = transient)
        }
        val byPage = HashMap<String, BackupSessionSummary>()
        for (r in rows) byPage.putIfAbsent(r.pageId, r)

        val confirmed = HashSet<Long>()
        var transient = false
        val owners = state.pageOwners()
        // most recently active first: the read budget must reach the conversation in use before old ones
        for (o in owners.filter { !it.deleted && it.databaseId?.let { d -> NotionIds.normalize(d) ?: d } == dbKey }.sortedByDescending { it.lastActivityAt }) {
            // not listed: gone from Notion (the writer reports that) or beyond the pages read this cycle: nothing to pull, writing is allowed
            val row = byPage[o.pageId]
            if (row == null) { confirmed += o.sessionId; continue }
            when (pullOne(o.sessionId, db, row, budget)) {
                Pulled.CONFIRMED -> confirmed += o.sessionId
                Pulled.TRANSIENT -> transient = true
                Pulled.SKIPPED -> {}
            }
        }

        val importable = importNew(db, dbKey, rows, owners.map { it.pageId }.toSet(), budget)
        _status.value = PullStatus(clock.instant(), importable, failed = false)
        return CatchUpOutcome(confirmed, transient)
    }

    private fun diag(message: String) {
        try { android.util.Log.w("BackupCatchUp", message) } catch (_: Throwable) { } // no-op in JVM unit tests
    }

    private enum class Pulled { CONFIRMED, SKIPPED, TRANSIENT }

    private suspend fun pullOne(sessionId: Long, db: String, row: BackupSessionSummary, budget: Budget): Pulled {
        if (isBusy(sessionId)) return Pulled.SKIPPED
        val session = chats.liveSession(sessionId) ?: return Pulled.SKIPPED
        val st = state.get(sessionId) ?: return Pulled.SKIPPED
        val local = chats.messagesOf(sessionId)
        val updated = row.lastUpdated.epochSecond
        // read when the page changed since this device last read or wrote it (update time or count); a count that merely
        // disagrees with the lines actually on the page is read once, not every cycle
        if (updated == st.knownUpdated && row.messageCount == st.knownCount) return Pulled.CONFIRMED
        if (updated == st.rejectedUpdated) return Pulled.SKIPPED
        if (!budget.canRead()) return Pulled.SKIPPED
        budget.spendRead()
        suspend fun refuse(): Pulled { state.upsert(st.copy(rejectedUpdated = updated)); return Pulled.SKIPPED }
        val decoded = when (val r = read(db, row.pageId)) {
            Read.FailedTransient -> return Pulled.TRANSIENT
            Read.Failed -> return refuse() // a page that cannot be read at this version is not read again until it changes
            is Read.Ok -> r.decoded
        }
        suspend fun known(): Unit = state.get(sessionId)?.let { state.upsert(it.copy(knownCount = row.messageCount)) } ?: Unit
        if (decoded !is BackupTranscript.Decoded.Ok || decoded.syncId != session.syncId) return refuse()
        return when (val plan = CatchUpPlanner.plan(local, decoded.lines)) {
            CatchUpPlan.Gap -> refuse()
            CatchUpPlan.InSync -> {
                state.upsert(st.copy(knownUpdated = updated, knownCount = row.messageCount))
                Pulled.CONFIRMED
            }
            is CatchUpPlan.Append ->
                if (chats.appendPulled(sessionId, local.size, plan.lines.map(::restored), updated)) { known(); Pulled.CONFIRMED } else Pulled.SKIPPED
            is CatchUpPlan.Diverge ->
                if (chats.divergeToBranch(sessionId, plan.at, local.size, plan.pageTail.map(::restored), updated, clock.instant()) != null) { known(); Pulled.CONFIRMED } else Pulled.SKIPPED
        }
    }

    /** Imports conversations this device does not have; returns how many cannot be imported automatically (manual restore). */
    private suspend fun importNew(db: String, dbKey: String, rows: List<BackupSessionSummary>, ownedPages: Set<String>, budget: Budget): Int {
        // one candidate per syncId: the longer page, then the newer one
        val best = HashMap<String, BackupSessionSummary>()
        for (r in rows) {
            if (r.syncId.isBlank() || r.pageId in ownedPages) continue
            val cur = best[r.syncId]
            if (cur == null || r.messageCount > cur.messageCount || (r.messageCount == cur.messageCount && r.lastUpdated > cur.lastUpdated)) best[r.syncId] = r
        }
        val local = characters.observeAll().first()
        val cutoff = clock.instant().minus(config.autoImportWindow)
        var manual = 0
        for (r in best.values.sortedByDescending { it.lastUpdated }) {
            if (chats.hasSyncId(r.syncId)) continue
            val matching = local.filter { it.displayName.trim() == r.characterName.trim() }
            val character = matching.singleOrNull()
            if (character == null || r.lastUpdated < cutoff) { manual++; continue }
            val updated = r.lastUpdated.epochSecond
            if (refusedImports[r.pageId] == updated) continue
            if (!budget.canRead()) continue
            budget.spendRead()
            val decoded = when (val read = read(db, r.pageId)) {
                is Read.Ok -> read.decoded
                Read.Failed -> { refusedImports[r.pageId] = updated; continue } // unreadable at this version: not again until it changes
                Read.FailedTransient -> continue
            }
            val ok = decoded as? BackupTranscript.Decoded.Ok
            if (ok == null || ok.syncId != r.syncId || CatchUpPlanner.plan(emptyList(), ok.lines) == CatchUpPlan.Gap) {
                refusedImports[r.pageId] = updated
                continue
            }
            if (chats.hasSyncId(ok.syncId)) continue
            val title = r.title.trim().let { t ->
                if (t.isEmpty()) "${character.displayName}の会話" else t.take(t.offsetByCodePoints(0, minOf(MAX_TITLE, t.codePointCount(0, t.length))))
            }
            val created = chats.importSynced(character.id, title, ok.syncId, clock.instant(), ok.lines.map(::restored), r.pageId, dbKey, updated)
                ?: continue // a manual restore got there first
            state.get(created.id)?.let { state.upsert(it.copy(knownCount = r.messageCount)) }
        }
        return manual
    }

    private suspend fun read(db: String, pageId: String): Read = withContext(dispatcher) {
        val content = try {
            writer.readPage(db, pageId)
        } catch (e: NotionWriteException) {
            return@withContext if (e.kind == NotionWriteException.Kind.TRANSIENT) Read.FailedTransient else Read.Failed
        }
        Read.Ok(BackupTranscript.decode(content))
    }

    private fun restored(l: BackupTranscript.Line) =
        RestoredMessage(l.role, l.text, l.emotion?.let(Emotion::fromTag), Instant.ofEpochMilli(l.createdAt), l.llmLabel)

    private companion object {
        const val READ_COST = 2
        const val MAX_TITLE = 100
    }
}
