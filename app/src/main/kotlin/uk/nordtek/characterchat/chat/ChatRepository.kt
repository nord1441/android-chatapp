package uk.nordtek.characterchat.chat

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.data.AttachmentEntity
import uk.nordtek.characterchat.data.BackupStateEntity
import uk.nordtek.characterchat.data.ChatDao
import uk.nordtek.characterchat.data.MessageWithAttachments
import uk.nordtek.characterchat.data.MessageEntity
import uk.nordtek.characterchat.data.SessionEntity
import uk.nordtek.characterchat.llm.LlmImage
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.memory.NotionIds
import java.time.Instant
import java.util.Base64

data class SessionRow(
    val id: Long,
    val characterId: Long,
    val startedAt: Instant,
    val lastActivityAt: Instant,
    val notionPageId: String?,
    val title: String,
    val syncId: String,
    val restoredFromSyncId: String? = null,
    val branchedFromSessionId: Long? = null,
)

/** One message of a conversation restored from a backup (text only; [createdAt] is the original time). */
data class RestoredMessage(val role: String, val text: String, val emotion: Emotion?, val createdAt: Instant, val llmLabel: String?)

data class AttachmentRow(val id: Long, val path: String, val mimeType: String, val width: Int, val height: Int)

data class NewAttachment(val path: String, val mimeType: String, val width: Int, val height: Int)

data class MessageRow(
    val id: Long,
    val sessionId: Long,
    val role: String, // "user" | "assistant"
    val text: String,
    val emotion: String?,
    val createdAt: Instant,
    val seq: Int,
    /** "PROVIDER:model" that produced this assistant reply; null for user messages and rows written before it existed. */
    val llmLabel: String? = null,
    val attachments: List<AttachmentRow> = emptyList(),
)

/**
 * Persists chat sessions and messages. Only user/assistant texts are stored; tool-call turns are NOT persisted, so
 * after a resume [toHistory] holds final texts only (valid for every provider).
 */
class ChatRepository(private val dao: ChatDao, private val files: AttachmentFiles) {
    suspend fun startSession(characterId: Long, now: Instant): SessionRow {
        val e = SessionEntity(
            characterId = characterId, startedAt = now.toEpochMilli(), lastActivityAt = now.toEpochMilli(),
            notionPageId = null, title = "",
        )
        return e.copy(id = dao.insertSession(e)).toRow()
    }

    /** Appends a message and bumps the session's lastActivityAt. Ignored for unknown or locally deleted sessions. */
    suspend fun append(sessionId: Long, role: String, text: String, emotion: Emotion?, now: Instant, llmLabel: String? = null,
        attachments: List<NewAttachment> = emptyList(),
    ) {
        require(role == "user" || role == "assistant") { "role must be user|assistant: $role" }
        dao.appendWithAttachments(
            MessageEntity(
                sessionId = sessionId, role = role, text = text, emotion = emotion?.tag, createdAt = now.toEpochMilli(),
                llmLabel = llmLabel,
            ),
            attachments.mapIndexed { i, a -> AttachmentEntity(messageId = 0, ordinal = i, path = a.path, mimeType = a.mimeType, width = a.width, height = a.height) },
        )
    }

    /**
     * Stores the page id (and the database it lives in, null = unknown/legacy) in canonical dashless lowercase form;
     * [IllegalArgumentException] if either is not a Notion id.
     */
    suspend fun setNotionPage(sessionId: Long, pageId: String, databaseId: String? = null) {
        val id = requireNotNull(NotionIds.normalize(pageId)) { "Not a Notion page id" }
        val db = databaseId?.let { requireNotNull(NotionIds.normalize(it)) { "Not a Notion database id" } }
        dao.setNotionPage(sessionId, id, db)
    }

    /** True when a session (deleted ones included) created [pageId] in [databaseId]; legacy rows without a database never match. */
    suspend fun hasNotionPageIn(pageId: String, databaseId: String): Boolean {
        val p = NotionIds.normalize(pageId) ?: return false
        val d = NotionIds.normalize(databaseId) ?: return false
        return dao.hasNotionPageIn(p, d)
    }

    /** The database recorded for [pageId], or null when unknown / legacy. */
    suspend fun notionDatabaseOf(pageId: String): String? = NotionIds.normalize(pageId)?.let { dao.notionDatabaseOf(it) }

    /** The session row, including locally deleted ones (their notionPageId is still needed by pending ops). */
    suspend fun get(sessionId: Long): SessionRow? = dao.getSession(sessionId)?.toRow()

    /** The session row only while it is not locally deleted (null for unknown or deleted sessions). */
    suspend fun liveSession(sessionId: Long): SessionRow? = dao.getLiveSession(sessionId)?.toRow()

    /** True when any session (locally deleted or not) owns [pageId]; false for non-ids. */
    suspend fun hasNotionPage(pageId: String): Boolean =
        NotionIds.normalize(pageId)?.let { dao.hasNotionPage(it) } ?: false

    suspend fun setTitle(sessionId: Long, title: String) = dao.setTitle(sessionId, title)

    /** Most recently active first; locally deleted sessions are hidden. */
    fun observeSessions(): Flow<List<SessionRow>> = dao.observeSessions().map { l -> l.map { it.toRow() } }

    /** All messages of the session in seq order (empty for an unknown session). */
    suspend fun messagesOf(sessionId: Long): List<MessageRow> =
        dao.getMessages(sessionId).sortedBy { it.message.seq }.map { it.toRow() }

    /** True when a session carries [syncId] as its own or its restored-from id (deleted ones included). */
    suspend fun hasSyncId(syncId: String): Boolean = dao.hasSyncId(syncId)

    /** Chronological (createdAt, then id). */
    fun observeMessages(sessionId: Long): Flow<List<MessageRow>> =
        dao.observeMessages(sessionId).map { l -> l.map { it.toRow() } }

    /** Sets lastActivityAt = [now]. Throws [IllegalArgumentException] for unknown or locally deleted sessions. */
    suspend fun resume(sessionId: Long, now: Instant): SessionRow =
        requireNotNull(dao.resume(sessionId, now.toEpochMilli())) { "No resumable session $sessionId" }.toRow()

    /**
     * Soft delete: flags the session and removes its messages; the row (and its notionPageId) is kept so pending
     * Notion operations can still resolve it.
     */
    suspend fun deleteLocal(sessionId: Long) {
        val paths = dao.attachmentPaths(sessionId)
        dao.softDelete(sessionId)
        paths.forEach { runCatching { files.delete(it) } }
    }

    /**
     * Starts a new session holding the messages of [sourceSessionId] before [atMessageId] (a user message of that
     * session), with the same character and title. Photos are copied to NEW files, so deleting either conversation
     * never removes the other's photos (a user message whose photos all failed to copy keeps a "[写真N枚]" text
     * instead). [IllegalArgumentException] for an unknown/deleted source or a message that is
     * not a user message of it.
     */
    suspend fun branch(sourceSessionId: Long, atMessageId: Long, now: Instant): SessionRow {
        val source = requireNotNull(dao.getLiveSession(sourceSessionId)) { "No such session $sourceSessionId" }
        val msgs = dao.getMessages(sourceSessionId)
        val idx = msgs.indexOfFirst { it.message.id == atMessageId }
        require(idx >= 0 && msgs[idx].message.role == "user") { "Not a user message of the session: $atMessageId" }
        val copied = mutableListOf<String>()
        var inserted = false
        try {
            val rows = msgs.take(idx).map { m ->
                val atts = m.attachments.sortedBy { it.ordinal }.mapNotNull { a ->
                    // A photo whose file is gone is dropped (like loadImages), the rest of the turn is kept.
                    val name = runCatching { files.copy(a.path) }.getOrNull() ?: return@mapNotNull null
                    copied += name
                    a.copy(path = name)
                }.mapIndexed { i, a -> a.copy(ordinal = i) }
                // Every photo lost: keep a placeholder so the turn never becomes an empty user message.
                val msg = if (m.attachments.isNotEmpty() && atts.isEmpty()) {
                    m.message.copy(text = PhotoText.placeholder(m.attachments.size, m.message.text))
                } else m.message
                msg to atts
            }
            val e = SessionEntity(
                characterId = source.characterId, startedAt = now.toEpochMilli(), lastActivityAt = now.toEpochMilli(),
                notionPageId = null, title = source.title,
                branchedFromSessionId = sourceSessionId, branchedFromMessageId = atMessageId,
            )
            // Not cancellable: once the rows are committed their files must stay, even if the caller is cancelled.
            val id = withContext(NonCancellable) { dao.insertBranch(e, rows).also { inserted = true } }
            return e.copy(id = id).toRow()
        } catch (t: Throwable) {
            if (!inserted) copied.forEach { runCatching { files.delete(it) } }
            throw t
        }
    }

    /**
     * Stores a conversation restored from a backup as a NEW session (new syncId, [restoredFromSyncId] = the backup's),
     * started and last active at [now], with [messages] numbered from seq 0 in the given order; all or nothing.
     * Never touches an existing session, and creates no backup_state row (the next sync backs it up in full).
     */
    suspend fun importRestored(characterId: Long, title: String, restoredFromSyncId: String, now: Instant, messages: List<RestoredMessage>): SessionRow {
        require(messages.all { it.role == "user" || it.role == "assistant" }) { "role must be user|assistant" }
        val e = SessionEntity(
            characterId = characterId, startedAt = now.toEpochMilli(), lastActivityAt = now.toEpochMilli(),
            notionPageId = null, title = title, restoredFromSyncId = restoredFromSyncId,
        )
        val rows = messages.map {
            MessageEntity(sessionId = 0, role = it.role, text = it.text, emotion = it.emotion?.tag, createdAt = it.createdAt.toEpochMilli(), llmLabel = it.llmLabel)
        }
        val id = withContext(NonCancellable) { dao.insertRestored(e, rows) }
        return e.copy(id = id).toRow()
    }

    /** The live (not deleted) session carrying [syncId] as its own id; a restored copy's [SessionRow.restoredFromSyncId] does not count. */
    suspend fun liveSessionBySyncId(syncId: String): SessionRow? = dao.getLiveSessionBySyncId(syncId)?.toRow()

    /**
     * Takes a conversation over from its backup page under the SAME [syncId] (unlike [importRestored]), with
     * [messages] numbered from seq 0, and records the page in backup_state with writtenSeq = the last seq so that
     * nothing is written back. One transaction; photos are never attached. [IllegalArgumentException] for a role
     * other than user / assistant (nothing is stored). Null, storing nothing, when a session with [syncId] exists
     * already (deleted ones and older restored copies included): two imports of the same conversation cannot both win.
     */
    suspend fun importSynced(
        characterId: Long, title: String, syncId: String, startedAt: Instant, messages: List<RestoredMessage>,
        pageId: String, databaseId: String, knownUpdated: Long,
    ): SessionRow? {
        require(messages.all { it.role == "user" || it.role == "assistant" }) { "role must be user|assistant" }
        val last = messages.maxOfOrNull { it.createdAt } ?: startedAt
        val e = SessionEntity(
            characterId = characterId, startedAt = startedAt.toEpochMilli(), lastActivityAt = last.toEpochMilli(),
            notionPageId = null, title = title, syncId = syncId,
        )
        val state = BackupStateEntity(sessionId = 0, pageId = pageId, databaseId = databaseId, writtenSeq = messages.size - 1, knownUpdated = knownUpdated)
        val id = withContext(NonCancellable) { dao.insertSynced(e, messages.map { it.toEntity() }, state) } ?: return null
        return e.copy(id = id).toRow()
    }

    /**
     * Appends [messages] (the page is ahead) after the [expectedCount] messages the caller saw, and moves writtenSeq
     * with them. False, changing nothing, when the session is gone or its message count is no longer [expectedCount].
     */
    suspend fun appendPulled(sessionId: Long, expectedCount: Int, messages: List<RestoredMessage>, knownUpdated: Long): Boolean {
        require(messages.all { it.role == "user" || it.role == "assistant" }) { "role must be user|assistant" }
        return withContext(NonCancellable) { dao.appendPulled(sessionId, expectedCount, messages.map { it.toEntity() }, knownUpdated) }
    }

    /**
     * A device that wrote second finds the page already holds other messages from [divergeAt] on. This device's whole
     * history becomes a new branch session (photos copied to new files, new syncId, no page yet: the next sync writes
     * it in full), and the original session follows the page: its messages from [divergeAt] are replaced by [pageTail]
     * (page messages from seq [divergeAt], contiguous). This is the ONLY place where history is not append-only.
     * Null, changing nothing, when the session is gone or no longer holds exactly [expectedCount] messages.
     */
    suspend fun divergeToBranch(
        sessionId: Long, divergeAt: Int, expectedCount: Int, pageTail: List<RestoredMessage>, knownUpdated: Long, now: Instant,
    ): SessionRow? {
        require(pageTail.all { it.role == "user" || it.role == "assistant" }) { "role must be user|assistant" }
        val source = dao.getLiveSession(sessionId) ?: return null
        val msgs = dao.getMessages(sessionId).sortedBy { it.message.seq }
        if (msgs.size != expectedCount || divergeAt !in 0..msgs.size) return null
        val tailPaths = msgs.filter { it.message.seq >= divergeAt }.flatMap { it.attachments }.map { it.path }
        val copied = mutableListOf<String>()
        var committed = false
        try {
            val rows = msgs.map { m ->
                val atts = m.attachments.sortedBy { it.ordinal }.mapNotNull { a ->
                    val name = runCatching { files.copy(a.path) }.getOrNull() ?: return@mapNotNull null
                    copied += name
                    a.copy(path = name)
                }.mapIndexed { i, a -> a.copy(ordinal = i) }
                val msg = if (m.attachments.isNotEmpty() && atts.isEmpty()) {
                    m.message.copy(text = PhotoText.placeholder(m.attachments.size, m.message.text))
                } else m.message
                msg to atts
            }
            val branch = SessionEntity(
                characterId = source.characterId, startedAt = now.toEpochMilli(), lastActivityAt = now.toEpochMilli(),
                notionPageId = null, title = source.title, branchedFromSessionId = sessionId,
            )
            val id = withContext(NonCancellable) {
                dao.diverge(sessionId, divergeAt, expectedCount, branch, rows, pageTail.map { it.toEntity() }, knownUpdated)
                    ?.also { committed = true }
            } ?: return null
            // the removed tail's own photo files go only now that the rows are gone; the branch holds copies
            withContext(NonCancellable) { tailPaths.forEach { runCatching { files.delete(it) } } }
            return branch.copy(id = id).toRow()
        } finally {
            if (!committed) copied.forEach { runCatching { files.delete(it) } }
        }
    }

    /** Duplicates the photos of [messageId] into new files for an edit draft; empty when there are none or files are gone. */
    suspend fun copyAttachmentsForDraft(messageId: Long): List<NewAttachment> {
        val atts = dao.attachmentsOfMessage(messageId).sortedBy { it.ordinal }
        val out = mutableListOf<NewAttachment>()
        for (a in atts) {
            val name = runCatching { files.copy(a.path) }.getOrNull() ?: continue
            out += NewAttachment(name, a.mimeType, a.width, a.height)
        }
        return out
    }

    /** Deletes files in the attachments directory that no message references and that are older than [olderThan]. */
    suspend fun sweepOrphanAttachments(olderThan: Instant) {
        val referenced = dao.allAttachmentPaths().toSet()
        for (name in files.list()) {
            if (name in referenced) continue
            if (files.lastModified(name) >= olderThan.toEpochMilli()) continue
            runCatching { files.delete(name) }
        }
    }

    /** Base64 images for [attachments]; missing or unreadable files are skipped. */
    suspend fun loadImages(attachments: List<NewAttachment>): List<LlmImage> = attachments.mapNotNull { a ->
        val bytes = runCatching { files.read(a.path) }.getOrNull() ?: return@mapNotNull null
        LlmImage(a.mimeType, Base64.getEncoder().encodeToString(bytes))
    }

    /**
     * Real images are sent only when [imagesAllowed] and only for the last [recentImageTurns] user turns of the
     * history; every other photo (and any photo whose file is gone) becomes a "[写真N枚]" text placeholder.
     */
    suspend fun toHistory(sessionId: Long, imagesAllowed: Boolean, recentImageTurns: Int = 2): List<LlmMessage> =
        dao.getMessages(sessionId).toHistory(imagesAllowed, recentImageTurns)

    /** The trailing user messages of a session that no reply answers yet. */
    data class PendingTurn(val history: List<LlmMessage>, val texts: List<String>, val photos: List<NewAttachment>)

    /**
     * Splits a session into the history before its trailing user messages (the ones not answered yet) and those
     * messages' texts and photos, oldest first. Used to carry on a delayed reply after the app was restarted.
     */
    suspend fun historyAndPending(sessionId: Long, imagesAllowed: Boolean, recentImageTurns: Int = 2): PendingTurn {
        val msgs = dao.getMessages(sessionId)
        val pending = msgs.takeLastWhile { it.message.role == "user" }
        return PendingTurn(
            history = msgs.dropLast(pending.size).toHistory(imagesAllowed, recentImageTurns),
            texts = pending.map { it.message.text },
            photos = pending.flatMap { m -> m.attachments.sortedBy { it.ordinal }.map { NewAttachment(it.path, it.mimeType, it.width, it.height) } },
        )
    }

    private suspend fun List<MessageWithAttachments>.toHistory(imagesAllowed: Boolean, recentImageTurns: Int): List<LlmMessage> {
        val userIds = filter { it.message.role == "user" }.map { it.message.id }
        val recent = if (imagesAllowed) userIds.takeLast(recentImageTurns.coerceAtLeast(0)).toSet() else emptySet()
        val out = ArrayList<LlmMessage>()
        for (m in this) {
            val e = m.message
            when (e.role) {
                "user" -> {
                    val atts = m.attachments.sortedBy { it.ordinal }
                    val news = atts.map { NewAttachment(it.path, it.mimeType, it.width, it.height) }
                    val images = if (e.id in recent) loadImages(news) else emptyList()
                    val user = if (atts.isNotEmpty() && images.isEmpty()) LlmMessage.User(PhotoText.placeholder(atts.size, e.text))
                    else LlmMessage.User(e.text, images)
                    // Messages sent while a reply was pending sit next to each other: not every provider accepts two user messages in a row.
                    val last = out.lastOrNull()
                    if (last is LlmMessage.User) out[out.lastIndex] = LlmMessage.User(last.text + "\n" + user.text, last.images + user.images)
                    else out += user
                }
                // The stored text is untagged (UI/DB); the LLM history shows the tag so the model keeps using it.
                "assistant" -> out += LlmMessage.Assistant(e.emotion?.let { t -> "[emotion:$t]" }.orEmpty() + e.text, emptyList())
            }
        }
        return out
    }
}

private fun RestoredMessage.toEntity() =
    MessageEntity(sessionId = 0, role = role, text = text, emotion = emotion?.tag, createdAt = createdAt.toEpochMilli(), llmLabel = llmLabel)

private fun SessionEntity.toRow() = SessionRow(
    id, characterId, Instant.ofEpochMilli(startedAt), Instant.ofEpochMilli(lastActivityAt), notionPageId, title, syncId, restoredFromSyncId, branchedFromSessionId,
)

private fun MessageWithAttachments.toRow() = MessageRow(
    message.id, message.sessionId, message.role, message.text, message.emotion, Instant.ofEpochMilli(message.createdAt), message.seq,
    message.llmLabel,
    attachments.sortedBy { it.ordinal }.map { AttachmentRow(it.id, it.path, it.mimeType, it.width, it.height) },
)
