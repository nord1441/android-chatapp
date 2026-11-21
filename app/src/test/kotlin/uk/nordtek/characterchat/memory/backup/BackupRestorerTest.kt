package uk.nordtek.characterchat.memory.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import uk.nordtek.characterchat.data.AppDatabase
import uk.nordtek.characterchat.memory.FakeFlushScheduler
import uk.nordtek.characterchat.memory.NotionWriteException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class BackupRestorerTest {
    private lateinit var db: AppDatabase
    private lateinit var chats: ChatRepository
    private lateinit var characters: CharacterRepository
    private val writer = FakeBackupWriter()
    private val t0 = Instant.parse("2026-03-01T12:00:00Z")
    private val clock = Clock.fixed(t0, ZoneOffset.UTC)
    private var databaseId: String? = DB
    private var imported = 0
    private lateinit var restorer: BackupRestorer

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        chats = ChatRepository(db.chatDao(), DirAttachmentFiles(java.nio.file.Files.createTempDirectory("att").toFile()))
        characters = CharacterRepository(db.characterDao())
        restorer = BackupRestorer(writer, chats, characters, { databaseId }, { imported++ }, clock)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun character(name: String): Long =
        characters.save(Character(0, name, null, "p", emptyList(), emptyMap(), Transform(0f, 0f, 1f, 0f)))

    private fun line(seq: Int, role: String, text: String, emotion: String? = null, at: Long = 1_000L + seq, llm: String? = null) =
        BackupTranscript.Line(seq, role, text, emotion, at, llm)

    private val threeLines = listOf(
        line(0, "user", "こんにちは", at = 1_000),
        line(1, "assistant", "やあ", emotion = "joy", at = 2_000, llm = "ANTHROPIC:claude"),
        line(2, "user", "元気?", at = 3_000),
    )

    /** Puts a page into the fake Notion and returns the listing summary for it. */
    private fun page(
        syncId: String = "src-1", pageId: String = "a".repeat(32), body: String? = null, lines: List<BackupTranscript.Line> = threeLines,
        title: String = "元のタイトル", character: String = "Miku",
    ): BackupSessionSummary {
        writer.pages[pageId] = StringBuilder(body ?: (BackupTranscript.header(syncId) + "\n" + BackupTranscript.encode(lines)))
        return BackupSessionSummary(pageId, syncId, title, character, Instant.parse("2026-02-01T00:00:00Z"), lines.size)
    }

    private suspend fun candidate(s: BackupSessionSummary) = RestoreCandidate(s, chats.hasSyncId(s.syncId), emptyList())

    private suspend fun allSessions() = db.chatDao().let { dao -> (1L..50L).mapNotNull { dao.getSession(it) } }

    @Test
    fun restore_createsTheSessionWithAllMessagesInOrder_underTheSourceSyncId() = runBlocking {
        val mikuId = character("Miku")
        val r = restorer.restore(candidate(page()), mikuId)
        val id = (r as RestoreResult.Imported).sessionId
        val s = chats.get(id)!!
        assertEquals(mikuId, s.characterId)
        assertEquals("元のタイトル", s.title)
        assertEquals(t0, s.startedAt)
        assertEquals(Instant.ofEpochMilli(3_000), s.lastActivityAt) // the last message's time, not the restore time
        assertEquals("src-1", s.syncId) // the same conversation, not a copy
        assertNull(s.restoredFromSyncId)
        assertNull(s.notionPageId)
        val m = chats.messagesOf(id)
        assertEquals(listOf("こんにちは", "やあ", "元気?"), m.map { it.text })
        assertEquals(listOf(0, 1, 2), m.map { it.seq })
        assertEquals(listOf("user", "assistant", "user"), m.map { it.role })
        assertEquals(listOf(1_000L, 2_000L, 3_000L), m.map { it.createdAt.toEpochMilli() })
        assertEquals("joy", m[1].emotion)
        assertEquals("ANTHROPIC:claude", m[1].llmLabel)
        assertTrue(m.all { it.attachments.isEmpty() })
        assertEquals(1, imported)
    }

    @Test
    fun restore_unknownEmotionTagBecomesNull() = runBlocking {
        val id = (restorer.restore(candidate(page(lines = listOf(line(0, "assistant", "x", emotion = "<script>")))), character("Miku")) as RestoreResult.Imported).sessionId
        assertNull(chats.messagesOf(id).single().emotion)
    }

    @Test
    fun restore_blankTitleFallsBackToCharacterName_longTitleIsCut() = runBlocking {
        val mikuId = character("Miku")
        val a = (restorer.restore(candidate(page(syncId = "s-a", pageId = "a".repeat(32), title = "  ")), mikuId) as RestoreResult.Imported).sessionId
        assertEquals("Mikuの会話", chats.get(a)!!.title)
        val b = (restorer.restore(candidate(page(syncId = "s-b", pageId = "b".repeat(32), title = "あ".repeat(150))), mikuId) as RestoreResult.Imported).sessionId
        assertEquals(100, chats.get(b)!!.title.codePointCount(0, chats.get(b)!!.title.length))
    }

    @Test
    fun restore_recordsTheSourcePage_andSecondRestoreIsAlreadyImported() = runBlocking {
        val mikuId = character("Miku")
        val s = page()
        val id = (restorer.restore(candidate(s), mikuId) as RestoreResult.Imported).sessionId
        val st = db.backupStateDao().get(id)!!
        assertEquals(s.pageId, st.pageId)
        assertEquals(DB, st.databaseId)
        assertEquals(2, st.writtenSeq) // everything on the page is already written: nothing goes back
        assertEquals(s.lastUpdated.epochSecond, st.knownUpdated)
        // a stale candidate (alreadyImported = false) is still refused, nothing is added
        assertEquals(RestoreResult.AlreadyImported, restorer.restore(RestoreCandidate(s, false, listOf(mikuId)), mikuId))
        assertEquals(1, allSessions().size)
        assertEquals(1, imported)
        assertTrue(candidate(s).alreadyImported)
    }

    @Test
    fun restore_ofADeletedConversationOrAnOldRestoredCopy_isAlreadyImported() = runBlocking {
        val mikuId = character("Miku")
        val gone = chats.startSession(mikuId, t0)
        chats.deleteLocal(gone.id)
        assertEquals(RestoreResult.AlreadyImported, restorer.restore(candidate(page(syncId = gone.syncId)), mikuId))
        // a copy made by the earlier restore (its own syncId, restoredFromSyncId = the page's) stays a separate conversation
        chats.importRestored(mikuId, "copy", "src-1", t0, emptyList())
        assertEquals(RestoreResult.AlreadyImported, restorer.restore(candidate(page(syncId = "src-1", pageId = "b".repeat(32))), mikuId))
        assertEquals(2, allSessions().size)
        assertTrue(db.backupStateDao().pageOwners().isEmpty())
    }

    @Test
    fun restore_sameSyncIdOnThisDevice_isAlreadyImported() = runBlocking {
        val own = chats.startSession(1, t0)
        val r = restorer.restore(candidate(page(syncId = own.syncId)), character("Miku"))
        assertEquals(RestoreResult.AlreadyImported, r)
        assertEquals(listOf(own.id), allSessions().map { it.id })
        assertEquals(0, imported)
    }

    @Test
    fun restore_pageHeaderSyncIdDecidesAlreadyImported_notTheListedOne() = runBlocking {
        val own = chats.startSession(1, t0)
        val s = page(syncId = own.syncId).copy(syncId = "listed-other")
        assertEquals(RestoreResult.AlreadyImported, restorer.restore(candidate(s), character("Miku")))
        assertEquals(1, allSessions().size)
    }

    @Test
    fun restore_autoLinksUniqueSameNameCharacter() = runBlocking {
        val miku = character("Miku")
        character("Rin")
        val r = restorer.restore(candidate(page(character = " Miku ")), null)
        assertEquals(miku, chats.get((r as RestoreResult.Imported).sessionId)!!.characterId)
    }

    @Test
    fun restore_requiresCharacterWhenNoneOrManyMatch() = runBlocking {
        val s = page()
        assertEquals(RestoreResult.CharacterRequired, restorer.restore(candidate(s), null)) // none
        val a = character("Miku")
        character("Miku")
        assertEquals(RestoreResult.CharacterRequired, restorer.restore(candidate(s), null)) // two
        assertEquals(RestoreResult.CharacterRequired, restorer.restore(candidate(s), 9999L)) // unknown id
        assertTrue(allSessions().isEmpty())
        assertTrue(chats.get((restorer.restore(candidate(s), a) as RestoreResult.Imported).sessionId) != null)
    }

    @Test
    fun restore_readsAndDecodesOnTheInjectedDispatcher() = runBlocking {
        val mikuId = character("Miku")
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "restore-decode") }
        try {
            val r = BackupRestorer(writer, chats, characters, { databaseId }, { imported++ }, clock, pool.asCoroutineDispatcher())
            assertTrue(r.restore(candidate(page()), mikuId) is RestoreResult.Imported)
            assertEquals(listOf("restore-decode"), writer.readThreads.map { it.substringBefore(" @") })
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun restore_byDefaultDoesNotDecodeOnTheCallersThread() = runBlocking {
        val mikuId = character("Miku")
        val caller = Thread.currentThread().name
        assertTrue(restorer.restore(candidate(page()), mikuId) is RestoreResult.Imported)
        val t = writer.readThreads.single()
        assertNotEquals(caller, t)
        assertTrue(t, t.startsWith("DefaultDispatcher-worker"))
    }

    @Test
    fun restore_rejectedPage_leavesNoSessionAndNoMessages() = runBlocking {
        val mikuId = character("Miku")
        val good = BackupTranscript.encode(threeLines)
        val bad = mapOf(
            "unknown version" to "```txt\n{\"v\":2,\"sync\":\"x\"}\n```\n$good",
            "broken line" to BackupTranscript.header("x") + "\n```txt\n{\"seq\":0,\"p\":0\n```",
            "bad role" to BackupTranscript.header("x") + "\n```txt\n" +
                "{\"seq\":0,\"p\":0,\"n\":1,\"role\":\"system\",\"text\":\"t\",\"emotion\":null,\"at\":1,\"llm\":null}\n```",
            "no header" to "just text",
            "too many" to BackupTranscript.header("x") + "\n" + BackupTranscript.encode((0..BackupTranscript.Limits().maxMessages).map { line(it, "user", "m") }),
        )
        for ((name, body) in bad) {
            val r = restorer.restore(candidate(page(body = body)), mikuId)
            assertTrue("$name: $r", r is RestoreResult.Rejected)
        }
        assertTrue(allSessions().isEmpty())
        assertEquals(0, db.query("SELECT COUNT(*) FROM messages", null).use { it.moveToFirst(); it.getInt(0) })
        assertTrue(db.backupStateDao().pageOwners().isEmpty())
        assertEquals(0, imported)
    }

    @Test
    fun restore_pageWithASeqGapOrAnotherHeaderIdentity_isRejected_andStoresNothing() = runBlocking {
        val mikuId = character("Miku")
        val gap = BackupTranscript.header("src-1") + "\n" + BackupTranscript.encode(listOf(line(0, "user", "a"), line(1, "assistant", "b"), line(5, "user", "c")))
        assertEquals(RestoreResult.Rejected(BackupTranscript.Reject.CORRUPT), restorer.restore(candidate(page(body = gap)), mikuId))
        // the listing says "listed", the page header says another conversation: that is not what the user picked
        val other = page(syncId = "listed", pageId = "b".repeat(32), body = BackupTranscript.header("someone-else") + "\n" + BackupTranscript.encode(threeLines))
        assertEquals(RestoreResult.Rejected(BackupTranscript.Reject.CORRUPT), restorer.restore(candidate(other), mikuId))
        assertTrue(allSessions().isEmpty())
        assertTrue(db.backupStateDao().pageOwners().isEmpty())
    }

    @Test
    fun restore_ofAConversationThatAppearedMeanwhile_isAlreadyImported_notADuplicate() = runBlocking {
        val mikuId = character("Miku")
        val s = page()
        // the catch-up imported it between the listing and the insert
        chats.importSynced(mikuId, "t", "src-1", t0, listOf(uk.nordtek.characterchat.chat.RestoredMessage("user", "x", null, t0, null)), s.pageId, DB, 1)
        val racing = object : BackupWriter by writer {
            override suspend fun readPage(databaseId: String, pageId: String): String = writer.readPage(databaseId, pageId)
        }
        val r = BackupRestorer(racing, chats, characters, { databaseId }, { imported++ }, clock)
        assertEquals(RestoreResult.AlreadyImported, r.restore(RestoreCandidate(s, false, listOf(mikuId)), mikuId))
        assertEquals(1, allSessions().size)
    }

    @Test
    fun restore_sameSeqWrittenTwice_restoresOnce_firstWins() = runBlocking {
        val body = BackupTranscript.header("src-1") + "\n" + BackupTranscript.encode(listOf(line(0, "user", "first"), line(1, "assistant", "r"))) +
            "\n" + BackupTranscript.encode(listOf(line(0, "user", "second")))
        val id = (restorer.restore(candidate(page(body = body)), character("Miku")) as RestoreResult.Imported).sessionId
        assertEquals(listOf("first", "r"), chats.messagesOf(id).map { it.text })
    }

    @Test
    fun restore_imageMessagesBecomePlaceholderTextOnly() = runBlocking {
        val id = (restorer.restore(candidate(page(lines = listOf(line(0, "user", "[写真2枚]"), line(1, "assistant", "かわいい")))), character("Miku")) as RestoreResult.Imported).sessionId
        val m = chats.messagesOf(id)
        assertEquals("[写真2枚]", m[0].text)
        assertTrue(m.all { it.attachments.isEmpty() })
        assertEquals(0, db.query("SELECT COUNT(*) FROM attachments", null).use { it.moveToFirst(); it.getInt(0) })
    }

    @Test
    fun restore_neverTouchesAnExistingLocalSession() = runBlocking {
        val mikuId = character("Miku")
        val local = chats.startSession(mikuId, t0.minusSeconds(100))
        chats.append(local.id, "user", "local", null, t0.minusSeconds(99))
        val snapshot = chats.get(local.id)
        restorer.restore(candidate(page()), mikuId)
        assertEquals(listOf("local"), chats.messagesOf(local.id).map { it.text })
        assertEquals(snapshot, chats.get(local.id))
    }

    @Test
    fun restore_thenSync_writesNothingUntilThereIsSomethingNew_thenAppendsToTheSamePage() = runBlocking {
        val mikuId = character("Miku")
        val src = page()
        val before = writer.pages.getValue(src.pageId).toString()
        val id = (restorer.restore(candidate(src), mikuId) as RestoreResult.Imported).sessionId
        val config = object : BackupConfig {
            override fun enabled() = true
            override fun databaseId() = DB
            override fun notBefore() = 0L
        }
        val sync = BackupSync(chats, db.backupStateDao(), writer, { "Miku" }, config, FakeFlushScheduler(), clock, ZoneOffset.UTC)
        sync.syncAll()
        assertTrue(writer.done.isEmpty())
        assertEquals(before, writer.pages.getValue(src.pageId).toString()) // the page is untouched: no echo, no copy
        chats.append(id, "assistant", "続き", null, t0.plusSeconds(6))
        sync.syncAll()
        assertTrue(writer.done.filterIsInstance<FakeBackupWriter.Call.Create>().isEmpty())
        assertEquals(listOf(src.pageId), writer.pages.keys.toList())
        val append = writer.done.filterIsInstance<FakeBackupWriter.Call.Append>().single()
        assertEquals(src.pageId, append.pageId)
        assertEquals(4, append.messageCount)
        val d = BackupTranscript.decode(writer.pages.getValue(src.pageId).toString()) as BackupTranscript.Decoded.Ok
        assertEquals("src-1", d.syncId)
        assertEquals(listOf("こんにちは", "やあ", "元気?", "続き"), d.lines.map { it.text }) // the chain continues the old lines
    }

    @Test
    fun restoredSession_canBeResumedAndContinued() = runBlocking {
        val id = (restorer.restore(candidate(page()), character("Miku")) as RestoreResult.Imported).sessionId
        chats.resume(id, t0.plusSeconds(5))
        assertEquals(listOf("こんにちは", "[emotion:joy]やあ", "元気?"), chats.toHistory(id, imagesAllowed = false).map { (it as? uk.nordtek.characterchat.llm.LlmMessage.User)?.text ?: (it as uk.nordtek.characterchat.llm.LlmMessage.Assistant).text })
        chats.append(id, "assistant", "続き", null, t0.plusSeconds(6))
        assertEquals(listOf(0, 1, 2, 3), chats.messagesOf(id).map { it.seq })
    }

    @Test
    fun restore_writerFailure_isFailed_andNothingIsStored() = runBlocking {
        val mikuId = character("Miku")
        val s = BackupSessionSummary("c".repeat(32), "gone", "t", "Miku", t0, 1) // page not in the fake => getValue throws
        writer.pages.clear()
        val failing = object : BackupWriter by writer {
            override suspend fun readPage(databaseId: String, pageId: String): String =
                throw NotionWriteException(NotionWriteException.Kind.TRANSIENT, "secret detail")
        }
        val r = BackupRestorer(failing, chats, characters, { databaseId }, { imported++ }, clock).restore(candidate(s), mikuId)
        assertEquals(RestoreResult.Failed, r)
        assertTrue(allSessions().isEmpty())
    }

    @Test
    fun restore_withoutBackupDatabase_isFailed() = runBlocking {
        databaseId = null
        assertEquals(RestoreResult.Failed, restorer.restore(candidate(page()), character("Miku")))
        try {
            restorer.list(null)
            org.junit.Assert.fail("expected NotionWriteException")
        } catch (e: NotionWriteException) {
            assertEquals(NotionWriteException.Kind.PERMANENT, e.kind)
        }
    }

    @Test
    fun list_marksAlreadyImportedAndKeepsCursor() = runBlocking {
        val miku = character("Miku")
        character("Miku")
        val rin = character("Rin")
        val own = chats.startSession(rin, t0)
        val restoredId = (restorer.restore(candidate(page(syncId = "was-restored", pageId = "d".repeat(32))), miku) as RestoreResult.Imported).sessionId
        assertTrue(restoredId > 0)
        val fresh = page(syncId = "fresh", pageId = "e".repeat(32))
        val mine = fresh.copy(pageId = "f".repeat(32), syncId = own.syncId, characterName = "Rin")
        val restoredSummary = fresh.copy(pageId = "d".repeat(32), syncId = "was-restored")
        writer.listing = { cursor -> BackupListPage(listOf(fresh, mine, restoredSummary), if (cursor == null) "next-1" else null) }
        val (items, next) = restorer.list(null)
        assertEquals("next-1", next)
        assertEquals(listOf(false, true, true), items.map { it.alreadyImported })
        assertEquals(2, items[0].matchingCharacterIds.size)
        assertEquals(listOf(rin), items[1].matchingCharacterIds)
        assertNull(restorer.list("next-1").second)
    }

    private companion object {
        const val DB = "0123456789abcdef0123456789abcdef"
    }
}
