package uk.nordtek.characterchat.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.data.AttachmentEntity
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
)

data class AttachmentRow(val id: Long, val path: String, val mimeType: String, val width: Int, val height: Int)

data class NewAttachment(val path: String, val mimeType: String, val width: Int, val height: Int)

data class MessageRow(
    val id: Long,
    val sessionId: Long,
    val role: String, // "user" | "assistant"
    val text: String,
    val emotion: String?,
    val createdAt: Instant,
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
    suspend fun toHistory(sessionId: Long, imagesAllowed: Boolean, recentImageTurns: Int = 2): List<LlmMessage> {
        val msgs = dao.getMessages(sessionId)
        val userIds = msgs.filter { it.message.role == "user" }.map { it.message.id }
        val recent = if (imagesAllowed) userIds.takeLast(recentImageTurns.coerceAtLeast(0)).toSet() else emptySet()
        return msgs.mapNotNull { m ->
            val e = m.message
            when (e.role) {
                "user" -> {
                    val atts = m.attachments.sortedBy { it.ordinal }
                    val news = atts.map { NewAttachment(it.path, it.mimeType, it.width, it.height) }
                    val images = if (e.id in recent) loadImages(news) else emptyList()
                    if (atts.isNotEmpty() && images.isEmpty()) LlmMessage.User(PhotoText.placeholder(atts.size, e.text))
                    else LlmMessage.User(e.text, images)
                }
                // The stored text is untagged (UI/DB); the LLM history shows the tag so the model keeps using it.
                "assistant" -> LlmMessage.Assistant(e.emotion?.let { t -> "[emotion:$t]" }.orEmpty() + e.text, emptyList())
                else -> null
            }
        }
    }
}

private fun SessionEntity.toRow() = SessionRow(
    id, characterId, Instant.ofEpochMilli(startedAt), Instant.ofEpochMilli(lastActivityAt), notionPageId, title,
)

private fun MessageWithAttachments.toRow() = MessageRow(
    message.id, message.sessionId, message.role, message.text, message.emotion, Instant.ofEpochMilli(message.createdAt),
    message.llmLabel,
    attachments.sortedBy { it.ordinal }.map { AttachmentRow(it.id, it.path, it.mimeType, it.width, it.height) },
)
