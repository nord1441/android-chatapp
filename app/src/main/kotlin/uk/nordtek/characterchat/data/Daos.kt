package uk.nordtek.characterchat.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Embedded
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.mcp.McpServerRepository
import uk.nordtek.characterchat.memory.PendingKind
import uk.nordtek.characterchat.memory.PendingStatus

data class MessageWithAttachments(
    @Embedded val message: MessageEntity,
    @Relation(parentColumn = "id", entityColumn = "messageId") val attachments: List<AttachmentEntity>,
)

@Dao
interface CharacterDao {
    @Query("SELECT * FROM characters ORDER BY id")
    fun observeAll(): Flow<List<CharacterEntity>>

    @Query("SELECT * FROM characters WHERE id = :id")
    suspend fun get(id: Long): CharacterEntity?

    @Query("SELECT * FROM characters")
    suspend fun all(): List<CharacterEntity>

    @Upsert
    suspend fun upsert(entity: CharacterEntity): Long

    @Query("DELETE FROM characters WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface ChatDao {
    @Insert
    suspend fun insertSession(s: SessionEntity): Long

    @Insert
    suspend fun insertMessage(m: MessageEntity): Long

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun getSession(id: Long): SessionEntity?

    @Query("SELECT * FROM sessions WHERE deletedLocally = 0 ORDER BY lastActivityAt DESC, id DESC")
    fun observeSessions(): Flow<List<SessionEntity>>

    @Insert
    suspend fun insertAttachments(a: List<AttachmentEntity>)

    @Transaction
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt, id")
    fun observeMessages(sessionId: Long): Flow<List<MessageWithAttachments>>

    @Transaction
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY createdAt, id")
    suspend fun getMessages(sessionId: Long): List<MessageWithAttachments>

    @Query("SELECT a.path FROM attachments a JOIN messages m ON a.messageId = m.id WHERE m.sessionId = :sessionId")
    suspend fun attachmentPaths(sessionId: Long): List<String>

    @Query("SELECT * FROM attachments WHERE messageId = :messageId ORDER BY ordinal")
    suspend fun attachmentsOfMessage(messageId: Long): List<AttachmentEntity>

    @Query("SELECT path FROM attachments")
    suspend fun allAttachmentPaths(): List<String>

    /** Returns rows touched (0 when unknown or deleted). */
    @Query("SELECT EXISTS(SELECT 1 FROM sessions WHERE syncId = :syncId OR restoredFromSyncId = :syncId)")
    suspend fun hasSyncId(syncId: String): Boolean

    @Query("SELECT COALESCE(MAX(seq), -1) + 1 FROM messages WHERE sessionId = :sessionId")
    suspend fun nextSeq(sessionId: Long): Int

    @Query("UPDATE sessions SET lastActivityAt = :at WHERE id = :id AND deletedLocally = 0")
    suspend fun touch(id: Long, at: Long): Int

    @Query("UPDATE sessions SET notionPageId = :pageId, notionDatabaseId = :databaseId WHERE id = :id")
    suspend fun setNotionPage(id: Long, pageId: String, databaseId: String?)

    /** Any session (locally deleted or not) that owns the page [pageId] (normalized 32-hex). */
    @Query("SELECT EXISTS(SELECT 1 FROM sessions WHERE notionPageId = :pageId)")
    suspend fun hasNotionPage(pageId: String): Boolean

    /** Any session (locally deleted or not) that owns [pageId] AND recorded it as created in [databaseId] (both 32-hex). */
    @Query("SELECT EXISTS(SELECT 1 FROM sessions WHERE notionPageId = :pageId AND notionDatabaseId = :databaseId)")
    suspend fun hasNotionPageIn(pageId: String, databaseId: String): Boolean

    /** The database recorded for [pageId] by any session (null when unknown or legacy). */
    @Query("SELECT notionDatabaseId FROM sessions WHERE notionPageId = :pageId AND notionDatabaseId IS NOT NULL LIMIT 1")
    suspend fun notionDatabaseOf(pageId: String): String?

    @Query("UPDATE sessions SET title = :title WHERE id = :id")
    suspend fun setTitle(id: Long, title: String)

    @Query("UPDATE sessions SET deletedLocally = 1 WHERE id = :id")
    suspend fun markDeleted(id: Long)

    @Query("DELETE FROM messages WHERE sessionId = :id")
    suspend fun deleteMessages(id: Long)

    @Query("SELECT * FROM sessions WHERE id = :id AND deletedLocally = 0")
    suspend fun getLiveSession(id: Long): SessionEntity?

    @Transaction
    suspend fun appendAndTouch(m: MessageEntity) {
        if (touch(m.sessionId, m.createdAt) == 0) return
        insertMessage(m.copy(seq = nextSeq(m.sessionId)))
    }

    /** Message and its attachments in one transaction; nothing is stored for an unknown/deleted session. */
    @Transaction
    suspend fun appendWithAttachments(m: MessageEntity, attachments: List<AttachmentEntity>) {
        if (touch(m.sessionId, m.createdAt) == 0) return
        val id = insertMessage(m.copy(seq = nextSeq(m.sessionId)))
        if (attachments.isNotEmpty()) insertAttachments(attachments.map { it.copy(messageId = id) })
    }

    /** The new branch session with its messages and their attachments, all or nothing. Returns the new session id. */
    @Transaction
    suspend fun insertBranch(session: SessionEntity, messages: List<Pair<MessageEntity, List<AttachmentEntity>>>): Long {
        val sid = insertSession(session)
        for ((i, pair) in messages.withIndex()) {
            val (m, atts) = pair
            val mid = insertMessage(m.copy(id = 0, sessionId = sid, seq = i))
            if (atts.isNotEmpty()) insertAttachments(atts.map { it.copy(id = 0, messageId = mid) })
        }
        return sid
    }

    /** A restored session with all its messages (seq 0.. in the given order), all or nothing. Returns the new session id. */
    @Transaction
    suspend fun insertRestored(session: SessionEntity, messages: List<MessageEntity>): Long {
        val sid = insertSession(session.copy(id = 0))
        for ((i, m) in messages.withIndex()) insertMessage(m.copy(id = 0, sessionId = sid, seq = i))
        return sid
    }

    @Query("SELECT * FROM sessions WHERE syncId = :syncId AND deletedLocally = 0 LIMIT 1")
    suspend fun getLiveSessionBySyncId(syncId: String): SessionEntity?

    @Upsert
    suspend fun upsertBackupState(e: BackupStateEntity)

    @Query("SELECT * FROM backup_state WHERE sessionId = :sessionId")
    suspend fun backupStateOf(sessionId: Long): BackupStateEntity?

    @Query("DELETE FROM messages WHERE sessionId = :id AND seq >= :fromSeq")
    suspend fun deleteMessagesFrom(id: Long, fromSeq: Int)

    /** lastActivityAt only moves forward. */
    @Query("UPDATE sessions SET lastActivityAt = MAX(lastActivityAt, :at) WHERE id = :id AND deletedLocally = 0")
    suspend fun bumpActivity(id: Long, at: Long)

    /** A session taken over from a backup page: its messages (seq 0..) and its backup_state, all or nothing; null when its syncId is already here. */
    @Transaction
    suspend fun insertSynced(session: SessionEntity, messages: List<MessageEntity>, state: BackupStateEntity): Long? {
        if (hasSyncId(session.syncId)) return null // another import (catch-up or manual restore) got there first; transactions are serialized
        val sid = insertSession(session.copy(id = 0))
        for ((i, m) in messages.withIndex()) insertMessage(m.copy(id = 0, sessionId = sid, seq = i))
        upsertBackupState(state.copy(sessionId = sid))
        return sid
    }

    /**
     * Appends messages pulled from the page, but only while the session still holds exactly [expectedCount] messages
     * (nothing was added meanwhile); writtenSeq follows, so they are never written back.
     */
    @Transaction
    suspend fun appendPulled(sessionId: Long, expectedCount: Int, messages: List<MessageEntity>, knownUpdated: Long): Boolean {
        if (getLiveSession(sessionId) == null) return false
        val st = backupStateOf(sessionId) ?: return false
        if (nextSeq(sessionId) != expectedCount) return false
        for ((i, m) in messages.withIndex()) insertMessage(m.copy(id = 0, sessionId = sessionId, seq = expectedCount + i))
        messages.maxOfOrNull { it.createdAt }?.let { bumpActivity(sessionId, it) }
        upsertBackupState(st.copy(writtenSeq = maxOf(st.writtenSeq, expectedCount + messages.size - 1), knownUpdated = knownUpdated))
        return true
    }

    /**
     * The only operation that rewrites history: [branch] (new session, no backup_state) takes the whole local history,
     * the original drops its messages from [divergeAt] on and takes [pageTail] instead. False (nothing changed) when
     * the session is gone or no longer holds exactly [expectedCount] messages.
     */
    @Transaction
    suspend fun diverge(
        sessionId: Long, divergeAt: Int, expectedCount: Int, branch: SessionEntity,
        branchMessages: List<Pair<MessageEntity, List<AttachmentEntity>>>, pageTail: List<MessageEntity>, knownUpdated: Long,
    ): Long? {
        if (getLiveSession(sessionId) == null) return null
        val st = backupStateOf(sessionId) ?: return null
        if (nextSeq(sessionId) != expectedCount) return null
        val branchId = insertBranch(branch, branchMessages)
        deleteMessagesFrom(sessionId, divergeAt)
        for ((i, m) in pageTail.withIndex()) insertMessage(m.copy(id = 0, sessionId = sessionId, seq = divergeAt + i))
        pageTail.maxOfOrNull { it.createdAt }?.let { bumpActivity(sessionId, it) }
        upsertBackupState(st.copy(writtenSeq = divergeAt + pageTail.size - 1, knownUpdated = knownUpdated))
        return branchId
    }

    @Transaction
    suspend fun softDelete(id: Long) {
        markDeleted(id)
        deleteMessages(id)
    }

    @Transaction
    suspend fun resume(id: Long, at: Long): SessionEntity? {
        if (touch(id, at) == 0) return null
        return getLiveSession(id)
    }
}

@Dao
interface McpServerDao {
    @Query("SELECT * FROM mcp_servers ORDER BY name, id")
    fun observeAll(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_servers WHERE id = :id")
    suspend fun get(id: String): McpServerEntity?

    @Upsert
    suspend fun upsert(entity: McpServerEntity)

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE mcp_servers SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE mcp_servers SET disabledToolsJson = :json WHERE id = :id")
    suspend fun setDisabledToolsJson(id: String, json: String)

    @Transaction
    suspend fun setToolEnabled(id: String, tool: String, enabled: Boolean) {
        val current = get(id) ?: return
        val set = McpServerRepository.decodeTools(current.disabledToolsJson)
        val next = if (enabled) set - tool else set + tool
        setDisabledToolsJson(id, McpServerRepository.encodeTools(next))
    }
}

@Dao
interface PendingOpDao {
    @Insert
    suspend fun insert(op: PendingOpEntity): Long

    @Query("SELECT COUNT(*) FROM pending_ops WHERE status = 'PENDING'")
    suspend fun countPending(): Int

    @Query("SELECT COUNT(*) FROM pending_ops WHERE status = 'PENDING'")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM pending_ops WHERE status = 'FAILED' ORDER BY id")
    fun observeFailed(): Flow<List<PendingOpEntity>>

    @Query("SELECT * FROM pending_ops WHERE status = 'PENDING' ORDER BY id")
    suspend fun listPending(): List<PendingOpEntity>

    @Query("SELECT * FROM pending_ops ORDER BY id")
    suspend fun listAll(): List<PendingOpEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM pending_ops WHERE sessionId = :sessionId AND kind = 'CREATE_PAGE' AND status = 'PENDING')")
    suspend fun hasPendingCreate(sessionId: Long): Boolean

    @Query("UPDATE pending_ops SET status = :status, attempts = :attempts, lastError = :lastError WHERE id = :id")
    suspend fun updateState(id: Long, status: PendingStatus, attempts: Int, lastError: String?)

    @Query("UPDATE pending_ops SET status = 'FAILED', lastError = :lastError WHERE sessionId = :sessionId AND status = 'PENDING' AND id > :afterId")
    suspend fun failLaterOps(sessionId: Long, afterId: Long, lastError: String)

    @Query("DELETE FROM pending_ops WHERE id = :id")
    suspend fun delete(id: Long)

    /** Only a session WITHOUT a page gets one: a duplicate CREATE can never move a session to a second page. */
    @Query(
        "UPDATE sessions SET notionPageId = :pageId, notionDatabaseId = :databaseId, title = :title " +
            "WHERE id = :sessionId AND notionPageId IS NULL",
    )
    suspend fun setSessionPage(sessionId: Long, pageId: String, databaseId: String?, title: String): Int

    @Query("SELECT notionPageId FROM sessions WHERE id = :sessionId")
    suspend fun sessionPageId(sessionId: Long): String?

    /**
     * Queues one turn atomically: [create] is inserted first only if the session still has no page and no
     * PENDING CREATE_PAGE (decided here, not by the caller, so a CREATE that failed meanwhile is replaced and
     * never duplicated); then [append]. Returns true when no PENDING op existed before.
     */
    @Transaction
    suspend fun enqueueTurn(create: PendingOpEntity?, append: PendingOpEntity): Boolean {
        val wasEmpty = countPending() == 0
        if (create != null && sessionPageId(append.sessionId) == null && !hasPendingCreate(append.sessionId)) insert(create)
        insert(append)
        return wasEmpty
    }

    /**
     * CREATE_PAGE succeeded: store the page id, the database it was created in ([databaseId], normalized) and the
     * title on the session (if it has no page yet) and drop the op, atomically.
     */
    @Transaction
    suspend fun completeCreatePage(opId: Long, sessionId: Long, pageId: String, title: String, databaseId: String? = null) {
        setSessionPage(sessionId, pageId, databaseId, title)
        delete(opId)
    }

    @Query("UPDATE pending_ops SET status = 'PENDING', attempts = 0, lastError = NULL WHERE status = 'FAILED'")
    suspend fun resetFailed(): Int

    /**
     * Re-queues every FAILED op (PENDING, attempts 0, no error); dependents of a failed CREATE_PAGE are FAILED too
     * and come back with it. A CREATE_PAGE that would now be redundant is deleted instead: when its session already
     * has a page, or when an older CREATE_PAGE of the session is kept (ops run in id order, so the oldest one runs
     * first and creates the page the later ops append to). This keeps a retry from creating a second Notion page.
     * Returns the number of FAILED ops that were re-queued or dropped.
     */
    @Transaction
    suspend fun retryFailed(): Int {
        val all = listAll()
        if (all.none { it.status == PendingStatus.FAILED }) return 0
        val keptCreate = HashSet<Long>()
        var touched = 0
        for (op in all) {
            if (op.kind != PendingKind.CREATE_PAGE) continue
            val redundant = sessionPageId(op.sessionId) != null || op.sessionId in keptCreate
            if (redundant) {
                if (op.status == PendingStatus.FAILED || op.sessionId in keptCreate) {
                    if (op.status == PendingStatus.FAILED) touched++
                    delete(op.id)
                }
            } else {
                keptCreate += op.sessionId
            }
        }
        return touched + resetFailed()
    }

    /** Marks [opId] FAILED; when [cascade] (a failed CREATE_PAGE) the session's later PENDING ops fail too. */
    @Transaction
    suspend fun fail(opId: Long, sessionId: Long, attempts: Int, lastError: String, cascade: Boolean, cascadeError: String) {
        updateState(opId, PendingStatus.FAILED, attempts, lastError)
        if (cascade) failLaterOps(sessionId, opId, cascadeError)
    }
}

/** FROM / WHERE shared by [BackupStateDao.dirtySessionIds] and [BackupStateDao.observePendingCount]. */
private const val BACKUP_MAX_SEQ = "(SELECT COALESCE(MAX(m.seq), -1) FROM messages m WHERE m.sessionId = s.id)"
private const val BACKUP_DIRTY =
    "FROM sessions s LEFT JOIN backup_state b ON b.sessionId = s.id " +
        "WHERE s.deletedLocally = 0 AND COALESCE(b.status, 'PENDING') <> 'FAILED' " +
        "AND (s.startedAt >= :notBefore OR b.pageId IS NOT NULL) " +
        "AND ($BACKUP_MAX_SEQ > COALESCE(b.writtenSeq, -1) " +
        "OR (:currentDb <> '' AND b.pageId IS NOT NULL AND COALESCE(b.databaseId, '') <> :currentDb AND $BACKUP_MAX_SEQ >= 0))"

@Dao
interface BackupStateDao {
    @Query("SELECT * FROM backup_state WHERE sessionId = :sessionId")
    suspend fun get(sessionId: Long): BackupStateEntity?

    @Upsert
    suspend fun upsert(e: BackupStateEntity)

    /**
     * Live, not FAILED sessions that need a pass, oldest id first: eligible when started at/after [notBefore] OR
     * already holding a page (re-enabling without past sessions must not orphan them), and dirty when they have
     * messages beyond writtenSeq OR (with messages) their page is in another database than [currentDb] (the
     * normalized current backup database; '' = none) so they need a full copy there.
     */
    @Query("SELECT s.id $BACKUP_DIRTY ORDER BY s.id")
    suspend fun dirtySessionIds(notBefore: Long, currentDb: String): List<Long>

    /** FAILED sessions that still exist locally (a soft-deleted session is no longer backed up, so it is not counted). */
    @Query("SELECT COUNT(*) FROM backup_state b JOIN sessions s ON s.id = b.sessionId WHERE s.deletedLocally = 0 AND b.status = 'FAILED'")
    fun observeFailedCount(): Flow<Int>

    /** How many sessions [dirtySessionIds] would return. */
    @Query("SELECT COUNT(*) $BACKUP_DIRTY")
    fun observePendingCount(notBefore: Long, currentDb: String): Flow<Int>

    @Query("UPDATE backup_state SET status = 'PENDING', attempts = 0 WHERE status = 'FAILED'")
    suspend fun retryFailed(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM sessions WHERE syncId = :syncId OR restoredFromSyncId = :syncId)")
    suspend fun hasSyncId(syncId: String): Boolean

    /** Every session that owns a backup page (deleted ones flagged), for matching the backup listing by page id. */
    @Query("SELECT b.sessionId AS sessionId, b.pageId AS pageId, b.databaseId AS databaseId, s.deletedLocally AS deleted, s.lastActivityAt AS lastActivityAt FROM backup_state b JOIN sessions s ON s.id = b.sessionId WHERE b.pageId IS NOT NULL")
    suspend fun pageOwners(): List<PageOwner>
}

data class PageOwner(val sessionId: Long, val pageId: String, val databaseId: String?, val deleted: Boolean, val lastActivityAt: Long)
