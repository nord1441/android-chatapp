package uk.nordtek.characterchat.memory

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.FakeLlmClient
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.llm.LlmClient
import uk.nordtek.characterchat.llm.LlmEvent
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class FakeNotionWriter : NotionWriter {
    sealed interface Call {
        data class Create(val databaseId: String, val title: String, val characterName: String, val llmLabel: String, val startedAt: Instant) : Call
        data class Append(val pageId: String, val text: String, val at: Instant) : Call
    }

    /** Every attempted call, in order. */
    val attempts = mutableListOf<Call>()
    /** Calls that completed successfully, in order. */
    val done = mutableListOf<Call>()
    /** Runs before a call succeeds; throw to fail it, suspend to hold it. */
    var script: suspend (Call) -> Unit = {}
    private var nextPage = 1

    override suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant): String {
        val c = Call.Create(databaseId, title, characterName, llmLabel, startedAt)
        attempts += c
        script(c)
        done += c
        return pageId(nextPage++)
    }

    override suspend fun appendSummary(pageId: String, text: String, at: Instant) {
        val c = Call.Append(pageId, text, at)
        attempts += c
        script(c)
        done += c
    }

    override suspend fun ensureDatabaseProperties(databaseId: String) = error("not used by the recorder")

    companion object {
        fun pageId(n: Int) = "%032x".format(n)
    }
}

class FakeFlushScheduler : FlushScheduler {
    var count = 0
    override fun schedule() { count++ }
}

fun transient(msg: String = "offline") = NotionWriteException(NotionWriteException.Kind.TRANSIENT, msg)
fun permanent(msg: String = "forbidden") = NotionWriteException(NotionWriteException.Kind.PERMANENT, msg)

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MemoryRecorderTest {
    private lateinit var db: AppDatabase
    private lateinit var chats: ChatRepository
    private val writer = FakeNotionWriter()
    private val scheduler = FakeFlushScheduler()
    private var databaseId: String? = DB
    private var llm: LlmClient? = null
    private val t0 = Instant.parse("2026-01-01T12:00:00Z")
    private val zone: ZoneId = ZoneOffset.ofHours(9)
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)

    /** Each summarizer call answers "<title>\n<summary>" (title line only used when asked for). */
    private val llmReplies = ArrayDeque<String>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        chats = ChatRepository(db.chatDao(), uk.nordtek.characterchat.chat.DirAttachmentFiles(java.nio.file.Files.createTempDirectory("att").toFile()))
        llm = FakeLlmClient { _ ->
            flow {
                emit(LlmEvent.TextDelta(llmReplies.removeFirstOrNull() ?: "要約"))
                emit(LlmEvent.Done("end_turn"))
            }
        }
    }

    @After
    fun tearDown() = db.close()

    private fun recorder() = MemoryRecorder(
        writer = writer,
        summarizer = Summarizer({ llm }, { "m" }),
        chats = chats,
        pending = db.pendingOpDao(),
        databaseId = { databaseId },
        scheduler = scheduler,
        clock = clock,
        zone = zone,
    )

    private suspend fun turn(r: MemoryRecorder, s: SessionRow, n: Int, character: String = "Miku", at: Instant = t0.plusSeconds(n.toLong())) =
        r.onTurnComplete(s, character, "Claude", "質問$n", "回答$n", at)

    private suspend fun ops() = db.pendingOpDao().listAll()
    private fun page(n: Int) = FakeNotionWriter.pageId(n)
    private fun appends() = writer.done.filterIsInstance<FakeNotionWriter.Call.Append>()
    private fun creates() = writer.done.filterIsInstance<FakeNotionWriter.Call.Create>()

    @Test
    fun firstTurnCreatesEmptyPageThenAppendsSummary() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        llmReplies += "天気の相談\n明日は晴れ。"
        turn(r, s, 1)

        assertEquals(
            listOf(
                FakeNotionWriter.Call.Create(DB, "天気の相談", "Miku", "Claude", t0),
                FakeNotionWriter.Call.Append(page(1), "明日は晴れ。", t0.plusSeconds(1)),
            ),
            writer.done,
        )
        val row = chats.get(s.id)!!
        assertEquals(page(1), row.notionPageId)
        assertEquals("天気の相談", row.title)
        assertTrue(ops().isEmpty())
        assertTrue(scheduler.count >= 1)
    }

    @Test
    fun laterTurnsAppendOnlyEvenWithStaleSessionRow() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0) // stale: notionPageId stays null in this object
        llmReplies += listOf("題\n一", "二", "三")
        turn(r, s, 1); turn(r, s, 2); turn(r, s, 3)

        assertEquals(1, creates().size)
        assertEquals(listOf("一", "二", "三"), appends().map { it.text })
        assertTrue(appends().all { it.pageId == page(1) })
        val systems = (llm as FakeLlmClient).requests.map { it.system }
        assertTrue(systems[0].contains("タイトル"))
        assertFalse(systems[1].contains("タイトル"))
    }

    @Test
    fun notConfiguredDoesNothing() = runBlocking {
        val s = chats.startSession(1, t0)
        for (id in listOf(null, "", "  ")) {
            databaseId = id
            turn(recorder(), s, 1)
        }
        assertTrue(writer.attempts.isEmpty())
        assertTrue(ops().isEmpty())
        assertEquals(0, scheduler.count)
        assertTrue((llm as FakeLlmClient).requests.isEmpty())
    }

    @Test
    fun summarizerFailureUsesFallback() = runBlocking {
        llm = null
        val r = recorder()
        val s = chats.startSession(1, t0)
        r.onTurnComplete(s, "Miku", "Claude", "長い質問".repeat(200), "<b>答え</b>", t0)

        val create = creates().single()
        assertEquals("Miku 2026-01-01 21:00", create.title)
        val text = appends().single().text
        assertTrue(text, text.startsWith("ユーザー: 長い質問"))
        assertTrue(text, text.contains("\nキャラ: ‹b›答え‹/b›"))
        assertTrue(text.codePointCount(0, text.length) <= 300)
        assertEquals("Miku 2026-01-01 21:00", chats.get(s.id)!!.title)
    }

    @Test
    fun blankSummaryUsesFallbackToo() = runBlocking {
        llmReplies += "   "
        val r = recorder()
        turn(r, chats.startSession(1, t0), 1)
        assertTrue(appends().single().text.startsWith("ユーザー: 質問1"))
    }

    @Test
    fun offlineThenOnline() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() }
        turn(r, s, 1)
        assertEquals(1, writer.attempts.size) // inline attempt of CREATE only
        turn(r, s, 2)
        assertEquals(1, writer.attempts.size) // queue was not empty: no inline flush
        assertEquals(listOf(PendingKind.CREATE_PAGE, PendingKind.APPEND, PendingKind.APPEND), ops().map { it.kind })
        assertEquals(3, r.pendingCount().first())
        assertEquals(1, ops()[0].attempts)

        writer.script = {}
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(1, creates().size)
        assertEquals(listOf(page(1), page(1)), appends().map { it.pageId })
        assertEquals(listOf(t0.plusSeconds(1), t0.plusSeconds(2)), appends().map { it.at })
        assertEquals(0, r.pendingCount().first())
        assertTrue(ops().isEmpty())
        assertEquals(page(1), chats.get(s.id)!!.notionPageId)
    }

    @Test
    fun orderingPerSessionAndIsolationBetweenSessions() = runBlocking {
        val r = recorder()
        val s1 = chats.startSession(1, t0)
        val s2 = chats.startSession(2, t0)
        var failA = true
        writer.script = { c -> if (failA && c is FakeNotionWriter.Call.Create && c.characterName == "A") throw transient() }
        turn(r, s1, 1, "A")   // inline: CREATE(s1) fails
        turn(r, s1, 2, "A")
        turn(r, s2, 3, "B")
        turn(r, s1, 4, "A")
        // queue: CREATE(s1) APPEND(s1) APPEND(s1) CREATE(s2) APPEND(s2) APPEND(s1)
        assertEquals(FlushResult.RETRY, r.flush())
        val s1Times = setOf(t0.plusSeconds(1), t0.plusSeconds(2), t0.plusSeconds(4))
        assertTrue("no APPEND of s1 may run before its CREATE", writer.attempts.none { it is FakeNotionWriter.Call.Append && it.at in s1Times })
        assertEquals(listOf("B"), creates().map { it.characterName })
        assertEquals(1, appends().size) // s2's
        assertEquals(page(1), appends().single().pageId)
        assertEquals(page(1), chats.get(s2.id)!!.notionPageId)
        assertEquals(4, ops().size) // CREATE(s1) + 3 APPEND(s1) remain; s2 is done
        assertEquals(2, ops().first().attempts)

        failA = false
        assertEquals(FlushResult.DONE, r.flush())
        val s1Appends = appends().drop(1)
        assertEquals(listOf(page(2), page(2), page(2)), s1Appends.map { it.pageId })
        assertEquals(listOf(t0.plusSeconds(1), t0.plusSeconds(2), t0.plusSeconds(4)), s1Appends.map { it.at })
        assertEquals(page(2), chats.get(s1.id)!!.notionPageId)
    }

    @Test
    fun permanentCreateFailureFailsDependentsOnly() = runBlocking {
        val r = recorder()
        val s1 = chats.startSession(1, t0)
        val s2 = chats.startSession(2, t0)
        var calls = 0
        writer.script = { c ->
            if (++calls == 1) throw transient()
            if (c is FakeNotionWriter.Call.Create && c.characterName == "A") throw permanent("no access to https://x")
        }
        turn(r, s1, 1, "A") // inline fails transiently (first call)
        turn(r, s1, 2, "A")
        turn(r, s2, 3, "B")
        assertEquals(FlushResult.DONE, r.flush())

        val failed = r.failedOps().first()
        assertEquals(listOf(PendingKind.CREATE_PAGE, PendingKind.APPEND, PendingKind.APPEND), failed.map { it.kind })
        assertTrue(failed.all { it.sessionId == s1.id && it.status == PendingStatus.FAILED })
        assertEquals(2, failed[0].attempts)
        val err = failed[0].lastError!!
        assertFalse(err, err.contains("://"))
        assertTrue(err.length <= 200)
        assertEquals(0, r.pendingCount().first())
        assertEquals(listOf("B"), creates().map { it.characterName })
        assertTrue(writer.attempts.none { it is FakeNotionWriter.Call.Append && it.pageId != page(1) })
        assertNull(chats.get(s1.id)!!.notionPageId)

        // A later turn for s1 gets a fresh CREATE (the failed one no longer counts as pending).
        writer.script = {}
        llmReplies += "新タイトル\n本文"
        turn(r, s1, 4, "A")
        assertEquals("新タイトル", creates().last().title)
        assertEquals(page(2), chats.get(s1.id)!!.notionPageId)
        assertEquals("本文", appends().last().text)
    }

    @Test
    fun retryFailedResetsFailedOpsIncludingDependentsAndTheyRunAgain() = runBlocking {
        val r = recorder()
        val s1 = chats.startSession(1, t0)
        var failCreate = true
        writer.script = { c -> if (failCreate && c is FakeNotionWriter.Call.Create) throw permanent("no access") }
        turn(r, s1, 1, "A")
        turn(r, s1, 2, "A")
        // turn 1: CREATE + APPEND (cascade); turn 2 queued a fresh CREATE (the failed one no longer counts) + APPEND
        assertEquals(4, r.failedOps().first().size)

        failCreate = false
        assertEquals(4, r.retryFailed()) // the redundant second CREATE is dropped, the rest re-queued
        val reset = ops()
        assertEquals(3, reset.size)
        assertTrue(reset.all { it.status == PendingStatus.PENDING && it.attempts == 0 && it.lastError == null })
        assertEquals(3, r.pendingCount().first())
        assertEquals(0, r.failedOps().first().size)

        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(1, creates().size)
        assertEquals(2, appends().size)
        assertEquals(page(1), chats.get(s1.id)!!.notionPageId)
        assertTrue(ops().isEmpty())
    }

    @Test
    fun retryFailedWithNothingFailedIsANoOp() = runBlocking {
        val r = recorder()
        assertEquals(0, r.retryFailed())
        val s1 = chats.startSession(1, t0)
        writer.script = { throw transient() }
        turn(r, s1, 1)
        val before = ops()
        assertEquals(0, r.retryFailed()) // transient ops are PENDING already and keep their attempts
        assertEquals(before, ops())
    }

    @Test
    fun retryFailedDoesNotRecreateAPageThatAFreshCreateAlreadyMade() = runBlocking {
        val r = recorder()
        val s1 = chats.startSession(1, t0)
        var failCreate = true
        writer.script = { c -> if (failCreate && c is FakeNotionWriter.Call.Create) throw permanent("no access") }
        turn(r, s1, 1, "A") // CREATE#1 FAILED + APPEND FAILED
        failCreate = false
        llmReplies += "新タイトル\n本文"
        turn(r, s1, 2, "A") // fresh CREATE#2 succeeds
        assertEquals(1, creates().size)
        assertEquals(page(1), chats.get(s1.id)!!.notionPageId)

        r.retryFailed()
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals("a superseded CREATE must not produce a second page", 1, creates().size)
        assertTrue(appends().all { it.pageId == page(1) })
        assertTrue(ops().isEmpty())
    }

    @Test
    fun retryFailedKeepsOnlyTheOldestCreatePerSession() = runBlocking {
        val r = recorder()
        val s1 = chats.startSession(1, t0)
        var failCreate = true
        writer.script = { c -> if (failCreate && c is FakeNotionWriter.Call.Create) throw permanent("no access") }
        turn(r, s1, 1, "A") // CREATE#1 + APPEND failed
        writer.script = { throw transient() }
        turn(r, s1, 2, "A") // fresh CREATE#2 + APPEND stay PENDING
        writer.script = {}
        failCreate = false
        r.retryFailed()
        assertEquals(1, ops().count { it.kind == PendingKind.CREATE_PAGE })
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(1, creates().size)
        assertEquals(2, appends().size)
    }

    @Test
    fun permanentAppendFailureDoesNotBlockLaterAppends() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        chats.setNotionPage(s.id, EXISTING)
        writer.script = { throw transient() }
        turn(r, s, 1); turn(r, s, 2)
        writer.script = { c -> if (c is FakeNotionWriter.Call.Append && c.at == t0.plusSeconds(1)) throw permanent() }
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(listOf(t0.plusSeconds(2)), appends().map { it.at })
        assertEquals(1, r.failedOps().first().size)
    }

    @Test
    fun attemptsAreCapped() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() }
        turn(r, s, 1) // attempt 1 (inline)
        repeat(MemoryRecorder.MAX_ATTEMPTS - 2) { assertEquals(FlushResult.RETRY, r.flush()) }
        assertEquals(MemoryRecorder.MAX_ATTEMPTS - 1, ops().first().attempts)
        assertEquals(FlushResult.DONE, r.flush()) // 8th attempt -> FAILED, dependents FAILED
        assertEquals(MemoryRecorder.MAX_ATTEMPTS, writer.attempts.size)
        assertEquals(listOf(PendingStatus.FAILED, PendingStatus.FAILED), ops().map { it.status })
        assertEquals(MemoryRecorder.MAX_ATTEMPTS, ops().first().attempts)
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(MemoryRecorder.MAX_ATTEMPTS, writer.attempts.size)
    }

    @Test
    fun concurrentFlushesNeverRunAnOpTwice() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        writer.script = { c -> if (c is FakeNotionWriter.Call.Create) { entered.complete(Unit); gate.await() } }
        val turnJob = launch(Dispatchers.Default) { turn(r, s, 1) } // inline flush holds the lock
        withTimeout(5_000) { entered.await() }
        val results = List(3) { CompletableDeferred<FlushResult>() }
        val jobs = results.map { d -> launch(Dispatchers.Default) { d.complete(r.flush()) } }
        delay(300)
        assertEquals(1, writer.attempts.size)
        assertTrue(results.none { it.isCompleted })
        gate.complete(Unit)
        withTimeout(5_000) { turnJob.join(); jobs.forEach { it.join() } }
        assertEquals(1, creates().size)
        assertEquals(1, appends().size)
        assertEquals(2, writer.attempts.size)
        assertTrue(results.all { it.getCompleted() == FlushResult.DONE })
    }

    @Test
    fun newRecorderOverSameDatabaseResumesQueue() = runBlocking {
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() }
        val r1 = recorder()
        turn(r1, s, 1); turn(r1, s, 2)
        // "process death": a brand-new recorder over the same DB
        writer.script = {}
        val r2 = recorder()
        assertEquals(3, r2.pendingCount().first())
        assertEquals(FlushResult.DONE, r2.flush())
        assertEquals(1, creates().size)
        assertEquals(listOf(t0.plusSeconds(1), t0.plusSeconds(2)), appends().map { it.at })
    }

    @Test
    fun resumedSessionAppendsToExistingPage() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        chats.setNotionPage(s.id, EXISTING)
        turn(r, chats.get(s.id)!!, 1)
        assertTrue(creates().isEmpty())
        assertEquals(listOf(EXISTING), appends().map { it.pageId })
        assertFalse((llm as FakeLlmClient).requests.single().system.contains("タイトル"))
    }

    @Test
    fun softDeletedSessionsPendingAppendStillRuns() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        chats.setNotionPage(s.id, EXISTING)
        writer.script = { throw transient() }
        turn(r, s, 1)
        chats.deleteLocal(s.id)
        writer.script = {}
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(listOf(EXISTING), appends().map { it.pageId })
    }

    @Test
    fun softDeletedSessionsPendingCreateAndAppendStillRun() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() }
        turn(r, s, 1)
        chats.deleteLocal(s.id)
        writer.script = {}
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(1, creates().size)
        assertEquals(listOf(page(1)), appends().map { it.pageId })
        assertTrue(chats.hasNotionPage(page(1)))
    }

    @Test
    fun pendingCountFlowUpdates() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        assertEquals(0, r.pendingCount().first())
        writer.script = { throw transient() }
        turn(r, s, 1)
        assertEquals(2, r.pendingCount().first())
        turn(r, s, 2)
        assertEquals(3, r.pendingCount().first())
        writer.script = {}
        r.flush()
        assertEquals(0, r.pendingCount().first())
    }

    @Test
    fun noExceptionEscapesAndErrorIsSanitized() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw RuntimeException("Bearer secret-token-123") }
        turn(r, s, 1) // must not throw
        val op = ops().first()
        assertEquals(PendingStatus.PENDING, op.status)
        assertEquals(1, op.attempts)
        assertFalse(op.lastError!!, op.lastError!!.contains("secret"))
        assertEquals(FlushResult.RETRY, r.flush())
    }

    @Test
    fun schedulerFailureDoesNotEscapeAndInlineFlushStillRuns() = runBlocking {
        val r = MemoryRecorder(writer, Summarizer({ llm }, { "m" }), chats, db.pendingOpDao(), { DB },
            object : FlushScheduler { override fun schedule() = throw IllegalStateException("WorkManager not initialized") },
            clock, zone)
        turn(r, chats.startSession(1, t0), 1)
        assertEquals(1, appends().size)
    }

    @Test
    fun cancellationDuringInlineFlushPropagatesAndLeavesOpPending() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        val entered = CompletableDeferred<Unit>()
        writer.script = { entered.complete(Unit); awaitCancellation() }
        val job = launch(Dispatchers.Default) { turn(r, s, 1) }
        withTimeout(5_000) { entered.await() }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        val all = ops()
        assertEquals(2, all.size)
        assertTrue(all.all { it.status == PendingStatus.PENDING && it.attempts == 0 && it.lastError == null })
        // and both locks were released
        writer.script = {}
        assertEquals(FlushResult.DONE, r.flush())
        withTimeout(5_000) { turn(r, s, 2) }
        assertEquals(2, appends().size)
    }

    // ---------------- review fix round 1 ----------------

    /** Turn 1's summary blocks on [gate]; later calls answer immediately. */
    private fun slowFirstSummary(entered: CompletableDeferred<Unit>, gate: CompletableDeferred<Unit>) {
        llm = FakeLlmClient { i ->
            flow {
                if (i == 0) { entered.complete(Unit); gate.await() }
                emit(LlmEvent.TextDelta("題$i\n要約$i"))
                emit(LlmEvent.Done("end_turn"))
            }
        }
    }

    @Test
    fun overlappingTurnsAreSerializedOneCreateInTurnOrder() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() } // keep everything queued so the ops can be inspected
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        slowFirstSummary(entered, gate)
        val t1 = launch(Dispatchers.Default) { turn(r, s, 1) }
        withTimeout(5_000) { entered.await() }
        val t2 = launch(Dispatchers.Default) { turn(r, s, 2) }
        delay(300) // turn 2 would overtake turn 1 here without serialization
        gate.complete(Unit)
        withTimeout(5_000) { t1.join(); t2.join() }

        val queued = ops()
        assertEquals(listOf(PendingKind.CREATE_PAGE, PendingKind.APPEND, PendingKind.APPEND), queued.map { it.kind })
        writer.script = {}
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(1, creates().size)
        assertEquals(listOf(t0.plusSeconds(1), t0.plusSeconds(2)), appends().map { it.at })
        assertTrue(appends().all { it.pageId == page(1) })
        assertEquals(page(1), chats.get(s.id)!!.notionPageId)
    }

    @Test
    fun createFailingPermanentlyWhileTurnSummarizesGetsFreshCreate() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() }
        turn(r, s, 1) // CREATE1 + APPEND1 pending
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        llm = FakeLlmClient { _ ->
            flow {
                entered.complete(Unit); gate.await()
                emit(LlmEvent.TextDelta("新題\n本文2")); emit(LlmEvent.Done("end_turn"))
            }
        }
        val t2 = launch(Dispatchers.Default) { turn(r, s, 2) } // sees CREATE1 pending while summarizing
        withTimeout(5_000) { entered.await() }
        writer.script = { c -> if (c is FakeNotionWriter.Call.Create) throw permanent() }
        assertEquals(FlushResult.DONE, r.flush()) // CREATE1 + APPEND1 -> FAILED
        writer.script = {}
        gate.complete(Unit)
        withTimeout(5_000) { t2.join() }

        // turn 2 decided inside the enqueue transaction: no page, no pending CREATE -> a fresh CREATE, not a lone APPEND
        assertEquals(listOf(PendingStatus.FAILED, PendingStatus.FAILED), ops().map { it.status })
        assertEquals("新題", creates().single().title)
        assertEquals(listOf(t0.plusSeconds(2)), appends().map { it.at })
        assertEquals(page(1), chats.get(s.id)!!.notionPageId)
    }

    @Test
    fun turnAfterFailedCreateEnqueuesFreshCreate() = runBlocking {
        val r = recorder()
        val s = chats.startSession(1, t0)
        writer.script = { throw transient() }
        turn(r, s, 1); turn(r, s, 2) // CREATE1, APPEND1, APPEND2
        writer.script = { throw permanent() }
        assertEquals(FlushResult.DONE, r.flush())
        assertEquals(3, r.failedOps().first().size)
        writer.script = {}
        turn(r, s, 3)
        assertEquals(1, creates().size)
        assertEquals(listOf(t0.plusSeconds(3)), appends().map { it.at })
        assertEquals(0, r.pendingCount().first())
    }

    @Test
    fun completeCreatePageNeverMovesSessionToSecondPage() = runBlocking {
        val dao = db.pendingOpDao()
        val s = chats.startSession(1, t0)
        chats.setTitle(s.id, "元")
        chats.setNotionPage(s.id, EXISTING)
        val opId = dao.insert(uk.nordtek.characterchat.data.PendingOpEntity(
            sessionId = s.id, kind = PendingKind.CREATE_PAGE, payloadJson = "{}", createdAt = 0))
        dao.completeCreatePage(opId, s.id, page(7), "新")
        val row = chats.get(s.id)!!
        assertEquals(EXISTING, row.notionPageId)
        assertEquals("元", row.title)
        assertTrue(ops().isEmpty())
    }

    @Test
    fun timeoutCancellationFromWriterIsTransient() = runBlocking {
        val r = recorder()
        val s1 = chats.startSession(1, t0)
        val s2 = chats.startSession(2, t0)
        writer.script = { throw transient() }
        turn(r, s1, 1, "A")
        turn(r, s2, 2, "B")
        writer.script = { c ->
            if (c is FakeNotionWriter.Call.Create && c.characterName == "A") withTimeout(10) { delay(5_000) }
        }
        assertEquals(FlushResult.RETRY, r.flush())
        val s1Create = ops().first { it.sessionId == s1.id }
        assertEquals(PendingKind.CREATE_PAGE, s1Create.kind)
        assertEquals(PendingStatus.PENDING, s1Create.status)
        assertEquals(2, s1Create.attempts)
        assertEquals("TimeoutCancellationException", s1Create.lastError)
        assertEquals(listOf("B"), creates().map { it.characterName })
        assertEquals(1, appends().size)
    }

    @Test
    fun timeoutCancellationFromSummarizerClientFallsBack() = runBlocking {
        llm = FakeLlmClient { _ -> flow<LlmEvent> { withTimeout(10) { delay(5_000) } } }
        val r = recorder()
        turn(r, chats.startSession(1, t0), 1)
        assertEquals("Miku 2026-01-01 21:00", creates().single().title)
        assertTrue(appends().single().text.startsWith("ユーザー: 質問1"))
    }

    @Test
    fun errorFromRecordDoesNotEscape() = runBlocking {
        llm = FakeLlmClient { _ -> flow<LlmEvent> { emit(LlmEvent.TextDelta("x")) } }
        val r = MemoryRecorder(writer, Summarizer({ llm }, { "m" }), chats, db.pendingOpDao(), { throw StackOverflowError() },
            scheduler, clock, zone)
        turn(r, chats.startSession(1, t0), 1) // must not throw
        withTimeout(5_000) { turn(r, chats.startSession(1, t0), 2) } // lock not held
    }

    companion object {
        const val DB = "1429989fe8ac4effbc8f57f56486db54"
        const val EXISTING = "abcdefabcdefabcdefabcdefabcdef12"
    }
}
