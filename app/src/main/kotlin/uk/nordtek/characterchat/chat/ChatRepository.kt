package uk.nordtek.characterchat.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.data.ChatDao
import uk.nordtek.characterchat.data.MessageEntity
import uk.nordtek.characterchat.data.SessionEntity
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.memory.NotionIds
import java.time.Instant

data class SessionRow(
    val id: Long,
    val characterId: Long,
    val startedAt: Instant,
    val lastActivityAt: Instant,
    val notionPageId: String?,
    val title: String,
)

data class MessageRow(
    val id: Long,
    val sessionId: Long,
    val role: String, // "user" | "assistant"
    val text: String,
    val emotion: String?,
    val createdAt: Instant,
    /** "PROVIDER:model" that produced this assistant reply; null for user messages and rows written before it existed. */
    val llmLabel: String? = null,
)

/**
 * Persists chat sessions and messages. Only user/assistant texts are stored; tool-call turns are NOT persisted, so
 * after a resume [toHistory] holds final texts only (valid for every provider).
 */
class ChatRepository(private val dao: ChatDao) {
    suspend fun startSession(characterId: Long, now: Instant): SessionRow {
        val e = SessionEntity(
            characterId = characterId, startedAt = now.toEpochMilli(), lastActivityAt = now.toEpochMilli(),
            notionPageId = null, title = "",
        )
        return e.copy(id = dao.insertSession(e)).toRow()
    }

    /** Appends a message and bumps the session's lastActivityAt. Ignored for unknown or locally deleted sessions. */
    suspend fun append(sessionId: Long, role: String, text: String, emotion: Emotion?, now: Instant, llmLabel: String? = null) {
        require(role == "user" || role == "assistant") { "role must be user|assistant: $role" }
        dao.appendAndTouch(MessageEntity(
            sessionId = sessionId, role = role, text = text, emotion = emotion?.tag, createdAt = now.toEpochMilli(),
            llmLabel = llmLabel,
        ))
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
    suspend fun deleteLocal(sessionId: Long) = dao.softDelete(sessionId)

    suspend fun toHistory(sessionId: Long): List<LlmMessage> = dao.getMessages(sessionId).mapNotNull {
        when (it.role) {
            "user" -> LlmMessage.User(it.text)
            // The stored text is untagged (UI/DB); the LLM history shows the tag so the model keeps using it.
            "assistant" -> LlmMessage.Assistant(it.emotion?.let { e -> "[emotion:$e]" }.orEmpty() + it.text, emptyList())
            else -> null
        }
    }
}

private fun SessionEntity.toRow() = SessionRow(
    id, characterId, Instant.ofEpochMilli(startedAt), Instant.ofEpochMilli(lastActivityAt), notionPageId, title,
)

private fun MessageEntity.toRow() = MessageRow(id, sessionId, role, text, emotion, Instant.ofEpochMilli(createdAt), llmLabel)
