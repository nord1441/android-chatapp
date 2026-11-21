package uk.nordtek.characterchat.ui.settings

import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.memory.backup.RestoreCandidate
import uk.nordtek.characterchat.memory.backup.RestoreResult

/** What the restore screen's view model needs from the app (implemented by AppContainer; faked in tests). */
interface BackupRestorePort {
    /** The local characters (for the picker). */
    val characters: Flow<List<Character>>

    /** One page of backed-up conversations. Throws [uk.nordtek.characterchat.memory.NotionWriteException]. */
    suspend fun list(cursor: String?): Pair<List<RestoreCandidate>, String?>

    suspend fun restore(candidate: RestoreCandidate, characterId: Long?): RestoreResult
}
