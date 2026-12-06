package uk.nordtek.characterchat.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.ui.ChatTurnSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * Lets the character speak first. [run] makes at most one attempt: it checks every rule (see [ProactivePolicy]),
 * asks the LLM for an opening line from the conversation so far, saves it as an assistant message of the latest
 * session and calls [notify]. It never records a Notion summary; that happens when the user answers.
 *
 * "Awaiting a reply" is derived: [SettingsStore.proactiveMessageId] is the id of the last message sent here, and
 * while it is still the newest message of its session the user has not answered.
 *
 * @param engine the turn source for a selection, or null when no client is usable (e.g. no key)
 */
class ProactiveTalker(
    private val settings: SettingsStore,
    private val chats: ChatRepository,
    private val characters: CharacterRepository,
    private val turns: TurnRegistry,
    private val engine: (LlmSelection) -> ChatTurnSource?,
    private val appInForeground: suspend () -> Boolean,
    private val notify: (String) -> Unit,
    private val notificationsEnabled: () -> Boolean = { true },
    private val clock: Clock,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** True when a message was saved and announced. */
    suspend fun run(): Boolean {
        if (!settings.proactiveEnabled.first()) return false
        if (!notificationsEnabled()) return false
        val selection = settings.llmSelection.first() ?: return false
        val source = engine(selection) ?: return false
        if (appInForeground()) return false
        // The session the chat screen would continue: the newest one of the selected character.
        val selectedId = settings.selectedCharacterId.first()
        val session = chats.observeSessions().first().firstOrNull { selectedId == null || it.characterId == selectedId } ?: return false
        if (turns.isBusy(session.id)) return false
        val before = chats.messagesOf(session.id)
        val lastBefore = before.lastOrNull()
        // The user spoke last (a failed turn, or a delayed reply still due): they are owed an answer, not an opener.
        if (lastBefore?.role == "user" || settings.pendingReplies().any { it.sessionId == session.id }) return false
        val awaiting = settings.proactiveMessageId.first()?.let { it == lastBefore?.id } ?: false
        val now = clock.instant()
        val idle = Duration.ofMinutes(settings.proactiveIdleMinutes.first().toLong())
        if (!ProactivePolicy.shouldSpeak(now.atZone(zone()), session.lastActivityAt, idle, awaiting, appInForeground = false)) return false
        // After a failure, wait the idle time again instead of calling the LLM every period.
        settings.proactiveFailedAt.first()?.let { if (Duration.between(Instant.ofEpochMilli(it), now) < idle) return false }
        val character = characters.get(session.characterId) ?: return false

        val history = chats.toHistory(session.id, imagesAllowed = false)
        var complete: ChatEvent.TurnComplete? = null
        turns.begin(session.id) // the backup catch-up leaves a session with a turn on the way alone
        try {
            try {
                source.send(character, history, INSTRUCTION, selection.model, emptyList()).collect { if (it is ChatEvent.TurnComplete) complete = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                complete = null
            }
            val text = complete?.assistantText?.trim().orEmpty()
            if (text.isEmpty()) {
                settings.setProactiveFailedAt(clock.millis())
                return false
            }
            // The LLM call can take a while: only save when nothing changed meanwhile.
            val current = chats.messagesOf(session.id).lastOrNull()
            if (current?.id != lastBefore?.id || appInForeground() || !settings.proactiveEnabled.first()) return false

            chats.append(session.id, "assistant", text, complete!!.emotion, clock.instant(), "${selection.provider.name}:${selection.model}")
            val saved = chats.messagesOf(session.id).lastOrNull()
            if (saved == null || saved.id == lastBefore?.id) return false // the session was deleted meanwhile: nothing was stored
            settings.setProactiveMessageId(saved.id)
            settings.setProactiveFailedAt(null)
            notify(text)
            return true
        } finally {
            turns.end(session.id)
        }
    }

    companion object {
        /** Sent in place of a user message; never stored. */
        const val INSTRUCTION = "しばらく会話がありません。これまでの会話の内容を踏まえて、キャラクターとして自然に、短く話しかけてください。前の話題の続きでも、気になったことを聞くのでも構いません。"
    }
}
