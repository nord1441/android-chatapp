package uk.nordtek.characterchat.ui.sessions

import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.chat.SessionRow

/** What the past-conversation list needs from the app (built in AppRoot from the repositories and the chat view model). */
interface SessionListPort {
    /** Non-deleted sessions, most recently active first. */
    val sessions: Flow<List<SessionRow>>
    val characters: Flow<List<Character>>

    /** The session the chat is showing (null = a new, not yet stored conversation). */
    val currentSessionId: Flow<Long?>

    /** Resumes [id] in the chat; false when it could not be resumed (deleted meanwhile, character missing). */
    suspend fun resume(id: Long): Boolean

    /** Deletes the session on this device; when it is the current one the chat starts a new conversation. */
    fun delete(id: Long)

    fun newConversation(characterId: Long?)
}
