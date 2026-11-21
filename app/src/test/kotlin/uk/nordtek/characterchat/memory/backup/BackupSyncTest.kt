package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.DirAttachmentFiles
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.BackupStateEntity
import uk.nordtek.characterchat.data.BackupStatus
import uk.nordtek.characterchat.memory.FakeFlushScheduler
import uk.nordtek.characterchat.memory.FlushResult
import uk.nordtek.characterchat.memory.NotionWriteException
import uk.nordtek.characterchat.memory.permanent
import uk.nordtek.characterchat.memory.transient
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Records every call, can fail a call, and keeps the page bodies so tests can decode them. */
class FakeBackupWriter : BackupWriter {
    sealed interface Call {
        data class Create(val databaseId: String, val title: String, val characterName: String, val llmLabel: String, val startedAt: Instant, val header: String) : Call
        data class Append(val databaseId: String, val pageId: String, val markdown: String, val messageCount: Int, val at: Instant) : Call
    }

    val attempts = mutableListOf<Call>()
    val done = mutableListOf<Call>()
    val pages = LinkedHashMap<String, StringBuilder>()
    /** Runs before a call succeeds; throw to fail it. */
    var script: suspend (Call) -> Unit = {}
    private var next = 1

    override suspend fun createSessionPage(databaseId: String, title: String, characterName: String, llmLabel: String, startedAt: Instant, header: String): String {
        val c = Call.Create(databaseId, title, characterName, llmLabel, startedAt, header)
        attempts += c
        script(c)
        done += c
        val id = "%032x".format(next++)
        pages[id] = StringBuilder(header)
        return id
    }

    override suspend fun appendTranscript(databaseId: String, pageId: String, markdown: String, messageCount: Int, at: Instant) {
        val c = Call.Append(databaseId, pageId, markdown, messageCount, at)
        attempts += c
        script(c)
        done += c
        pages.getValue(pageId).append("\n").append(markdown)
    }

    /** Restore tests: what the listing returns for a cursor. */
    var listing: suspend (String?) -> BackupListPage = { error("unused") }
    override suspend fun listSessions(databaseId: String, cursor: String?): BackupListPage = listing(cursor)
    /** Thread names readPage ran on (restore must not read / decode on the caller's thread). */
    val readThreads = java.util.Collections.synchronizedList(mutableListOf<String>())
    override suspend fun readPage(databaseId: String, pageId: String): String {
        readThreads += Thread.currentThread().name
        return pages.getValue(pageId).toString()
    }
    override suspend fun ensureDatabaseProperties(databaseId: String) = error("unused")
}

@RunWith(RobolectricTestRunner::class)
class BackupSyncTest {
    private lateinit var db: AppDatabase
    private lateinit var chats: ChatRepository
    private val writer = FakeBackupWriter()
    private val scheduler = FakeFlushScheduler()
    private val t0 = Instant.parse("2026-01-01T12:00:00Z")
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)
    private var enabled = true
    private var databaseId: String? = DB
    private var notBefore = 0L
    private val config = object : BackupConfig {
        override fun enabled() = enabled
        override fun databaseId() = databaseId
        override fun notBefore() = notBefore
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        chats = ChatRepository(db.chatDao(), DirAttachmentFiles(java.nio.file.Files.createTempDirectory("att").toFile()))
    }

    @After
    fun tearDown() = db.close()

    private fun sync() = BackupSync(chats, db.backupStateDao(), writer, { "Miku" }, config, scheduler, clock, ZoneOffset.ofHours(9))

    private suspend fun session(at: Instant = t0): SessionRow = chats.startSession(1, at)

    private suspend fun say(s: SessionRow, vararg texts: String) = texts.forEachIndexed { i, t ->
        chats.append(s.id, if (i % 2 == 0) "user" else "assistant", t, null, t0.plusSeconds(i.toLong()), llmLabel = if (i % 2 == 1) "ANTHROPIC:claude" else null)
    }

    private fun decoded(pageId: String) =
        (BackupTranscript.decode(writer.pages.getValue(pageId).toString()) as BackupTranscript.Decoded.Ok).lines

    private fun appends() = writer.done.filterIsInstance<FakeBackupWriter.Call.Append>()
    private fun creates() = writer.done.filterIsInstance<FakeBackupWriter.Call.Create>()

    @Test
    fun sync_createsPageThenAppendsAllMessages_andAdvancesWrittenSeq() = runBlocking {
        val s = session()
        say(s, "こんにちは", "やあ", "元気?")
        assertEquals(FlushResult.DONE, sync().syncAll())
        val c = creates().single()
        assertEquals(DB, c.databaseId)
        assertEquals(BackupTranscript.header(s.syncId), c.header)
        assertEquals("Miku 2026-01-01 21:00", c.title)
        assertEquals("Miku", c.characterName)
        assertEquals("ANTHROPIC:claude", c.llmLabel)
        val a = appends().single()
        assertEquals(3, a.messageCount)
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(2, st.writtenSeq)
        assertEquals(writer.pages.keys.single(), st.pageId)
        assertEquals(DB, st.databaseId)
        assertEquals(listOf("こんにちは", "やあ", "元気?"), decoded(st.pageId!!).map { it.text })
        assertTrue(db.backupStateDao().dirtySessionIds(0, DB).isEmpty())
    }

    @Test
    fun sync_usesSessionTitleWhenPresent() = runBlocking {
        val s = session()
        chats.setTitle(s.id, "あいさつ")
        say(s, "a")
        sync().syncAll()
        assertEquals("あいさつ", creates().single().title)
    }

    @Test
    fun sync_cutsLongTitleAndLabelsByCodePoints() = runBlocking {
        val s = session()
        chats.setTitle(s.id, "😀".repeat(150))
        chats.append(s.id, "user", "q", null, t0)
        chats.append(s.id, "assistant", "a", null, t0, llmLabel = "😀".repeat(300))
        sync().syncAll()
        val c = creates().single()
        assertEquals(100, c.title.codePointCount(0, c.title.length))
        assertEquals(256, c.llmLabel.codePointCount(0, c.llmLabel.length))
    }

    @Test
    fun sync_secondRun_appendsOnlyNewMessages() = runBlocking {
        val s = session()
        say(s, "1", "2")
        val sy = sync()
        sy.syncAll()
        chats.append(s.id, "user", "3", null, t0)
        assertEquals(FlushResult.DONE, sy.syncAll())
        assertEquals(1, creates().size)
        assertEquals(2, appends().size)
        assertEquals(3, appends().last().messageCount)
        assertEquals(listOf("1", "2", "3"), decoded(writer.pages.keys.single()).map { it.text })
    }

    @Test
    fun sync_chunksAtMostFiftyMessagesPerAppend() = runBlocking {
        val s = session()
        say(s, *Array(120) { "m$it" })
        sync().syncAll()
        assertEquals(listOf(50, 100, 120), appends().map { it.messageCount })
        assertEquals(119, db.backupStateDao().get(s.id)!!.writtenSeq)
    }

    @Test
    fun sync_chunkFailureKeepsEarlierProgress() = runBlocking {
        val s = session()
        say(s, *Array(120) { "m$it" })
        var n = 0
        writer.script = { if (it is FakeBackupWriter.Call.Append && ++n == 2) throw transient() }
        assertEquals(FlushResult.RETRY, sync().syncAll())
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(49, st.writtenSeq)
        assertEquals(1, st.attempts)
        assertEquals(BackupStatus.PENDING, st.status)
    }

    @Test
    fun sync_whenDisabledOrNoDatabase_doesNothing() = runBlocking {
        val s = session()
        say(s, "a")
        enabled = false
        assertEquals(FlushResult.DONE, sync().syncAll())
        enabled = true
        databaseId = null
        assertEquals(FlushResult.DONE, sync().syncAll())
        databaseId = "  "
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertTrue(writer.attempts.isEmpty())
    }

    @Test
    fun sync_transientFailure_keepsOtherSessionsGoing() = runBlocking {
        val a = session()
        val b = session()
        say(a, "a1")
        say(b, "b1")
        writer.script = { if (it is FakeBackupWriter.Call.Create && writer.attempts.size == 1) throw transient() }
        assertEquals(FlushResult.RETRY, sync().syncAll())
        val sa = db.backupStateDao().get(a.id)!!
        assertEquals(1, sa.attempts)
        assertEquals(BackupStatus.PENDING, sa.status)
        assertEquals(1, creates().size)
        assertEquals(0, db.backupStateDao().get(b.id)!!.writtenSeq)
        writer.script = {}
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertEquals(0, db.backupStateDao().get(a.id)!!.writtenSeq)
    }

    @Test
    fun sync_transientFailureBecomesFailedAtMaxAttempts() = runBlocking {
        val s = session()
        say(s, "a")
        writer.script = { throw transient() }
        val sy = sync()
        repeat(BackupSync.MAX_ATTEMPTS - 1) { assertEquals(FlushResult.RETRY, sy.syncAll()) }
        assertEquals(BackupStatus.PENDING, db.backupStateDao().get(s.id)!!.status)
        assertEquals(FlushResult.DONE, sy.syncAll())
        assertEquals(BackupStatus.FAILED, db.backupStateDao().get(s.id)!!.status)
    }

    @Test
    fun sync_permanentFailure_marksFailedAndSkipsUntilRetry() = runBlocking {
        val s = session()
        say(s, "a")
        writer.script = { throw permanent("nope") }
        val sy = sync()
        assertEquals(FlushResult.DONE, sy.syncAll())
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(BackupStatus.FAILED, st.status)
        assertNotNull(st.lastError)
        val before = writer.attempts.size
        sy.syncAll()
        assertEquals(before, writer.attempts.size) // skipped
        writer.script = {}
        assertEquals(1, sy.retryFailed())
        assertEquals(FlushResult.DONE, sy.syncAll())
        assertEquals(BackupStatus.PENDING, db.backupStateDao().get(s.id)!!.status)
        assertEquals(0, db.backupStateDao().get(s.id)!!.writtenSeq)
    }

    @Test
    fun sync_crashAfterAppendBeforeStateUpdate_resendsAndDecoderDedups() = runBlocking {
        val s = session()
        say(s, "1", "2", "3")
        val sy = sync()
        sy.syncAll()
        val st = db.backupStateDao().get(s.id)!!
        db.backupStateDao().upsert(st.copy(writtenSeq = 0)) // the update after the append was lost
        sy.syncAll()
        val page = writer.pages.getValue(st.pageId!!).toString()
        assertEquals(2, Regex("\"seq\":1,").findAll(page).count()) // sent twice
        assertEquals(listOf(0, 1, 2), decoded(st.pageId!!).map { it.seq })
        assertEquals(listOf("1", "2", "3"), decoded(st.pageId!!).map { it.text })
    }

    @Test
    fun sync_sessionDeletedLocallyMidway_isSkippedWithoutError() = runBlocking {
        val a = session()
        val b = session()
        say(a, "a1")
        say(b, "b1")
        writer.script = { if (it is FakeBackupWriter.Call.Create && writer.attempts.size == 1) chats.deleteLocal(a.id) }
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertTrue(appends().none { it.pageId == writer.pages.keys.first() })
        assertEquals(1, appends().size) // only b
        assertTrue(db.backupStateDao().get(a.id)?.status != BackupStatus.FAILED)
    }

    @Test
    fun sync_sessionWithoutMessages_isSkipped() = runBlocking {
        session()
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertTrue(writer.attempts.isEmpty())
    }

    @Test
    fun sync_notionNotConnected_isTransientAndDoesNotThrow() = runBlocking {
        val s = session()
        say(s, "a")
        writer.script = { throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "Notionが未接続です") }
        assertEquals(FlushResult.RETRY, sync().syncAll())
        assertEquals(BackupStatus.PENDING, db.backupStateDao().get(s.id)!!.status)
    }

    @Test
    fun sync_respectsNotBefore() = runBlocking {
        val old = session(t0.minusSeconds(100))
        val new = session(t0)
        say(old, "o")
        say(new, "n")
        notBefore = t0.toEpochMilli()
        sync().syncAll()
        assertEquals(1, creates().size)
        assertEquals(null, db.backupStateDao().get(old.id))
    }

    @Test
    fun sync_databaseSwitched_createsANewPageAndResendsEverything() = runBlocking {
        val s = session()
        say(s, "1", "2")
        val sy = sync()
        sy.syncAll()
        databaseId = DB2
        chats.append(s.id, "user", "3", null, t0)
        assertEquals(FlushResult.DONE, sy.syncAll())
        assertEquals(2, creates().size)
        assertEquals(DB2, creates().last().databaseId)
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(DB2, st.databaseId)
        assertEquals(writer.pages.keys.last(), st.pageId)
        assertEquals(listOf("1", "2", "3"), decoded(st.pageId!!).map { it.text })
    }

    @Test
    fun sync_unencodableMessage_failsOnlyThatSession() = runBlocking {
        val bad = session()
        val good = session()
        // a role the encoder rejects (over-long text no longer fails: it is truncated, see I1)
        db.chatDao().appendWithAttachments(
            uk.nordtek.characterchat.data.MessageEntity(sessionId = bad.id, role = "system", text = "x".repeat(20_001), emotion = null, createdAt = t0.toEpochMilli()),
            emptyList(),
        )
        say(good, "ok")
        assertEquals(FlushResult.DONE, sync().syncAll())
        val st = db.backupStateDao().get(bad.id)!!
        assertEquals(BackupStatus.FAILED, st.status)
        assertTrue(st.lastError!!.all { it.code < 128 })
        assertFalse(st.lastError!!.contains("xxxx"))
        assertEquals(0, db.backupStateDao().get(good.id)!!.writtenSeq)
    }

    @Test
    fun sync_longEmotionAndLabelAreTruncatedBeforeEncoding() = runBlocking {
        val s = session()
        chats.append(s.id, "user", "q", null, t0)
        chats.append(s.id, "assistant", "a", null, t0, llmLabel = "L".repeat(300))
        sync().syncAll()
        assertEquals(256, decoded(writer.pages.keys.single()).last().llmLabel!!.length)
    }

    @Test
    fun sync_truncatesEmotionAndLabelToTheEncoderLimitWithoutSplittingSurrogates() = runBlocking {
        val s = session()
        val emotion = "a".repeat(63) + "😀" + "b" // a code point cut would be 65 UTF-16 units: the encoder would reject it
        db.chatDao().appendWithAttachments(
            uk.nordtek.characterchat.data.MessageEntity(sessionId = s.id, role = "assistant", text = "t", emotion = emotion,
                createdAt = t0.toEpochMilli(), llmLabel = "😀".repeat(300)), emptyList(),
        )
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertEquals(BackupStatus.PENDING, db.backupStateDao().get(s.id)!!.status)
        val line = decoded(writer.pages.keys.single()).single()
        assertEquals("a".repeat(63), line.emotion)
        assertEquals(256, line.llmLabel!!.length) // 128 whole pairs = 256 UTF-16 units
        assertEquals(256, creates().single().llmLabel.codePointCount(0, creates().single().llmLabel.length))
    }

    @Test
    fun sync_cutsCharacterNameAtOneHundredCodePoints() = runBlocking {
        val s = session()
        say(s, "a")
        BackupSync(chats, db.backupStateDao(), writer, { "😀".repeat(150) }, config, scheduler, clock).syncAll()
        val c = creates().single()
        assertEquals(100, c.characterName.codePointCount(0, c.characterName.length))
    }

    @Test
    fun sync_unnormalisableDatabaseIdDoesNotCreateAPageOnEveryPass() = runBlocking {
        databaseId = "not-a-notion-id"
        val s = session()
        say(s, "1")
        val sy = sync()
        sy.syncAll()
        chats.append(s.id, "user", "2", null, t0)
        sy.syncAll()
        assertEquals(1, creates().size)
        assertEquals(2, appends().size)
    }

    @Test
    fun sync_bookkeepingFailureOfOneSessionDoesNotAbortThePass() = runBlocking {
        val a = session()
        val b = session()
        say(a, "a1")
        say(b, "b1")
        val real = db.backupStateDao()
        val flaky = object : uk.nordtek.characterchat.data.BackupStateDao by real {
            override suspend fun upsert(e: BackupStateEntity) { if (e.sessionId == a.id) error("disk") else real.upsert(e) }
        }
        writer.script = { if (writer.attempts.size == 1) throw transient() }
        val r = BackupSync(chats, flaky, writer, { "Miku" }, config, scheduler, clock).syncAll()
        assertEquals(FlushResult.RETRY, r)
        assertEquals(0, real.get(b.id)!!.writtenSeq)
    }

    // ---- I1 / T3 ------------------------------------------------------------------------------------------------

    @Test
    fun sync_overLongMessageIsBackedUpTruncated_andLaterMessagesStillSync() = runBlocking {
        val s = session()
        chats.append(s.id, "user", "a".repeat(250_000), null, t0)
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertEquals(BackupStatus.PENDING, db.backupStateDao().get(s.id)!!.status)
        chats.append(s.id, "assistant", "later", null, t0)
        assertEquals(FlushResult.DONE, sync().syncAll())
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(BackupStatus.PENDING, st.status)
        assertEquals(1, st.writtenSeq)
        val max = BackupTranscript.Limits().maxMessageChars
        val lines = decoded(st.pageId!!)
        assertEquals("a".repeat(max - BackupTranscript.TRUNCATION_MARKER.length) + BackupTranscript.TRUNCATION_MARKER, lines[0].text)
        assertEquals("later", lines[1].text)
    }

    @Test
    fun sync_messageExactlyAtTheLimitIsUnchanged() = runBlocking {
        val s = session()
        val text = "b".repeat(BackupTranscript.Limits().maxMessageChars)
        chats.append(s.id, "user", text, null, t0)
        sync().syncAll()
        assertEquals(text, decoded(writer.pages.keys.single()).single().text)
    }

    @Test
    fun sync_labelsFullOfEscapedCharactersStillSync() = runBlocking {
        for ((emotion, llm) in listOf("`".repeat(64) to "`".repeat(256), "<".repeat(64) to "&".repeat(256), "&".repeat(64) to "<".repeat(256))) {
            val s = session()
            db.chatDao().appendWithAttachments(
                uk.nordtek.characterchat.data.MessageEntity(sessionId = s.id, role = "assistant", text = "t", emotion = emotion,
                    createdAt = t0.toEpochMilli(), llmLabel = llm), emptyList(),
            )
        }
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertEquals(3, writer.pages.size)
        for (page in writer.pages.keys) {
            val line = decoded(page).single()
            assertEquals("t", line.text)
            assertTrue(line.llmLabel!!.isNotEmpty())
        }
        assertTrue(db.backupStateDao().dirtySessionIds(0, DB).isEmpty())
    }

    // ---- I4 / T5: re-enable without past sessions, and a backup database switch -------------------------------------

    @Test
    fun sync_reEnabledWithoutPastSessions_keepsSyncingASessionThatAlreadyHasAPage() = runBlocking {
        val s = session(t0)
        say(s, "1")
        sync().syncAll()
        notBefore = t0.toEpochMilli() + 60_000 // switched off and on again without "include past"
        chats.append(s.id, "assistant", "2", null, t0)
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertEquals(1, creates().size)
        assertEquals(2, appends().size)
        assertEquals(listOf("1", "2"), decoded(writer.pages.keys.single()).map { it.text })
        val old = session(t0) // no page yet and older than notBefore: still not backed up
        say(old, "x")
        sync().syncAll()
        assertEquals(null, db.backupStateDao().get(old.id))
    }

    @Test
    fun sync_backupDatabaseSwitched_copiesFullySyncedSessions_andLeavesTheOldPageAlone() = runBlocking {
        val s = session()
        say(s, "1", "2")
        sync().syncAll()
        val oldPage = writer.pages.keys.single()
        val oldBody = writer.pages.getValue(oldPage).toString()
        databaseId = DB2 // nothing new was said
        assertEquals(FlushResult.DONE, sync().syncAll())
        assertEquals(2, creates().size)
        assertEquals(DB2, creates().last().databaseId)
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(DB2, st.databaseId)
        assertEquals(listOf("1", "2"), decoded(st.pageId!!).map { it.text })
        assertEquals(oldBody, writer.pages.getValue(oldPage).toString())
        assertTrue(appends().none { it.pageId == oldPage && it.databaseId == DB2 })
        sync().syncAll()
        assertEquals(2, creates().size) // done: not copied again
    }

    @Test
    fun requestSync_onlyWakesTheScheduler() {
        sync().requestSync()
        assertEquals(1, scheduler.count)
        assertTrue(writer.attempts.isEmpty())
    }

    // ---- hash chain, knownUpdated, catch-up gate ----

    private class FakeCatchUp(var outcome: CatchUpOutcome = CatchUpOutcome(emptySet(), false), var error: Throwable? = null) : CatchUp {
        var calls = 0
        override suspend fun run(db: String): CatchUpOutcome {
            calls++
            error?.let { throw it }
            return outcome
        }
    }

    private var pull = false
    private val pullConfig = object : BackupConfig {
        override fun enabled() = enabled
        override fun databaseId() = databaseId
        override fun notBefore() = notBefore
        override fun pullEnabled() = pull
    }

    private fun syncWith(c: CatchUp?) = BackupSync(chats, db.backupStateDao(), writer, { "Miku" }, pullConfig, scheduler, clock, ZoneOffset.ofHours(9), c)

    @Test
    fun sync_writesAChainAcrossChunksAndAcrossRuns() = runBlocking {
        val s = session()
        say(s, *Array(120) { "m$it" })
        val sy = sync()
        sy.syncAll()
        chats.append(s.id, "user", "late", null, t0.plusSeconds(500))
        sy.syncAll()
        val lines = decoded(writer.pages.keys.single()) // decode drops a line whose chain does not fit, so a wrong h would be missing
        assertEquals(121, lines.size)
        assertEquals("", lines[0].prevHash)
        for (i in 1 until lines.size) assertEquals("seq $i", BackupTranscript.chainHash(lines[i - 1]), lines[i].prevHash)
    }

    @Test
    fun sync_aWriteLeavesThePageUnverified_soTheNextCatchUpReadsItOnce() = runBlocking {
        val s = session()
        say(s, "a", "b")
        sync().syncAll()
        // another device may have written between our check and our write: only a read can tell
        assertEquals(0L, db.backupStateDao().get(s.id)!!.knownUpdated)
        assertEquals(0, db.backupStateDao().get(s.id)!!.knownCount)
    }

    @Test
    fun pull_on_aCatchUpThatCannotCheckAtAllLetsEveryWriteThrough() = runBlocking {
        val a = session()
        say(a, "a1")
        sync().syncAll()
        chats.append(a.id, "user", "a2", null, t0)
        pull = true
        assertEquals(FlushResult.DONE, syncWith(FakeCatchUp(CatchUpOutcome(null, false))).syncAll())
        assertEquals(1, db.backupStateDao().get(a.id)!!.writtenSeq) // null = no gate (the chain protects the page)
    }

    @Test
    fun sync_dbSwitchResetsThePullBookkeeping() = runBlocking {
        val s = session()
        say(s, "a")
        db.backupStateDao().upsert(BackupStateEntity(s.id, "p".repeat(32), DB2, writtenSeq = 0, knownUpdated = 5, rejectedUpdated = 7))
        sync().syncAll()
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(DB, st.databaseId)
        assertEquals(0L, st.knownUpdated)
        assertEquals(-1L, st.rejectedUpdated)
    }

    @Test
    fun pull_off_neverCallsCatchUp() = runBlocking {
        val s = session()
        say(s, "a")
        val c = FakeCatchUp()
        pull = false
        assertEquals(FlushResult.DONE, syncWith(c).syncAll())
        assertEquals(0, c.calls)
        assertEquals(1, appends().size)
    }

    @Test
    fun pull_on_writesAPagedSessionOnlyWhenCatchUpConfirmedIt() = runBlocking {
        val a = session()
        say(a, "a1")
        sync().syncAll() // page exists now
        chats.append(a.id, "user", "a2", null, t0)
        val b = session()
        say(b, "b1") // no page yet: always writable
        val c = FakeCatchUp(CatchUpOutcome(emptySet(), false))
        pull = true
        assertEquals(FlushResult.DONE, syncWith(c).syncAll()) // unconfirmed is not a retry
        assertEquals(1, c.calls)
        assertEquals(0, db.backupStateDao().get(a.id)!!.writtenSeq)
        assertEquals(0, db.backupStateDao().get(b.id)!!.writtenSeq)
        c.outcome = CatchUpOutcome(setOf(a.id), false)
        assertEquals(FlushResult.DONE, syncWith(c).syncAll())
        assertEquals(1, db.backupStateDao().get(a.id)!!.writtenSeq)
    }

    @Test
    fun pull_on_catchUpFailureWritesNoPagedSessionAndRetries() = runBlocking {
        val a = session()
        say(a, "a1")
        sync().syncAll()
        chats.append(a.id, "user", "a2", null, t0)
        val b = session()
        say(b, "b1")
        pull = true
        assertEquals(FlushResult.RETRY, syncWith(FakeCatchUp(error = IllegalStateException("boom"))).syncAll())
        assertEquals(0, db.backupStateDao().get(a.id)!!.writtenSeq)
        assertEquals(0, db.backupStateDao().get(b.id)!!.writtenSeq) // the page-less one was written
        assertEquals(FlushResult.RETRY, syncWith(FakeCatchUp(CatchUpOutcome(setOf(a.id), true))).syncAll())
        assertEquals(1, db.backupStateDao().get(a.id)!!.writtenSeq)
    }

    @Test
    fun pull_on_aSessionWhosePageIsInAnotherDatabaseNeedsNoConfirmation() = runBlocking {
        val s = session()
        say(s, "a")
        db.backupStateDao().upsert(BackupStateEntity(s.id, "p".repeat(32), DB2, writtenSeq = 0))
        pull = true
        assertEquals(FlushResult.DONE, syncWith(FakeCatchUp()).syncAll())
        assertEquals(1, creates().size) // a full copy into the new database
    }

    companion object {
        const val DB = "0123456789abcdef0123456789abcdef"
        const val DB2 = "fedcba9876543210fedcba9876543210"
    }
}
