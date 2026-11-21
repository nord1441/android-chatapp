package uk.nordtek.characterchat.chat

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.BackupStateEntity
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ChatRepositorySyncTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private val t0 = Instant.parse("2026-03-01T12:00:00Z")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        dir = tmp.newFolder("attachments")
        repo = ChatRepository(db.chatDao(), DirAttachmentFiles(dir))
    }

    @After
    fun tearDown() = db.close()

    private fun msg(i: Int, role: String = if (i % 2 == 0) "user" else "assistant", text: String = "m$i", emotion: Emotion? = null, label: String? = null) =
        RestoredMessage(role, text, emotion, t0.plusSeconds(i.toLong()), label)

    private suspend fun imported(n: Int, sync: String = "sync-1", knownUpdated: Long = 10) =
        repo.importSynced(3, "題", sync, t0, (0 until n).map { msg(it) }, "p".repeat(32), "d".repeat(32), knownUpdated)!!

    private fun photo(name: String, content: String): NewAttachment {
        File(dir, name).writeText(content)
        return NewAttachment(name, "image/jpeg", 10, 20)
    }

    @Test
    fun importSynced_keepsTheOriginalSyncIdAndRecordsThePage() = runBlocking {
        val s = repo.importSynced(
            3, "題", "sync-1", t0,
            listOf(msg(0, emotion = Emotion.JOY, label = "P:m"), msg(1), msg(2)),
            "a".repeat(32), "b".repeat(32), 1234,
        )!!
        assertEquals("sync-1", s.syncId)
        assertNull(s.restoredFromSyncId)
        assertEquals(t0.plusSeconds(2), s.lastActivityAt)
        val rows = repo.messagesOf(s.id)
        assertEquals(listOf(0, 1, 2), rows.map { it.seq })
        assertEquals(listOf("m0", "m1", "m2"), rows.map { it.text })
        assertEquals(listOf("user", "assistant", "user"), rows.map { it.role })
        assertEquals(listOf("joy", null, null), rows.map { it.emotion })
        assertEquals("P:m", rows[0].llmLabel)
        assertEquals(t0.plusSeconds(1), rows[1].createdAt)
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(2, st.writtenSeq)
        assertEquals("a".repeat(32), st.pageId)
        assertEquals("b".repeat(32), st.databaseId)
        assertEquals(1234L, st.knownUpdated)
        assertTrue(repo.hasSyncId("sync-1"))
        assertEquals(s.id, repo.liveSessionBySyncId("sync-1")!!.id)
        assertTrue(db.backupStateDao().dirtySessionIds(0, "b".repeat(32)).isEmpty())
    }

    @Test
    fun importSynced_withABadRoleStoresNothing() = runBlocking {
        try {
            repo.importSynced(3, "t", "sync-x", t0, listOf(msg(0), msg(1, role = "system")), "a".repeat(32), "b".repeat(32), 1)
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(repo.hasSyncId("sync-x"))
        assertTrue(db.backupStateDao().pageOwners().isEmpty())
    }

    @Test
    fun liveSessionBySyncId_ignoresDeletedSessions() = runBlocking {
        val s = imported(2)
        repo.deleteLocal(s.id)
        assertNull(repo.liveSessionBySyncId("sync-1"))
        assertTrue(repo.hasSyncId("sync-1"))
    }

    @Test
    fun appendPulled_continuesTheSeqAndAdvancesWrittenSeqWithoutWritingBack() = runBlocking {
        val s = imported(3)
        assertTrue(repo.appendPulled(s.id, 3, listOf(msg(3), msg(4)), 99))
        val rows = repo.messagesOf(s.id)
        assertEquals(listOf(0, 1, 2, 3, 4), rows.map { it.seq })
        assertEquals("m4", rows.last().text)
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(4, st.writtenSeq)
        assertEquals(99L, st.knownUpdated)
        assertTrue(db.backupStateDao().dirtySessionIds(0, "d".repeat(32)).isEmpty())
        assertEquals(t0.plusSeconds(4), repo.get(s.id)!!.lastActivityAt)
    }

    @Test
    fun appendPulled_neverMovesLastActivityBackwards() = runBlocking {
        val s = imported(3)
        repo.append(s.id, "user", "local", null, t0.plusSeconds(500))
        // (the local message is seq 3; pull a stale snapshot of count 4 with an older message)
        assertTrue(repo.appendPulled(s.id, 4, listOf(msg(4).copy(createdAt = t0.plusSeconds(10))), 1))
        assertEquals(t0.plusSeconds(500), repo.get(s.id)!!.lastActivityAt)
    }

    @Test
    fun appendPulled_staleCountOrDeletedSessionChangesNothing() = runBlocking {
        val s = imported(3)
        assertFalse(repo.appendPulled(s.id, 2, listOf(msg(3)), 5))
        assertFalse(repo.appendPulled(s.id, 4, listOf(msg(3)), 5))
        assertEquals(3, repo.messagesOf(s.id).size)
        assertEquals(10L, db.backupStateDao().get(s.id)!!.knownUpdated)
        repo.deleteLocal(s.id)
        assertFalse(repo.appendPulled(s.id, 0, listOf(msg(0)), 5))
        assertTrue(repo.messagesOf(s.id).isEmpty())
    }

    private suspend fun diverged(): Pair<SessionRow, List<MessageRow>> {
        val s = repo.startSession(3, t0)
        repo.setTitle(s.id, "題")
        repo.append(s.id, "user", "m0", null, t0)
        repo.append(s.id, "assistant", "m1", Emotion.JOY, t0.plusSeconds(1), attachments = listOf(photo("pre.jpg", "PRE")))
        repo.append(s.id, "user", "m2", null, t0.plusSeconds(2))
        repo.append(s.id, "assistant", "m3", null, t0.plusSeconds(3), attachments = listOf(photo("tail.jpg", "TAIL")))
        repo.append(s.id, "user", "m4", null, t0.plusSeconds(4))
        db.backupStateDao().upsert(BackupStateEntity(s.id, "p".repeat(32), "d".repeat(32), writtenSeq = 4, knownUpdated = 1))
        return s to repo.messagesOf(s.id)
    }

    @Test
    fun divergeToBranch_movesTheLocalTailToABranchAndAdoptsThePage() = runBlocking {
        val (s, _) = diverged()
        val now = t0.plusSeconds(1000)
        val b = repo.divergeToBranch(s.id, 3, 5, listOf(msg(3, text = "P3", role = "assistant")), 77, now)!!

        // the original now follows the page (first come first served)
        val orig = repo.messagesOf(s.id)
        assertEquals(listOf("m0", "m1", "m2", "P3"), orig.map { it.text })
        assertEquals(listOf(0, 1, 2, 3), orig.map { it.seq })
        val st = db.backupStateDao().get(s.id)!!
        assertEquals(3, st.writtenSeq)
        assertEquals(77L, st.knownUpdated)
        assertEquals("p".repeat(32), st.pageId)

        // the branch keeps everything this device had, under a new identity, and has no page yet
        assertNotEquals(s.syncId, b.syncId)
        assertEquals(s.id, b.branchedFromSessionId)
        assertEquals(3L, b.characterId)
        assertEquals("題", b.title)
        val br = repo.messagesOf(b.id)
        assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), br.map { it.text })
        assertEquals(listOf(0, 1, 2, 3, 4), br.map { it.seq })
        assertEquals(listOf("joy"), br.mapNotNull { it.emotion })
        assertNull(db.backupStateDao().get(b.id))

        // photos: the branch has its own copies; the files of the removed tail are gone, the kept prefix file stays
        val branchPhotoPaths = br.flatMap { it.attachments }.map { it.path }
        assertEquals(2, branchPhotoPaths.size)
        assertTrue(branchPhotoPaths.none { it == "pre.jpg" || it == "tail.jpg" })
        assertTrue(branchPhotoPaths.all { File(dir, it).exists() })
        assertFalse(File(dir, "tail.jpg").exists())
        assertTrue(File(dir, "pre.jpg").exists())
        assertEquals(listOf("pre.jpg"), orig.flatMap { it.attachments }.map { it.path })
        // the branch is written to a NEW page by the next sync
        assertEquals(listOf(b.id), db.backupStateDao().dirtySessionIds(0, "d".repeat(32)).filter { it == b.id })
        assertNotNull(repo.liveSessionBySyncId(b.syncId))
    }

    @Test
    fun divergeToBranch_staleCountOrDeletedSessionChangesNothing() = runBlocking {
        val (s, before) = diverged()
        assertNull(repo.divergeToBranch(s.id, 3, 4, listOf(msg(3, text = "P3")), 77, t0))
        assertNull(repo.divergeToBranch(s.id, 3, 6, listOf(msg(3, text = "P3")), 77, t0))
        assertEquals(before.map { it.text }, repo.messagesOf(s.id).map { it.text })
        assertEquals(4, db.backupStateDao().get(s.id)!!.writtenSeq)
        assertTrue(File(dir, "tail.jpg").exists())
        repo.deleteLocal(s.id)
        assertNull(repo.divergeToBranch(s.id, 3, 5, listOf(msg(3, text = "P3")), 77, t0))
        assertTrue(repo.observeSessions().first().isEmpty()) // no branch was created for the deleted session
    }
}
