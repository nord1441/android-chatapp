package uk.nordtek.characterchat.memory.backup

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.RestoredMessage
import uk.nordtek.characterchat.memory.NotionIds
import uk.nordtek.characterchat.memory.NotionWriteException
import java.time.Clock

data class RestoreCandidate(val summary: BackupSessionSummary, val alreadyImported: Boolean, val matchingCharacterIds: List<Long>)

sealed interface RestoreResult {
    data class Imported(val sessionId: Long) : RestoreResult
    data object AlreadyImported : RestoreResult
    data class Rejected(val reason: BackupTranscript.Reject) : RestoreResult
    data object CharacterRequired : RestoreResult

    /** Notion could not be read (any [NotionWriteException]); the details are deliberately not carried. */
    data object Failed : RestoreResult
}

/**
 * Takes a backed-up conversation over under its OWN syncId and page (the same conversation as on the other device, not a
 * copy), as the catch-up sync does for conversations it finds. The page is recorded in backup_state with everything on it
 * already written, so nothing is written back and later messages are appended to the same page. The backup page is
 * untrusted (anyone with access to the Notion database can edit it): it is decoded with the default limits and a rejected
 * page stores nothing. Restoring never changes or deletes an existing session. A conversation whose syncId is already
 * here (deleted ones and older restored copies included) is [RestoreResult.AlreadyImported].
 */
class BackupRestorer(
    private val writer: BackupWriter,
    private val chats: ChatRepository,
    private val characters: CharacterRepository,
    private val databaseId: () -> String?,
    private val onImported: () -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    /** Reading and decoding the (possibly huge, untrusted) page runs here, never on the caller's (main) thread. */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** One page of the listing. [NotionWriteException] propagates (also when no backup database is configured). */
    suspend fun list(cursor: String?): Pair<List<RestoreCandidate>, String?> {
        val db = requireDatabase()
        val page = writer.listSessions(db, cursor)
        val local = characters.observeAll().first()
        val items = page.items.map { s ->
            RestoreCandidate(s, chats.hasSyncId(s.syncId), local.filter { it.displayName.trim() == s.characterName.trim() }.map { it.id })
        }
        return items to page.nextCursor
    }

    suspend fun restore(candidate: RestoreCandidate, characterId: Long?): RestoreResult {
        val summary = candidate.summary
        val db = try { requireDatabase() } catch (e: NotionWriteException) { return RestoreResult.Failed }
        if (chats.hasSyncId(summary.syncId)) return RestoreResult.AlreadyImported
        val local = characters.observeAll().first()
        val character = if (characterId != null) {
            local.firstOrNull { it.id == characterId }
        } else {
            local.filter { it.displayName.trim() == summary.characterName.trim() }.singleOrNull()
        } ?: return RestoreResult.CharacterRequired
        // the fetch result is parsed (readPage) and decoded off the caller's thread: it can be megabytes (I2)
        val decoded = withContext(dispatcher) {
            val content = try {
                writer.readPage(db, summary.pageId)
            } catch (e: NotionWriteException) {
                return@withContext null
            }
            BackupTranscript.decode(content)
        } ?: return RestoreResult.Failed
        if (decoded is BackupTranscript.Decoded.Rejected) return RestoreResult.Rejected(decoded.reason)
        decoded as BackupTranscript.Decoded.Ok
        // The page header (not the listed column) is the source identity.
        if (chats.hasSyncId(decoded.syncId)) return RestoreResult.AlreadyImported
        // the same checks as the catch-up's import: the page must be the conversation that was listed, and have no holes
        // (a page with holes would be renumbered here and then refused by every later catch-up)
        if (decoded.syncId != summary.syncId || CatchUpPlanner.plan(emptyList(), decoded.lines) == CatchUpPlan.Gap) {
            return RestoreResult.Rejected(BackupTranscript.Reject.CORRUPT)
        }
        val title = summary.title.trim().let { t ->
            if (t.isEmpty()) "${character.displayName}の会話" else t.take(t.offsetByCodePoints(0, minOf(MAX_TITLE, t.codePointCount(0, t.length))))
        }
        val messages = decoded.lines.map {
            RestoredMessage(it.role, it.text, it.emotion?.let(Emotion::fromTag), java.time.Instant.ofEpochMilli(it.createdAt), it.llmLabel)
        }
        val session = chats.importSynced(
            character.id, title, decoded.syncId, clock.instant(), messages,
            pageId = summary.pageId, databaseId = NotionIds.normalize(db) ?: db, knownUpdated = summary.lastUpdated.epochSecond,
        ) ?: return RestoreResult.AlreadyImported
        onImported()
        return RestoreResult.Imported(session.id)
    }

    private fun requireDatabase(): String =
        databaseId()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw NotionWriteException(NotionWriteException.Kind.PERMANENT, "バックアップ先が設定されていません")

    private companion object {
        const val MAX_TITLE = 100
    }
}
