package uk.nordtek.characterchat.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.ui.ChatTurnSource
import java.time.Clock
import java.time.Duration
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
    private val clock: Clock,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** True when a message was saved and announced. */
    suspend fun run(): Boolean {
        if (!settings.proactiveEnabled.first()) return false
        val selection = settings.llmSelection.first() ?: return false
        val source = engine(selection) ?: return false
        if (appInForeground()) return false
        val session = chats.observeSessions().first().firstOrNull() ?: return false
        if (turns.isBusy(session.id)) return false
        val awaiting = settings.proactiveMessageId.first()?.let { it == chats.messagesOf(session.id).lastOrNull()?.id } ?: false
        val now = clock.instant()
        val idle = Duration.ofMinutes(settings.proactiveIdleMinutes.first().toLong())
        if (!ProactivePolicy.shouldSpeak(now.atZone(zone()), session.lastActivityAt, idle, awaiting, appInForeground = false)) return false
        val character = characters.get(session.characterId) ?: return false

        val history = chats.toHistory(session.id, imagesAllowed = false)
        var complete: ChatEvent.TurnComplete? = null
        try {
            source.send(character, history, INSTRUCTION, selection.model, emptyList()).collect { if (it is ChatEvent.TurnComplete) complete = it }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        val done = complete ?: return false
        val text = done.assistantText.trim()
        if (text.isEmpty()) return false

        chats.append(session.id, "assistant", text, done.emotion, clock.instant(), "${selection.provider.name}:${selection.model}")
        chats.messagesOf(session.id).lastOrNull()?.let { settings.setProactiveMessageId(it.id) }
        notify(text)
        return true
    }

    companion object {
        /** Sent in place of a user message; never stored. */
        const val INSTRUCTION = "しばらく会話がありません。これまでの会話の内容を踏まえて、キャラクターとして自然に、短く話しかけてください。前の話題の続きでも、気になったことを聞くのでも構いません。"
    }
}
