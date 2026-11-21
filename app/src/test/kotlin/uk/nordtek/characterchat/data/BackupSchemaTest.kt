package uk.nordtek.characterchat.data

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackupSchemaTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)
    private var db: AppDatabase? = null

    @After
    fun tearDown() { db?.close() }

    @Test
    fun migration1to2_keepsRowsAndFillsSyncIdAndSeq() {
        helper.createDatabase("mig.db", 1).apply {
            execSQL("INSERT INTO sessions (id, characterId, startedAt, lastActivityAt, notionPageId, title, deletedLocally, notionDatabaseId, branchedFromSessionId, branchedFromMessageId) VALUES (1, 1, 100, 100, NULL, 't1', 0, NULL, NULL, NULL)")
            execSQL("INSERT INTO sessions (id, characterId, startedAt, lastActivityAt, notionPageId, title, deletedLocally, notionDatabaseId, branchedFromSessionId, branchedFromMessageId) VALUES (2, 1, 100, 100, NULL, 't2', 0, NULL, NULL, NULL)")
            // ids deliberately out of createdAt order, plus a createdAt tie broken by id.
            execSQL("INSERT INTO messages (id, sessionId, role, text, emotion, createdAt, llmLabel) VALUES (10, 1, 'user', 'c', NULL, 300, NULL)")
            execSQL("INSERT INTO messages (id, sessionId, role, text, emotion, createdAt, llmLabel) VALUES (11, 1, 'user', 'a', NULL, 100, NULL)")
            execSQL("INSERT INTO messages (id, sessionId, role, text, emotion, createdAt, llmLabel) VALUES (12, 1, 'user', 'b2', NULL, 200, NULL)")
            execSQL("INSERT INTO messages (id, sessionId, role, text, emotion, createdAt, llmLabel) VALUES (9, 1, 'user', 'b1', NULL, 200, NULL)")
            execSQL("INSERT INTO messages (id, sessionId, role, text, emotion, createdAt, llmLabel) VALUES (13, 2, 'user', 'x', NULL, 50, NULL)")
            close()
        }
        val migrated = helper.runMigrationsAndValidate("mig.db", 2, true, MIGRATION_1_2)
        val ids = mutableListOf<String>()
        migrated.query("SELECT syncId FROM sessions").use { while (it.moveToNext()) ids += it.getString(0) }
        assertEquals(2, ids.size)
        assertTrue(ids.all { it.length == 36 })
        assertEquals(2, ids.toSet().size)
        val order = mutableListOf<Pair<String, Int>>()
        migrated.query("SELECT text, seq FROM messages WHERE sessionId = 1 ORDER BY seq").use { while (it.moveToNext()) order += it.getString(0) to it.getInt(1) }
        assertEquals(listOf("a" to 0, "b1" to 1, "b2" to 2, "c" to 3), order)
        migrated.query("SELECT seq FROM messages WHERE sessionId = 2").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
    }

    @Test
    fun dirtySessionIds_excludesDeletedFailedAndWritten() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val d = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build().also { db = it }
        val chat = d.chatDao()
        val backup = d.backupStateDao()
        suspend fun session(startedAt: Long, deleted: Boolean = false): Long {
            val id = chat.insertSession(SessionEntity(characterId = 1, startedAt = startedAt, lastActivityAt = startedAt, notionPageId = null, title = "", deletedLocally = deleted))
            chat.appendAndTouch(MessageEntity(sessionId = id, role = "user", text = "x", emotion = null, createdAt = startedAt))
            chat.appendAndTouch(MessageEntity(sessionId = id, role = "user", text = "y", emotion = null, createdAt = startedAt + 1))
            return id
        }
        val fresh = session(1000)
        val noState = session(1000)
        val partial = session(1000)
        val written = session(1000)
        val failed = session(1000)
        val old = session(10)
        val gone = session(1000)
        chat.markDeleted(gone)
        // appendAndTouch ignores deleted sessions, so the deleted one is checked via a flag set afterwards.
        backup.upsert(BackupStateEntity(fresh, null, null))
        backup.upsert(BackupStateEntity(partial, "p", "d", writtenSeq = 0))
        backup.upsert(BackupStateEntity(written, "p", "d", writtenSeq = 1))
        backup.upsert(BackupStateEntity(failed, "p", "d", status = BackupStatus.FAILED))
        assertEquals(listOf(fresh, noState, partial), backup.dirtySessionIds(500, "d"))
        assertEquals(1, backup.retryFailed())
        assertEquals(listOf(fresh, noState, partial, failed), backup.dirtySessionIds(500, "d"))
        assertTrue(old !in backup.dirtySessionIds(500, "d"))
    }

    @Test
    fun counts_excludeSoftDeletedSessions() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val d = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build().also { db = it }
        val chat = d.chatDao()
        val backup = d.backupStateDao()
        suspend fun session(): Long {
            val id = chat.insertSession(SessionEntity(characterId = 1, startedAt = 1000, lastActivityAt = 1000, notionPageId = null, title = ""))
            chat.appendAndTouch(MessageEntity(sessionId = id, role = "user", text = "x", emotion = null, createdAt = 1000))
            return id
        }
        val live = session()
        val liveFailed = session()
        val goneFailed = session()
        val gonePending = session()
        backup.upsert(BackupStateEntity(liveFailed, "p", "d", status = BackupStatus.FAILED))
        backup.upsert(BackupStateEntity(goneFailed, "p", "d", status = BackupStatus.FAILED))
        chat.markDeleted(goneFailed)
        chat.markDeleted(gonePending)
        assertEquals(1, backup.observeFailedCount().first())
        assertEquals(1, backup.observePendingCount(0, "d").first())
        assertTrue(live in backup.dirtySessionIds(0, "d"))
    }

    @Test
    fun dirty_keepsSessionsWithAPage_andCopiesThoseInAnotherDatabase() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val d = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build().also { db = it }
        val chat = d.chatDao()
        val backup = d.backupStateDao()
        suspend fun session(startedAt: Long, messages: Int = 2): Long {
            val id = chat.insertSession(SessionEntity(characterId = 1, startedAt = startedAt, lastActivityAt = startedAt, notionPageId = null, title = ""))
            repeat(messages) { chat.appendAndTouch(MessageEntity(sessionId = id, role = "user", text = "x$it", emotion = null, createdAt = startedAt + it)) }
            return id
        }
        val oldBehind = session(10) // has a page, older than notBefore, new message after the page (scenario A)
        val oldSynced = session(10) // has a page in "d", fully synced
        val oldNoPage = session(10)
        val newSynced = session(1000)
        val failedOther = session(1000)
        val goneOther = session(1000)
        val empty = session(1000, messages = 0)
        backup.upsert(BackupStateEntity(oldBehind, "p1", "d", writtenSeq = 0))
        backup.upsert(BackupStateEntity(oldSynced, "p2", "d", writtenSeq = 1))
        backup.upsert(BackupStateEntity(newSynced, "p3", "d", writtenSeq = 1))
        backup.upsert(BackupStateEntity(failedOther, "p4", "d", writtenSeq = 1, status = BackupStatus.FAILED))
        backup.upsert(BackupStateEntity(goneOther, "p5", "d", writtenSeq = 1))
        backup.upsert(BackupStateEntity(empty, "p6", "d"))
        chat.markDeleted(goneOther)

        assertEquals(listOf(oldBehind), backup.dirtySessionIds(500, "d"))
        assertEquals(1, backup.observePendingCount(500, "d").first())
        // the backup database changed (scenario B): every session with a page elsewhere needs a full copy
        assertEquals(listOf(oldBehind, oldSynced, newSynced), backup.dirtySessionIds(500, "e"))
        assertEquals(3, backup.observePendingCount(500, "e").first())
        assertTrue(oldNoPage !in backup.dirtySessionIds(500, "e"))
        // no backup database configured: the switch reason does not apply
        assertEquals(listOf(oldBehind), backup.dirtySessionIds(500, ""))
    }

    @Test
    fun migration2to3_keepsBackupStateAndAddsPullColumns() {
        helper.createDatabase("mig3.db", 2).apply {
            execSQL("INSERT INTO backup_state (sessionId, pageId, databaseId, writtenSeq, attempts, status, lastError) VALUES (7, 'p', 'd', 4, 1, 'PENDING', NULL)")
            close()
        }
        val migrated = helper.runMigrationsAndValidate("mig3.db", 3, true, MIGRATION_2_3)
        migrated.query("SELECT pageId, writtenSeq, knownUpdated, rejectedUpdated, knownCount FROM backup_state WHERE sessionId = 7").use {
            assertTrue(it.moveToFirst())
            assertEquals("p", it.getString(0))
            assertEquals(4, it.getInt(1))
            assertEquals(0L, it.getLong(2))
            assertEquals(-1L, it.getLong(3))
            assertEquals(0, it.getInt(4))
        }
    }

    @Test
    fun pageOwners_reportsPagesAndDeletedFlag_andSkipsRowsWithoutPage() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val d = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build().also { db = it }
        val chat = d.chatDao()
        val backup = d.backupStateDao()
        var at = 100L
        suspend fun session() = chat.insertSession(SessionEntity(characterId = 1, startedAt = 1, lastActivityAt = at++, notionPageId = null, title = ""))
        val live = session()
        val gone = session()
        val noPage = session()
        backup.upsert(BackupStateEntity(live, "p1", "d1"))
        backup.upsert(BackupStateEntity(gone, "p2", null))
        backup.upsert(BackupStateEntity(noPage, null, null))
        chat.markDeleted(gone)
        assertEquals(
            listOf(PageOwner(live, "p1", "d1", false, 100), PageOwner(gone, "p2", null, true, 101)),
            backup.pageOwners().sortedBy { it.sessionId },
        )
        assertEquals(0L, backup.get(live)!!.knownUpdated)
        assertEquals(-1L, backup.get(live)!!.rejectedUpdated)
        assertEquals(0, backup.get(live)!!.knownCount)
    }
}
