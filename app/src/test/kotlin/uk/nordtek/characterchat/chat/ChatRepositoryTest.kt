package uk.nordtek.characterchat.chat

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.CharacterEntity
import uk.nordtek.characterchat.llm.LlmMessage
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ChatRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private val t0 = Instant.parse("2026-01-01T12:00:00Z")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ChatRepository(db.chatDao())
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun startSessionDefaults() = runBlocking {
        val s = repo.startSession(7, t0)
        assertTrue(s.id > 0)
        assertEquals(7L, s.characterId)
        assertEquals(t0, s.startedAt)
        assertEquals(t0, s.lastActivityAt)
        assertNull(s.notionPageId)
        assertEquals("", s.title)
    }

    @Test
    fun appendUpdatesLastActivityAndStoresEmotion() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "assistant", "hi", Emotion.JOY, t0.plusSeconds(60))
        repo.append(s.id, "user", "yo", null, t0.plusSeconds(90))
        val msgs = repo.observeMessages(s.id).first()
        assertEquals(listOf("assistant", "user"), msgs.map { it.role })
        assertEquals(listOf("joy", null), msgs.map { it.emotion })
        assertEquals(t0.plusSeconds(60), msgs[0].createdAt)
        assertEquals(t0.plusSeconds(90), repo.observeSessions().first().single().lastActivityAt)
    }

    @Test
    fun messagesOrderedByCreatedAtThenIdEvenWithIdenticalTimestamps() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "user", "late", null, t0.plusSeconds(10))
        repo.append(s.id, "user", "a", null, t0.plusSeconds(5))
        repo.append(s.id, "assistant", "b", null, t0.plusSeconds(5))
        repo.append(s.id, "user", "c", null, t0.plusSeconds(5))
        assertEquals(listOf("a", "b", "c", "late"), repo.observeMessages(s.id).first().map { it.text })
    }

    @Test
    fun sessionsOrderedMostRecentlyActiveFirst() = runBlocking {
        val a = repo.startSession(1, t0)
        val b = repo.startSession(1, t0.plusSeconds(10))
        assertEquals(listOf(b.id, a.id), repo.observeSessions().first().map { it.id })
        repo.append(a.id, "user", "x", null, t0.plusSeconds(20))
        assertEquals(listOf(a.id, b.id), repo.observeSessions().first().map { it.id })
    }

    @Test
    fun setTitleAndNotionPageUpdateInPlaceKeepingMessages() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "user", "x", null, t0)
        repo.setTitle(s.id, "Trip")
        repo.setNotionPage(s.id, "page-1")
        val row = repo.observeSessions().first().single()
        assertEquals("Trip", row.title)
        assertEquals("page-1", row.notionPageId)
        assertEquals(s.startedAt, row.startedAt)
        assertEquals(1, repo.observeMessages(s.id).first().size)
    }

    @Test
    fun resumeSetsLastActivityToNow() = runBlocking {
        val s = repo.startSession(1, t0)
        val later = t0.plusSeconds(3 * 3600)
        assertTrue(SessionPolicy().needsNewSession(s.lastActivityAt, later))
        val r = repo.resume(s.id, later)
        assertEquals(later, r.lastActivityAt)
        assertEquals(s.startedAt, r.startedAt)
        assertFalse(SessionPolicy().needsNewSession(r.lastActivityAt, later))
        assertEquals(later, repo.observeSessions().first().single().lastActivityAt)
    }

    @Test
    fun resumeUnknownThrows() = runBlocking {
        try { repo.resume(999, t0); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun toHistoryChronologicalWithRoleMapping() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "assistant", "second", Emotion.SAD, t0.plusSeconds(2))
        repo.append(s.id, "user", "first", null, t0.plusSeconds(1))
        repo.append(s.id, "user", "third", null, t0.plusSeconds(3))
        assertEquals(
            listOf(LlmMessage.User("first"), LlmMessage.Assistant("second", emptyList()), LlmMessage.User("third")),
            repo.toHistory(s.id),
        )
    }

    @Test
    fun deleteLocalIsSoft() = runBlocking {
        val keep = repo.startSession(1, t0)
        val s = repo.startSession(1, t0.plusSeconds(1))
        repo.setNotionPage(s.id, "page-9")
        repo.append(s.id, "user", "x", null, t0.plusSeconds(2))
        repo.deleteLocal(s.id)

        assertEquals(listOf(keep.id), repo.observeSessions().first().map { it.id })
        assertTrue(repo.observeMessages(s.id).first().isEmpty())
        assertTrue(repo.toHistory(s.id).isEmpty())
        val retained = db.chatDao().getSession(s.id)
        assertNotNull(retained)
        assertTrue(retained!!.deletedLocally)
        assertEquals("page-9", retained.notionPageId)
        try { repo.resume(s.id, t0.plusSeconds(5)); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun appendToDeletedSessionIsIgnored() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.deleteLocal(s.id)
        repo.append(s.id, "user", "late", null, t0.plusSeconds(1))
        assertTrue(repo.observeMessages(s.id).first().isEmpty())
    }

    @Test
    fun deletingCharacterLeavesSessions() = runBlocking {
        val charRepo = CharacterRepository(db.characterDao())
        val cid = db.characterDao().upsert(
            CharacterEntity(0, "Miku", null, "p", "[]", "{}", 0f, 0f, 1f, 0f),
        )
        val s = repo.startSession(cid, t0)
        repo.append(s.id, "user", "hello", null, t0)
        charRepo.delete(cid)
        assertEquals(listOf(s.id), repo.observeSessions().first().map { it.id })
        assertEquals(1, repo.observeMessages(s.id).first().size)
    }
}
