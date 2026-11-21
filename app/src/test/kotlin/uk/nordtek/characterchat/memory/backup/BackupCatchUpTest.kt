package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.character.Transform
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.DirAttachmentFiles
import uk.nordtek.characterchat.chat.RestoredMessage
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.memory.permanent
import uk.nordtek.characterchat.memory.transient
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class BackupCatchUpTest {
    private lateinit var db: AppDatabase
    private lateinit var chats: ChatRepository
    private lateinit var characters: CharacterRepository
    private val writer = FakeBackupWriter()
    private val t0 = Instant.parse("2026-03-01T12:00:00Z")
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)
    private val busy = mutableSetOf<Long>()
    private var config = BackupPullConfig()
    private val rows = mutableListOf<BackupSessionSummary>()
    private var listCalls = 0

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build()
        chats = ChatRepository(db.chatDao(), DirAttachmentFiles(java.nio.file.Files.createTempDirectory("att").toFile()))
        characters = CharacterRepository(db.characterDao())
        // the fake listing serves `rows` in pages of `pageSize`, cursor = start index
        writer.listing = { cursor ->
            listCalls++
            val from = cursor?.toInt() ?: 0
            val items = rows.drop(from).take(pageSize)
            BackupListPage(items, if (from + pageSize < rows.size) (from + pageSize).toString() else null)
        }
    }

    @After
    fun tearDown() = db.close()

    private var pageSize = 100
    private fun catchUp() = BackupCatchUp(writer, chats, db.backupStateDao(), characters, { it in busy }, config, clock)

    private suspend fun character(name: String): Long =
        characters.save(Character(0, name, null, "p", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f)))

    private fun at(i: Int) = 1_000L + i
    private fun line(i: Int, text: String = "m$i", emotion: String? = null) =
        BackupTranscript.Line(i, if (i % 2 == 0) "user" else "assistant", text, emotion, at(i), null)
    private fun lines(n: Int) = (0 until n).map { line(it) }
    private fun restored(l: BackupTranscript.Line) = RestoredMessage(l.role, l.text, null, Instant.ofEpochMilli(l.createdAt), null)

    private var pageCounter = 0
    private fun newPageId() = "%032x".format(++pageCounter)

    /** Puts [lines] on a fake Notion page and lists it; returns the row. */
    private fun publish(
        syncId: String, lines: List<BackupTranscript.Line>, pageId: String = newPageId(), updated: Long = t0.epochSecond, character: String = "Miku",
        body: String? = null, lastUpdated: Instant = Instant.ofEpochSecond(updated),
    ): BackupSessionSummary {
        writer.pages[pageId] = StringBuilder(body ?: (BackupTranscript.header(syncId) + "\n" + BackupTranscript.encode(lines)))
        rows.removeAll { it.pageId == pageId }
        return BackupSessionSummary(pageId, syncId, "題", character, lastUpdated, lines.size).also { rows += it }
    }

    /** A local session that came from [pageId] with its first [n] lines, as a synced device holds it. */
    private suspend fun local(syncId: String, pageId: String, n: Int, knownUpdated: Long = 100, characterId: Long = 1) =
        chats.importSynced(characterId, "題", syncId, t0, lines(n).map(::restored), pageId, DB, knownUpdated)!!.also {
            db.backupStateDao().get(it.id)!!.let { st -> db.backupStateDao().upsert(st.copy(knownCount = n)) }
        }

    private fun appends() = writer.done.filterIsInstance<FakeBackupWriter.Call.Append>()
    private suspend fun texts(sessionId: Long) = chats.messagesOf(sessionId).map { it.text }

    @Test
    fun pull_appendsTheMissingMessages_andNeverWritesThemBack() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        publish("s1", lines(5), p, updated = 200)
        val out = catchUp().run(DB)
        assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), texts(s.id))
        assertTrue(s.id in out.confirmed!!)
        assertFalse(out.transientFailure)
        assertTrue(appends().isEmpty())
        assertTrue(db.backupStateDao().dirtySessionIds(0, DB).isEmpty())
        assertEquals(200L, db.backupStateDao().get(s.id)!!.knownUpdated)
    }

    @Test
    fun anInflatedCountIsReadOnce_notEveryCycle() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        val row = publish("s1", lines(3), p, updated = 100)
        rows[rows.indexOf(row)] = row.copy(messageCount = 99) // the count column says more than the page holds
        val cu = catchUp()
        assertTrue(s.id in cu.run(DB).confirmed!!)
        assertEquals(1, writer.readThreads.size)
        repeat(3) { assertTrue(s.id in cu.run(DB).confirmed!!) }
        assertEquals(1, writer.readThreads.size)
        // it is read again when the page really changes
        rows[0] = rows[0].copy(messageCount = 100)
        cu.run(DB)
        assertEquals(2, writer.readThreads.size)
    }

    @Test
    fun theReadBudgetGoesToTheMostRecentlyActiveConversationsFirst() = runBlocking {
        config = BackupPullConfig(maxReads = 1)
        val po = newPageId()
        val pr = newPageId()
        val old = local("old", po, 3).also { db.chatDao().touch(it.id, 1_000) }
        val recent = local("recent", pr, 3).also { db.chatDao().touch(it.id, 9_000) }
        publish("old", lines(5), po, updated = 200)
        publish("recent", lines(5), pr, updated = 200)
        catchUp().run(DB)
        assertEquals(5, chats.messagesOf(recent.id).size)
        assertEquals(3, chats.messagesOf(old.id).size)
    }

    @Test
    fun aWriterThatWroteSecondOnADeadChain_isFoundOutByTheVerifyingRead() = runBlocking {
        // this device (B) has seq 0..11; the page holds A's 0..10, and B's later line 11 (chained to B's 10) is dropped by every reader
        val p = newPageId()
        val b = local("s1", p, 12, knownUpdated = 0) // knownUpdated 0 = "written, not verified"
        val a = (0..10).map { if (it == 10) line(10, text = "A-10") else line(it) }
        val chained = a.mapIndexed { i, l -> l.copy(prevHash = if (i == 0) "" else BackupTranscript.chainHash(a[i - 1])) }
        val b10 = line(10)
        val b11 = line(11).copy(prevHash = BackupTranscript.chainHash(b10))
        publish("s1", emptyList(), p, updated = 300, body = BackupTranscript.header("s1") + "\n" + BackupTranscript.encode(chained) + "\n" + BackupTranscript.encode(listOf(b11)))
        rows[0] = rows[0].copy(messageCount = 12)
        val out = catchUp().run(DB)
        assertTrue(b.id in out.confirmed!!)
        assertEquals((0..9).map { "m$it" } + "A-10", texts(b.id)) // follows the page
        val branch = db.chatDao().getSession(b.id + 1)!!
        assertEquals(b.id, branch.branchedFromSessionId)
        assertEquals((0..11).map { "m$it" }, texts(branch.id)) // nothing of B's is lost
    }

    @Test
    fun aPermanentListFailure_doesNotGateWrites_andIsShownAsFailed() = runBlocking {
        writer.listing = { throw permanent("cannot parse") }
        val cu = catchUp()
        val out = cu.run(DB)
        assertNull(out.confirmed) // null = no gate
        assertFalse(out.transientFailure)
        assertTrue(cu.status.value.failed)
        writer.listing = { BackupListPage(emptyList(), null) }
        cu.run(DB)
        assertFalse(cu.status.value.failed)
        writer.listing = { throw transient("429") }
        cu.run(DB)
        assertTrue(cu.status.value.failed)
    }

    @Test
    fun aPermanentReadFailure_isNotReadAgainAtTheSameVersion() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        val q = newPageId()
        publish("s1", lines(5), p, updated = 200)
        character("Miku")
        publish("fresh", lines(2), q, updated = t0.epochSecond)
        var reads = 0
        val failing = object : BackupWriter by writer {
            override suspend fun readPage(databaseId: String, pageId: String): String { reads++; throw permanent("no body") }
        }
        val cu = BackupCatchUp(failing, chats, db.backupStateDao(), characters, { false }, config, clock)
        val out = cu.run(DB)
        assertFalse(s.id in out.confirmed!!)
        assertEquals(2, reads) // the owned page and the import candidate, once each
        cu.run(DB); cu.run(DB)
        assertEquals(2, reads)
    }

    @Test
    fun anImportRacingWithAManualRestoreOfTheSameConversation_createsItOnce() = runBlocking {
        val first = chats.importSynced(1, "t", "same", t0, listOf(restored(line(0))), newPageId(), DB, 1)
        val second = chats.importSynced(1, "t", "same", t0, listOf(restored(line(0))), newPageId(), DB, 1)
        assertNotNull(first)
        assertNull(second)
        assertEquals(1, (1L..10L).count { db.chatDao().getSession(it) != null })
    }

    @Test
    fun unchangedPage_isNotRead_evenWhenLocalIsAhead() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        publish("s1", lines(3), p, updated = 100)
        val out = catchUp().run(DB)
        assertEquals(0, writer.readThreads.size)
        assertTrue(s.id in out.confirmed!!)
        chats.append(s.id, "user", "ahead", null, t0) // local is ahead of the page
        assertTrue(s.id in catchUp().run(DB).confirmed!!)
        assertEquals(0, writer.readThreads.size)
    }

    @Test
    fun sameCountButDifferentContent_branchesAndFollowsThePage() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        publish("s1", lines(2) + line(2, text = "OTHER DEVICE"), p, updated = 200) // same count, changed update time
        val out = catchUp().run(DB)
        assertTrue(s.id in out.confirmed!!)
        assertEquals(listOf("m0", "m1", "OTHER DEVICE"), texts(s.id))
        val branch = db.chatDao().getSession(s.id + 1)!!
        assertEquals(s.id, branch.branchedFromSessionId)
        assertEquals(listOf("m0", "m1", "m2"), texts(branch.id))
        assertNull(db.backupStateDao().get(branch.id)) // written to a NEW page by the next sync
        assertTrue(db.backupStateDao().dirtySessionIds(0, DB).contains(branch.id))
        assertTrue(appends().isEmpty())
    }

    @Test
    fun rejectedPage_importsNothing_isNotConfirmed_andIsNotReadAgainUntilItChanges() = runBlocking {
        val good = BackupTranscript.header("s1") + "\n" + BackupTranscript.encode(lines(5))
        val bad = mapOf(
            "corrupt" to good.replace("\"role\":\"user\"", "\"role\":\"system\""),
            "gap" to BackupTranscript.header("s1") + "\n" + BackupTranscript.encode(listOf(line(0), line(1), line(3))),
            "other identity" to BackupTranscript.header("someone-else") + "\n" + BackupTranscript.encode(lines(5)),
            "not json" to BackupTranscript.header("s1") + "\n```txt\n{nope\n```",
        )
        var updated = 200L
        for ((name, body) in bad) {
            val p = newPageId()
            val s = local("s1-$name", p, 3)
            publish("s1-$name", lines(5), p, updated = updated, body = body)
            val reads = writer.readThreads.size
            val cu = catchUp()
            val out = cu.run(DB)
            assertEquals(name, listOf("m0", "m1", "m2"), texts(s.id))
            assertFalse(name, s.id in out.confirmed!!)
            assertEquals(name, reads + 1, writer.readThreads.size)
            cu.run(DB)
            assertEquals("$name must not be read again at the same version", reads + 1, writer.readThreads.size)
            // the page changes (now valid): it is read again and caught up
            publish("s1-$name", lines(5), p, updated = updated + 1)
            assertTrue(name, s.id in cu.run(DB).confirmed!!)
            assertEquals(name, 5, texts(s.id).size)
            updated += 10
        }
    }

    @Test
    fun deletedConversation_neverComesBack() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        character("Miku")
        chats.deleteLocal(s.id)
        publish("s1", lines(5), p, updated = 300)
        publish("s1", lines(5), newPageId(), updated = 300) // a second page of the same conversation
        val cu = catchUp()
        repeat(3) {
            val out = cu.run(DB)
            assertFalse(s.id in out.confirmed!!)
        }
        assertNull(chats.liveSessionBySyncId("s1"))
        assertTrue(db.chatDao().getSession(s.id)!!.deletedLocally)
        assertEquals(1, (1L..20L).count { db.chatDao().getSession(it) != null })
        assertEquals(0, writer.readThreads.size)
    }

    @Test
    fun newConversation_isImportedUnderItsOwnSyncId_andNotWrittenBack() = runBlocking {
        val miku = character("Miku")
        val row = publish("new-1", listOf(line(0), line(1, emotion = "joy"), line(2, emotion = "<script>")), updated = t0.epochSecond)
        val cu = catchUp()
        cu.run(DB)
        val s = chats.liveSessionBySyncId("new-1")!!
        assertEquals(miku, s.characterId)
        assertNull(s.restoredFromSyncId)
        assertEquals(listOf("m0", "m1", "m2"), texts(s.id))
        assertEquals(listOf(null, "joy", null), chats.messagesOf(s.id).map { it.emotion })
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(row.pageId, st.pageId)
        assertEquals(DB, st.databaseId)
        assertEquals(2, st.writtenSeq)
        assertEquals(t0.epochSecond, st.knownUpdated)
        assertTrue(db.backupStateDao().dirtySessionIds(0, DB).isEmpty())
        assertTrue(appends().isEmpty())
        // the next cycle finds it already here
        val reads = writer.readThreads.size
        cu.run(DB)
        assertEquals(reads, writer.readThreads.size)
        assertEquals(0, cu.status.value.importableCount)
    }

    @Test
    fun notAutoImportable_areCountedForManualRestore() = runBlocking {
        character("Miku")
        character("Dup"); character("Dup")
        publish("old", lines(2), updated = t0.minus(Duration.ofDays(31)).epochSecond)
        publish("nochar", lines(2), character = "Nobody")
        publish("twochars", lines(2), character = "Dup")
        publish("ok", lines(2))
        rows += BackupSessionSummary(newPageId(), "", "題", "Miku", Instant.ofEpochSecond(200), 2) // blank syncId: ignored
        val cu = catchUp()
        cu.run(DB)
        assertNotNull(chats.liveSessionBySyncId("ok"))
        assertFalse(chats.hasSyncId("old") || chats.hasSyncId("nochar") || chats.hasSyncId("twochars") || chats.hasSyncId(""))
        assertEquals(3, cu.status.value.importableCount)
        assertEquals(t0, cu.status.value.lastCheckedAt)
    }

    @Test
    fun duplicateSyncIdRows_theLongerPageWins() = runBlocking {
        character("Miku")
        publish("dup", lines(2), "a".repeat(32), updated = t0.epochSecond)
        val big = publish("dup", lines(4), "b".repeat(32), updated = t0.epochSecond - 50)
        catchUp().run(DB)
        val s = chats.liveSessionBySyncId("dup")!!
        assertEquals(4, chats.messagesOf(s.id).size)
        assertEquals(big.pageId, db.backupStateDao().get(s.id)!!.pageId)
    }

    @Test
    fun autoImport_isLimitedPerCycle_andTheRestFollows() = runBlocking {
        character("Miku")
        (1..6).forEach { publish("c$it", lines(2), updated = t0.epochSecond - it) }
        val cu = catchUp()
        cu.run(DB)
        assertEquals(5, (1..6).count { chats.hasSyncId("c$it") })
        cu.run(DB)
        assertEquals(6, (1..6).count { chats.hasSyncId("c$it") })
        assertEquals(0, cu.status.value.importableCount) // waiting for the next cycle is not "manual"
    }

    @Test
    fun busySession_isLeftAloneUntilItsReplyIsDone() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        publish("s1", lines(5), p, updated = 200)
        busy += s.id
        val cu = catchUp()
        val out = cu.run(DB)
        assertFalse(s.id in out.confirmed!!)
        assertEquals(3, chats.messagesOf(s.id).size)
        assertEquals(0, writer.readThreads.size)
        busy.clear()
        assertTrue(s.id in cu.run(DB).confirmed!!)
        assertEquals(5, chats.messagesOf(s.id).size)
    }

    @Test
    fun listFailure_confirmsNothing_andOnlyTransientAsksForARetry() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        publish("s1", lines(5), p)
        writer.listing = { throw transient("429") }
        val cu = catchUp()
        cu.run(DB).let { assertTrue(it.transientFailure); assertTrue(it.confirmed!!.isEmpty()) }
        assertNull(cu.status.value.lastCheckedAt)
        writer.listing = { throw permanent("no") }
        cu.run(DB).let { assertFalse(it.transientFailure); assertNull(it.confirmed) } // permanent: no gate, the backup goes on
        assertEquals(3, chats.messagesOf(s.id).size)
    }

    @Test
    fun readFailure_leavesThatSessionUnconfirmed_andFlagsTransient() = runBlocking {
        val p = newPageId()
        val s = local("s1", p, 3)
        val other = newPageId()
        val s2 = local("s2", other, 3)
        publish("s1", lines(5), p)
        publish("s2", lines(3), other, updated = 100)
        writer.pages.remove(p) // readPage throws NoSuchElement in the fake: use a failing reader instead
        writer.pages[p] = StringBuilder(BackupTranscript.header("s1") + "\n" + BackupTranscript.encode(lines(5)))
        val failing = object : BackupWriter by writer {
            override suspend fun readPage(databaseId: String, pageId: String): String = throw transient("429")
        }
        val out = BackupCatchUp(failing, chats, db.backupStateDao(), characters, { false }, config, clock).run(DB)
        assertTrue(out.transientFailure)
        assertFalse(s.id in out.confirmed!!)
        assertTrue(s2.id in out.confirmed!!) // unchanged page: no read needed
    }

    @Test
    fun callBudget_isNeverExceeded() = runBlocking {
        pageSize = 1
        config = BackupPullConfig(maxCalls = 20, maxListPages = 2, maxReads = 100)
        val ps = (1..12).map { newPageId() }
        ps.forEachIndexed { i, p ->
            local("s$i", p, 3)
            publish("s$i", lines(5), p, updated = 200)
        }
        val reads0 = writer.readThreads.size
        listCalls = 0
        catchUp().run(DB)
        val calls = listCalls + 2 * (writer.readThreads.size - reads0)
        assertTrue("calls=$calls", calls <= 20)
        assertEquals(2, listCalls)
    }

    @Test
    fun truncatedListing_stillLetsUnseenSessionsWrite() = runBlocking {
        pageSize = 1
        config = BackupPullConfig(maxListPages = 1)
        val seen = newPageId()
        val unseen = newPageId()
        val a = local("a", seen, 3)
        val b = local("b", unseen, 3)
        publish("a", lines(3), seen, updated = 100)
        publish("b", lines(3), unseen, updated = 100)
        val out = catchUp().run(DB)
        assertTrue(a.id in out.confirmed!!)
        // not pullable this cycle, but not locked out of writing either (the chain protects the page)
        assertTrue(b.id in out.confirmed!!)
        assertEquals(3, chats.messagesOf(b.id).size)
    }

    companion object {
        const val DB = "0123456789abcdef0123456789abcdef"
    }
}
