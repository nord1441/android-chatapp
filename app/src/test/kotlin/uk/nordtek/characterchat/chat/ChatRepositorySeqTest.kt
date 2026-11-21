package uk.nordtek.characterchat.chat

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.data.AppDatabase
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ChatRepositorySeqTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    @get:Rule val tmp = TemporaryFolder()
    private val t0 = Instant.parse("2026-01-01T12:00:00Z")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ChatRepository(db.chatDao(), DirAttachmentFiles(tmp.newFolder("attachments")))
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun append_assignsConsecutiveSeqPerSession() = runBlocking {
        val a = repo.startSession(1, t0)
        val b = repo.startSession(1, t0)
        for (i in 0 until 3) {
            repo.append(a.id, "user", "a$i", null, t0.plusSeconds(i * 2L))
            repo.append(b.id, "user", "b$i", null, t0.plusSeconds(i * 2L + 1))
        }
        assertEquals(listOf(0, 1, 2), repo.messagesOf(a.id).map { it.seq })
        assertEquals(listOf(0, 1, 2), repo.messagesOf(b.id).map { it.seq })
        assertEquals(listOf("a0", "a1", "a2"), repo.messagesOf(a.id).map { it.text })
    }

    @Test
    fun branch_copiesMessagesWithFreshSeqAndNewSyncId() = runBlocking {
        val src = repo.startSession(1, t0)
        repo.append(src.id, "user", "u0", null, t0.plusSeconds(1))
        repo.append(src.id, "assistant", "a0", null, t0.plusSeconds(2))
        repo.append(src.id, "user", "u1", null, t0.plusSeconds(3))
        val cut = repo.messagesOf(src.id)[2].id
        val br = repo.branch(src.id, cut, t0.plusSeconds(10))
        assertNotEquals(src.syncId, br.syncId)
        assertTrue(br.syncId.isNotBlank())
        assertEquals(listOf(0, 1), repo.messagesOf(br.id).map { it.seq })
        assertEquals(listOf("u0", "a0"), repo.messagesOf(br.id).map { it.text })
    }

    @Test
    fun startSession_generatesUniqueSyncId() = runBlocking {
        val a = repo.startSession(1, t0)
        val b = repo.startSession(1, t0)
        assertTrue(a.syncId.isNotBlank())
        assertNotEquals(a.syncId, b.syncId)
        assertEquals(a.syncId, repo.get(a.id)!!.syncId)
        assertTrue(repo.hasSyncId(a.syncId))
        assertFalse(repo.hasSyncId("nope"))
    }

    @Test
    fun hasSyncId_alsoCoversRestoredFromSyncId() = runBlocking {
        assertFalse(repo.hasSyncId("src-x"))
        val r = repo.importRestored(
            1, "t", "src-x", t0,
            listOf(RestoredMessage("user", "hi", null, t0.minusSeconds(60), null)),
        )
        assertEquals("src-x", repo.get(r.id)!!.restoredFromSyncId)
        assertNotEquals("src-x", r.syncId)
        assertTrue(repo.hasSyncId("src-x")) // only restoredFromSyncId matches
        assertTrue(repo.hasSyncId(r.syncId))
    }
}
