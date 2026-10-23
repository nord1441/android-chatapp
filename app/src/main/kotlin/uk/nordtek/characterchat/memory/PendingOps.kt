package uk.nordtek.characterchat.memory

import kotlinx.serialization.Serializable

enum class PendingKind { CREATE_PAGE, APPEND }

enum class PendingStatus { PENDING, DONE, FAILED }

/**
 * CREATE_PAGE creates an EMPTY page; the turn's summary is always a separate APPEND queued right after it,
 * so every summary (first or later) takes the same path. Times are epoch millis.
 */
@Serializable
data class CreatePagePayload(
    val databaseId: String,
    val title: String,
    val characterName: String,
    val llmLabel: String,
    val startedAt: Long,
)

/** The target page id is resolved from the session row when the op runs (it may not exist yet when queued). */
@Serializable
data class AppendPayload(val summaryText: String, val at: Long)
