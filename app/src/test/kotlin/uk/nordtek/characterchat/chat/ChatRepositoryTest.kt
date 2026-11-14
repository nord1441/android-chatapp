package uk.nordtek.characterchat.chat

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.data.AttachmentEntity
import uk.nordtek.characterchat.data.CharacterEntity
import uk.nordtek.characterchat.data.ChatDao
import uk.nordtek.characterchat.data.MessageEntity
import uk.nordtek.characterchat.data.SessionEntity
import uk.nordtek.characterchat.llm.LlmMessage
import java.io.File
import java.time.Duration
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ChatRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private val t0 = Instant.parse("2026-01-01T12:00:00Z")
    private val PAGE = "11111111111111111111111111111111"

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        dir = tmp.newFolder("attachments")
        repo = ChatRepository(db.chatDao(), DirAttachmentFiles(dir))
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
        repo.setNotionPage(s.id, PAGE)
        val row = repo.observeSessions().first().single()
        assertEquals("Trip", row.title)
        assertEquals(PAGE, row.notionPageId)
        assertEquals(s.startedAt, row.startedAt)
        assertEquals(1, repo.observeMessages(s.id).first().size)
    }

    @Test
    fun setNotionPageStoresNormalizedId() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.setNotionPage(s.id, "1429989F-E8AC-4EFF-BC8F-57F56486DB54")
        assertEquals("1429989fe8ac4effbc8f57f56486db54", repo.get(s.id)!!.notionPageId)
    }

    @Test
    fun setNotionPageRejectsNonIds() = runBlocking {
        val s = repo.startSession(1, t0)
        for (bad in listOf("page-1", "", "https://evil.example/1429989fe8ac4effbc8f57f56486db54")) {
            try { repo.setNotionPage(s.id, bad); fail(bad) } catch (_: IllegalArgumentException) {}
        }
        assertNull(repo.get(s.id)!!.notionPageId)
    }

    @Test
    fun hasNotionPageIncludesDeletedSessions() = runBlocking {
        val s = repo.startSession(1, t0)
        assertFalse(repo.hasNotionPage(PAGE))
        repo.setNotionPage(s.id, PAGE)
        assertTrue(repo.hasNotionPage(PAGE))
        assertTrue(repo.hasNotionPage("11111111-1111-1111-1111-111111111111"))
        repo.deleteLocal(s.id)
        assertTrue(repo.hasNotionPage(PAGE))
        assertFalse(repo.hasNotionPage("22222222222222222222222222222222"))
        assertFalse(repo.hasNotionPage("not-an-id"))
    }

    @Test
    fun getUnknownIsNull() = runBlocking {
        assertNull(repo.get(404))
    }

    @Test
    fun resumeSetsLastActivityToNow() = runBlocking {
        val s = repo.startSession(1, t0)
        val later = t0.plusSeconds(3 * 3600)
        assertTrue(SessionPolicy(Duration.ofMinutes(30)).needsNewSession(s.lastActivityAt, later))
        val r = repo.resume(s.id, later)
        assertEquals(later, r.lastActivityAt)
        assertEquals(s.startedAt, r.startedAt)
        assertFalse(SessionPolicy(Duration.ofMinutes(30)).needsNewSession(r.lastActivityAt, later))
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
            listOf(LlmMessage.User("first"), LlmMessage.Assistant("[emotion:sad]second", emptyList()), LlmMessage.User("third")),
            repo.toHistory(s.id, true),
        )
    }

    @Test
    fun historyPrefixesStoredEmotionOnlyAndDbTextStaysUntagged() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "assistant", "tagged", Emotion.JOY, t0.plusSeconds(1))
        repo.append(s.id, "assistant", "plain", null, t0.plusSeconds(2))
        assertEquals(
            listOf(LlmMessage.Assistant("[emotion:joy]tagged", emptyList()), LlmMessage.Assistant("plain", emptyList())),
            repo.toHistory(s.id, true),
        )
        assertEquals(listOf("tagged", "plain"), repo.observeMessages(s.id).first().map { it.text })
    }

    @Test
    fun deleteLocalIsSoft() = runBlocking {
        val keep = repo.startSession(1, t0)
        val s = repo.startSession(1, t0.plusSeconds(1))
        repo.setNotionPage(s.id, PAGE)
        repo.append(s.id, "user", "x", null, t0.plusSeconds(2))
        repo.deleteLocal(s.id)

        assertEquals(listOf(keep.id), repo.observeSessions().first().map { it.id })
        assertTrue(repo.observeMessages(s.id).first().isEmpty())
        assertTrue(repo.toHistory(s.id, true).isEmpty())
        val retained = db.chatDao().getSession(s.id)
        assertNotNull(retained)
        assertTrue(retained!!.deletedLocally)
        assertEquals(PAGE, retained.notionPageId)
        assertEquals(PAGE, repo.get(s.id)!!.notionPageId)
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

    @Test
    fun liveSessionHidesDeletedAndUnknown() = runBlocking {
        val s = repo.startSession(1, t0)
        assertEquals(s, repo.liveSession(s.id))
        repo.deleteLocal(s.id)
        assertEquals(null, repo.liveSession(s.id))
        assertEquals(s.id, repo.get(s.id)?.id) // the row itself is kept
        assertEquals(null, repo.liveSession(9_999))
    }

    private fun photo(name: String, content: String = name): NewAttachment {
        File(dir, name).writeText(content)
        return NewAttachment(name, "image/jpeg", 10, 20)
    }

    private suspend fun fourPhotoTurns(): Long {
        val s = repo.startSession(1, t0)
        for (n in 1..4) {
            repo.append(s.id, "user", "q$n", null, t0.plusSeconds(n * 10L), attachments = listOf(photo("p$n.jpg")))
            repo.append(s.id, "assistant", "a$n", null, t0.plusSeconds(n * 10L + 1))
        }
        return s.id
    }

    @Test
    fun appendStoresAttachmentsInOrder() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "user", "x", null, t0, attachments = listOf(photo("a.jpg"), photo("b.jpg")))
        val m = repo.observeMessages(s.id).first()[0]
        assertEquals(listOf("a.jpg", "b.jpg"), m.attachments.map { it.path })
        assertEquals(10, m.attachments[0].width)
    }

    @Test
    fun appendToDeletedSessionStoresNothing() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.deleteLocal(s.id)
        repo.append(s.id, "user", "x", null, t0, attachments = listOf(photo("a.jpg")))
        assertTrue(db.chatDao().allAttachmentPaths().isEmpty())
    }

    @Test
    fun historySendsImagesOnlyForRecentUserTurns() = runBlocking {
        val id = fourPhotoTurns()
        val users = repo.toHistory(id, true).filterIsInstance<LlmMessage.User>()
        assertEquals(4, users.size)
        assertTrue(users[0].images.isEmpty()); assertEquals("[写真1枚] q1", users[0].text)
        assertTrue(users[1].images.isEmpty()); assertEquals("[写真1枚] q2", users[1].text)
        for (n in 3..4) {
            val u = users[n - 1]
            assertEquals("q$n", u.text)
            assertEquals(1, u.images.size)
            assertEquals(java.util.Base64.getEncoder().encodeToString("p$n.jpg".toByteArray()), u.images[0].base64)
        }
    }

    @Test
    fun historyReplacesAllImagesWhenNotAllowed() = runBlocking {
        val id = fourPhotoTurns()
        val users = repo.toHistory(id, false).filterIsInstance<LlmMessage.User>()
        assertTrue(users.all { it.images.isEmpty() && it.text.startsWith("[写真1枚]") })
    }

    @Test
    fun historyMissingFileFallsBackToPlaceholder() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "user", "see", null, t0, attachments = listOf(photo("gone.jpg")))
        File(dir, "gone.jpg").delete()
        val u = repo.toHistory(s.id, true).single() as LlmMessage.User
        assertTrue(u.images.isEmpty())
        assertEquals("[写真1枚] see", u.text)
    }

    @Test
    fun loadImagesSkipsMissingFiles() = runBlocking {
        val a = photo("a.jpg", "AAA")
        val gone = NewAttachment("nope.jpg", "image/jpeg", 1, 1)
        val imgs = repo.loadImages(listOf(gone, a))
        assertEquals(1, imgs.size)
        assertEquals("image/jpeg", imgs[0].mimeType)
        assertEquals(java.util.Base64.getEncoder().encodeToString("AAA".toByteArray()), imgs[0].base64)
    }

    @Test
    fun deleteLocalRemovesAttachmentFiles() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "user", "x", null, t0, attachments = listOf(photo("a.jpg")))
        repo.deleteLocal(s.id)
        assertFalse(File(dir, "a.jpg").exists())
    }

    @Test
    fun sweepRemovesOnlyOldUnreferencedFiles() = runBlocking {
        val s = repo.startSession(1, t0)
        repo.append(s.id, "user", "x", null, t0, attachments = listOf(photo("ref.jpg")))
        photo("old.jpg"); photo("new.jpg")
        val cutoff = Instant.parse("2026-06-01T00:00:00Z")
        File(dir, "ref.jpg").setLastModified(cutoff.minusSeconds(100).toEpochMilli())
        File(dir, "old.jpg").setLastModified(cutoff.minusSeconds(100).toEpochMilli())
        File(dir, "new.jpg").setLastModified(cutoff.plusSeconds(100).toEpochMilli())
        repo.sweepOrphanAttachments(cutoff)
        assertTrue(File(dir, "ref.jpg").exists())
        assertFalse(File(dir, "old.jpg").exists())
        assertTrue(File(dir, "new.jpg").exists())
    }

    private suspend fun branchSource(): Pair<SessionRow, List<MessageRow>> {
        val s = repo.startSession(3, t0)
        repo.setTitle(s.id, "題")
        repo.append(s.id, "user", "u1", null, t0.plusSeconds(10), attachments = listOf(photo("src1.jpg", "PIC1")))
        repo.append(s.id, "assistant", "a1", Emotion.JOY, t0.plusSeconds(11), llmLabel = "P:m")
        repo.append(s.id, "user", "u2", null, t0.plusSeconds(20))
        repo.append(s.id, "assistant", "a2", null, t0.plusSeconds(21))
        return s to repo.observeMessages(s.id).first()
    }

    @Test
    fun branchCopiesMessagesBeforeEditPoint() = runBlocking {
        val (s, msgs) = branchSource()
        val b = repo.branch(s.id, msgs[2].id, t0.plusSeconds(100))
        assertEquals(3L, b.characterId)
        assertEquals(t0.plusSeconds(100), b.startedAt)
        assertEquals(t0.plusSeconds(100), b.lastActivityAt)
        assertEquals("題", b.title)
        assertNull(b.notionPageId)
        assertEquals(s.id, b.branchedFromSessionId)
        val got = repo.observeMessages(b.id).first()
        assertEquals(listOf("u1", "a1"), got.map { it.text })
        assertEquals(msgs.take(2).map { Triple(it.emotion, it.llmLabel, it.createdAt) }, got.map { Triple(it.emotion, it.llmLabel, it.createdAt) })
        assertEquals(msgs.take(2).map { it.role }, got.map { it.role })
    }

    @Test
    fun branchLeavesSourceUntouched() = runBlocking {
        val (s, msgs) = branchSource()
        val before = repo.get(s.id)!!
        repo.branch(s.id, msgs[2].id, t0.plusSeconds(100))
        val after = repo.observeMessages(s.id).first()
        assertEquals(msgs, after)
        val row = repo.get(s.id)!!
        assertEquals(before, row)
        assertEquals(t0.plusSeconds(21), row.lastActivityAt)
        assertEquals("題", row.title)
        assertTrue(File(dir, "src1.jpg").exists())
    }

    @Test
    fun branchCopiesAttachmentsToNewFiles() = runBlocking {
        val (s, msgs) = branchSource()
        val b = repo.branch(s.id, msgs[2].id, t0.plusSeconds(100))
        val att = repo.observeMessages(b.id).first()[0].attachments.single()
        assertTrue(att.path != "src1.jpg")
        assertEquals("PIC1", File(dir, att.path).readText())
        assertEquals(10, att.width)
        repo.deleteLocal(s.id)
        assertFalse(File(dir, "src1.jpg").exists())
        assertTrue(File(dir, att.path).exists())
    }

    @Test
    fun branchOfBranchWorks() = runBlocking {
        val (s, msgs) = branchSource()
        val b1 = repo.branch(s.id, msgs[2].id, t0.plusSeconds(100))
        repo.append(b1.id, "user", "u3", null, t0.plusSeconds(110))
        val m = repo.observeMessages(b1.id).first()
        val b2 = repo.branch(b1.id, m.last().id, t0.plusSeconds(120))
        assertEquals(b1.id, b2.branchedFromSessionId)
        assertEquals(listOf("u1", "a1"), repo.observeMessages(b2.id).first().map { it.text })
    }

    @Test
    fun branchRejectsAssistantMessageOrDeletedSource() = runBlocking {
        val (s, msgs) = branchSource()
        val other = repo.startSession(3, t0)
        repo.append(other.id, "user", "x", null, t0)
        val otherMsg = repo.observeMessages(other.id).first()[0]
        for (bad in listOf(msgs[1].id, 9_999L, otherMsg.id)) {
            try { repo.branch(s.id, bad, t0); fail("expected IAE for $bad") } catch (_: IllegalArgumentException) {}
        }
        repo.deleteLocal(s.id)
        try { repo.branch(s.id, msgs[2].id, t0); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun copyAttachmentsForDraftDuplicatesFiles() = runBlocking {
        val (s, msgs) = branchSource()
        val copies = repo.copyAttachmentsForDraft(msgs[0].id)
        assertEquals(1, copies.size)
        assertTrue(copies[0].path != "src1.jpg")
        assertEquals("PIC1", File(dir, copies[0].path).readText())
        assertEquals(emptyList<NewAttachment>(), repo.copyAttachmentsForDraft(msgs[2].id))
        assertEquals(emptyList<NewAttachment>(), repo.copyAttachmentsForDraft(9_999))
    }

    /** A repo whose insertBranch runs [after] once the real insert has committed (or [fail]s instead of inserting). */
    private fun repoWithInsert(fail: Throwable? = null, after: suspend () -> Unit = {}): ChatRepository {
        val real = db.chatDao()
        val dao = object : ChatDao by real {
            override suspend fun insertBranch(session: SessionEntity, messages: List<Pair<MessageEntity, List<AttachmentEntity>>>): Long {
                fail?.let { throw it }
                val id = real.insertBranch(session, messages)
                after()
                return id
            }
        }
        return ChatRepository(dao, DirAttachmentFiles(dir))
    }

    @Test
    fun branchCancelledAfterCommitKeepsTheCopiedFiles() = runBlocking {
        val (s, msgs) = branchSource()
        lateinit var job: Job
        // Like Room's suspend transaction: the rows are committed, then the caller's cancellation is noticed on exit.
        val r = repoWithInsert(after = { job.cancel(); yield() })
        job = launch { r.branch(s.id, msgs[2].id, t0.plusSeconds(100)) }
        job.join()
        val branch = repo.observeSessions().first().single { it.id != s.id }
        val att = repo.observeMessages(branch.id).first()[0].attachments.single()
        assertTrue("committed rows keep their photo file", File(dir, att.path).exists())
    }

    @Test
    fun branchInsertFailureDeletesTheCopies() = runBlocking {
        val (s, msgs) = branchSource()
        val r = repoWithInsert(fail = IllegalStateException("disk full"))
        try { r.branch(s.id, msgs[2].id, t0.plusSeconds(100)); fail() } catch (_: IllegalStateException) {}
        assertEquals(listOf("src1.jpg"), dir.list()!!.toList())
        assertEquals(1, repo.observeSessions().first().size)
    }

    @Test
    fun branchOfPhotoOnlyMessageWithMissingFileKeepsAPlaceholder() = runBlocking {
        val s = repo.startSession(3, t0)
        repo.append(s.id, "user", "", null, t0.plusSeconds(10), attachments = listOf(photo("only.jpg")))
        repo.append(s.id, "assistant", "a1", null, t0.plusSeconds(11))
        repo.append(s.id, "user", "see", null, t0.plusSeconds(20), attachments = listOf(photo("gone.jpg")))
        repo.append(s.id, "assistant", "a2", null, t0.plusSeconds(21))
        repo.append(s.id, "user", "u3", null, t0.plusSeconds(30))
        File(dir, "only.jpg").delete()
        File(dir, "gone.jpg").delete()
        val msgs = repo.observeMessages(s.id).first()
        val b = repo.branch(s.id, msgs[4].id, t0.plusSeconds(100))
        val got = repo.observeMessages(b.id).first()
        assertEquals(listOf("[写真1枚]", "a1", "[写真1枚] see", "a2"), got.map { it.text })
        assertTrue(got.all { it.attachments.isEmpty() })
        assertEquals(LlmMessage.User("[写真1枚]"), repo.toHistory(b.id, true).first())
    }
}
