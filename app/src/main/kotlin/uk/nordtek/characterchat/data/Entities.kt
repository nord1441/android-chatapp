package uk.nordtek.characterchat.data

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import uk.nordtek.characterchat.memory.PendingKind
import uk.nordtek.characterchat.memory.PendingStatus

@Entity(tableName = "characters")
data class CharacterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val displayName: String,
    val modelPmx: String?,
    val persona: String,
    val idleVmdsJson: String,
    val emotionMapJson: String,
    val x: Float,
    val y: Float,
    val scale: Float,
    val rotYDeg: Float,
)

/**
 * No foreign key on [characterId] on purpose: deleting a character must neither cascade-delete nor be blocked by
 * its chat history. [deletedLocally] is a soft-delete flag (see ChatRepository.deleteLocal); the row is kept so
 * [notionPageId] stays resolvable for pending Notion operations.
 */
@Entity(tableName = "sessions", indices = [Index("characterId"), Index("lastActivityAt")])
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val characterId: Long,
    val startedAt: Long, // epoch millis
    val lastActivityAt: Long, // epoch millis
    val notionPageId: String?,
    val title: String,
    val deletedLocally: Boolean = false,
    /** Dedicated database the page was created in (dashless 32-hex); null for legacy rows = never "known in scope". */
    val notionDatabaseId: String? = null,
    /** The session this one was branched from (null = not a branch). Informational: no foreign key. */
    val branchedFromSessionId: Long? = null,
    /** The user message in the source session at which the branch was cut. */
    val branchedFromMessageId: Long? = null,
    /** Stable cross-device identity of the conversation (UUID); the default '' only exists for the v1->v2 ALTER. */
    @ColumnInfo(defaultValue = "")
    val syncId: String = java.util.UUID.randomUUID().toString(),
    /** [syncId] of the backup this session was restored from (null = not a restore). */
    val restoredFromSyncId: String? = null,
)

@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(
        entity = SessionEntity::class, parentColumns = ["id"], childColumns = ["sessionId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("sessionId", "createdAt", "id")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val role: String,
    val text: String,
    val emotion: String?,
    val createdAt: Long, // epoch millis
    /** "PROVIDER:model" that produced an assistant reply (for abuse reports); null for user messages / older rows. */
    val llmLabel: String? = null,
    /** 0-based position within the session; assigned by [ChatDao] on insert (the value passed in is ignored). */
    @ColumnInfo(defaultValue = "0")
    val seq: Int = 0,
)

/** A photo attached to a message; [path] is a bare file name under `filesDir/attachments`. */
@Entity(
    tableName = "attachments",
    foreignKeys = [ForeignKey(
        entity = MessageEntity::class, parentColumns = ["id"], childColumns = ["messageId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("messageId")],
)
data class AttachmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: Long,
    val ordinal: Int,
    val path: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
)

/** Non-secret MCP server config. The bearer token lives in the SecretStore (`mcp.bearer.<id>`), never here. */
@Entity(tableName = "mcp_servers")
data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    val auth: String, // McpAuth name
    val enabled: Boolean,
    val disabledToolsJson: String, // JSON array of bare tool names
)

/**
 * A queued Notion write (spec §10). [payloadJson] is self-contained (see memory/PendingOps.kt) except for the
 * target page id of an APPEND, which is resolved from the session row at execution time. No foreign key:
 * sessions are only ever soft-deleted, and a deleted session's ops must still complete.
 */
@Entity(tableName = "pending_ops", indices = [Index("status", "id"), Index("sessionId")])
data class PendingOpEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val kind: PendingKind,
    val payloadJson: String,
    val createdAt: Long, // epoch millis
    val attempts: Int = 0,
    val status: PendingStatus = PendingStatus.PENDING,
    val lastError: String? = null,
)

enum class BackupStatus { PENDING, FAILED }

/** Notion backup progress of one session. No foreign key: soft-deleted sessions keep their state. */
@Entity(tableName = "backup_state")
data class BackupStateEntity(
    @PrimaryKey val sessionId: Long,
    val pageId: String?,
    val databaseId: String?,
    /** Highest message seq already written to Notion (-1 = nothing). */
    val writtenSeq: Int = -1,
    val attempts: Int = 0,
    val status: BackupStatus = BackupStatus.PENDING,
    val lastError: String? = null,
    /** The page's "最終更新" (epoch seconds) when this device last read the page or wrote to it; 0 = never. */
    @ColumnInfo(defaultValue = "0")
    val knownUpdated: Long = 0,
    /** The "最終更新" (epoch seconds) of a page version whose import was refused; -1 = none. That version is not read again. */
    @ColumnInfo(defaultValue = "-1")
    val rejectedUpdated: Long = -1,
    /** The page's "メッセージ数" when this device last read the page; the page is read again when its count or update time differs. */
    @ColumnInfo(defaultValue = "0")
    val knownCount: Int = 0,
)
