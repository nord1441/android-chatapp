package uk.nordtek.characterchat.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.nordtek.characterchat.avatar.AvatarController
import uk.nordtek.characterchat.avatar.AvatarPort
import uk.nordtek.characterchat.avatar.Emotion
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.character.CharacterRepository
import uk.nordtek.characterchat.chat.ChatEngine
import uk.nordtek.characterchat.chat.ChatEvent
import uk.nordtek.characterchat.chat.ChatRepository
import uk.nordtek.characterchat.chat.MessageRow
import uk.nordtek.characterchat.chat.SessionPolicy
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.llm.LlmClient
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.mcp.ToolHost
import java.time.Clock
import java.time.Instant

/** One conversation turn as a stream of [ChatEvent]s (implemented by [ChatEngine]). */
fun interface ChatTurnSource {
    fun send(character: Character, history: List<LlmMessage>, userText: String, model: String): Flow<ChatEvent>
}

/** Long-term memory hook (implemented by MemoryRecorder.onTurnComplete); always launched in the app scope. */
fun interface TurnRecorder {
    suspend fun onTurnComplete(
        session: SessionRow, characterName: String, llmLabel: String, userText: String, assistantText: String, now: Instant,
    )
}

/** Implemented by the avatar view (Task 18B): loads the character's model, motions and transform. */
interface AvatarHost {
    fun applyCharacter(c: Character)
}

/** What the chat screen needs from the app container. [tools] must be the container's policy-wrapped host. */
data class ChatDeps(
    val characters: CharacterRepository,
    val chats: ChatRepository,
    val settings: SettingsStore,
    val clientFor: (LlmSelection) -> LlmClient?,
    val tools: ToolHost,
    val notionDatabaseId: () -> String?,
    val recorder: TurnRecorder,
    /** Application-lifetime scope (never viewModelScope): memory recording and settings writes. */
    val appScope: CoroutineScope,
    /** The engine (key lookup, HTTP, tools) runs here, off the main thread. */
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val sessionPolicy: SessionPolicy = SessionPolicy(),
    val engineFactory: (client: () -> LlmClient?, tools: ToolHost, notionDatabaseId: () -> String?) -> ChatTurnSource = DEFAULT_ENGINE,
) {
    companion object {
        const val HISTORY_TURNS = 20
        val DEFAULT_ENGINE: (() -> LlmClient?, ToolHost, () -> String?) -> ChatTurnSource = { client, tools, db ->
            val engine = ChatEngine(client, tools, HISTORY_TURNS, db)
            ChatTurnSource(engine::send)
        }
    }
}

/** A user-visible error: [message] is an LlmException message or a fixed text, never a raw Throwable message. */
data class ChatError(val kind: LlmErrorKind?, val message: String, val canRetry: Boolean)

data class ChatUiState(
    val messages: List<MessageRow> = emptyList(),
    val streamingText: String = "",
    val toolStatus: String? = null,
    val error: ChatError? = null,
    val character: Character? = null,
    val characters: List<Character> = emptyList(),
    val llm: LlmSelection? = null,
    val sessionId: Long? = null,
    val busy: Boolean = false,
    /** False until the stored selection and characters have been loaded. */
    val ready: Boolean = false,
)

/** How the turn the screen follows ended; voice mode speaks [Reply] and gives up on [Failed]. A blank reply is Reply(""). */
sealed interface VoiceReply {
    data class Reply(val text: String) : VoiceReply
    data object Failed : VoiceReply
}

/** Content for a "report this reply" email intent. */
data class ReportDraft(val recipient: String, val subject: String, val body: String)

object ReportConfig {
    /** Developer address for reports. SET BEFORE RELEASE (Play generative-AI policy); empty = the user picks one. */
    const val RECIPIENT = ""
}

/**
 * Chat screen state machine. All state is touched only on [dispatcher] (the main thread in production).
 *
 * Sessions: at start-up the selected character's most recent live session is continued if it is within the
 * [SessionPolicy] gap (none by default); every send re-checks the gap (except the first send after an explicit [resume]). Switching
 * character or [newConversation] always starts a new session; switching LLM keeps it.
 *
 * Long-term memory is recorded in [ChatDeps.appScope] and never awaited, so rotation (viewModelScope cancelled)
 * cannot lose it. The VM holds the avatar only through the [AvatarPort]/[AvatarHost] interfaces set by
 * [attachAvatar] and cleared by [detachAvatar].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val deps: ChatDeps,
    private val clock: Clock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _state = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _state.asStateFlow()

    private val _voiceReplies = MutableSharedFlow<VoiceReply>(extraBufferCapacity = 1)
    /** One event per finished turn that the screen follows (not for a turn detached by a session switch). */
    val voiceReplies: SharedFlow<VoiceReply> = _voiceReplies

    private class Turn(val sessionId: Long, val character: Character, val history: List<LlmMessage>, val text: String)

    private val chats get() = deps.chats
    private val session = MutableStateFlow<Long?>(null)
    private var skipGapOnce = false
    private var turnJob: Job? = null
    private var activeTurn: Turn? = null // the turn the screen follows; a turn left behind by a session switch is detached
    private var revertJob: Job? = null
    private var retryTurn: Turn? = null
    private var controller: AvatarController? = null
    private var host: AvatarHost? = null
    private val initJob: Job

    private fun launch(block: suspend CoroutineScope.() -> Unit): Job = viewModelScope.launch(dispatcher, block = block)

    init {
        initJob = launch { initialize() }
        launch {
            session.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else chats.observeMessages(id) }
                .collect { m -> _state.update { it.copy(messages = m) } }
        }
        launch {
            initJob.join()
            deps.settings.llmSelection.filterNotNull().distinctUntilChanged().collect { sel -> _state.update { it.copy(llm = sel) } }
        }
        launch {
            initJob.join()
            deps.characters.observeAll().collect { onCharacters(it) }
        }
    }

    private suspend fun initialize() {
        try {
            val chars = deps.characters.observeAll().first()
            val selectedId = deps.settings.selectedCharacterId.first()
            val sel = deps.settings.llmSelection.first()
            val c = chars.firstOrNull { it.id == selectedId } ?: chars.firstOrNull()
            var continued: Long? = null
            if (c != null) {
                val recent = chats.observeSessions().first().firstOrNull { it.characterId == c.id }
                if (recent != null && !deps.sessionPolicy.needsNewSession(recent.lastActivityAt, clock.instant())) continued = recent.id
            }
            session.value = continued
            _state.update { it.copy(characters = chars, character = c, llm = sel ?: it.llm, sessionId = continued, ready = true) }
            c?.let { host?.applyCharacter(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(ready = true) }
        }
    }

    private fun onCharacters(list: List<Character>) {
        val current = _state.value.character
        val updated = current?.let { c -> list.firstOrNull { it.id == c.id } }
        _state.update { it.copy(characters = list) }
        when {
            current != null && updated == null -> { // current character deleted
                resetConversation()
                setCharacter(list.firstOrNull())
            }
            current == null && list.isNotEmpty() -> setCharacter(list.first())
            updated != null && updated != current -> setCharacter(updated) // edited: reload assets
        }
    }

    private fun setCharacter(c: Character?) {
        _state.update { it.copy(character = c) }
        if (c != null) host?.applyCharacter(c)
    }

    // ---- avatar --------------------------------------------------------------------------------------------

    /** Attach the avatar view (call on the main thread). Pushes the current character's assets to [host]. */
    fun attachAvatar(port: AvatarPort?, host: AvatarHost? = null) {
        controller = port?.let(::AvatarController)
        this.host = host
        _state.value.character?.let { host?.applyCharacter(it) }
    }

    /** Drop every reference to the view (call when it is destroyed). */
    fun detachAvatar() = attachAvatar(null, null)

    private fun showEmotion(c: Character, e: Emotion) {
        controller?.apply(c, e)
    }

    private fun cancelRevert() {
        revertJob?.cancel()
        revertJob = null
    }

    private fun scheduleRevert(c: Character) {
        cancelRevert()
        revertJob = launch {
            delay(EMOTION_REVERT_MS)
            controller?.apply(c, Emotion.NEUTRAL)
        }
    }

    private fun neutralNow() {
        cancelRevert()
        _state.value.character?.let { controller?.apply(it, Emotion.NEUTRAL) }
    }

    // ---- sending -------------------------------------------------------------------------------------------

    fun send(text: String) {
        val t = text.trim()
        if (t.isEmpty() || _state.value.busy) return
        _state.update { it.copy(busy = true, error = null, streamingText = "", toolStatus = null) }
        cancelRevert()
        retryTurn = null
        turnJob = launch {
            initJob.join()
            val c = _state.value.character ?: return@launch fail(null, ChatError(null, NO_CHARACTER, false))
            val sel = _state.value.llm ?: return@launch fail(null, ChatError(null, NO_LLM, false))
            val turn = try {
                val row = ensureSession(c)
                val history = chats.toHistory(row.id, imagesAllowed = false) // read BEFORE the new user message
                chats.append(row.id, "user", t, null, clock.instant())
                Turn(row.id, c, history, t)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                return@launch fail(null, ChatError(null, SAVE_FAILED, false))
            } catch (_: Exception) {
                return@launch fail(null, ChatError(null, SAVE_FAILED, false))
            }
            runTurn(turn, sel)
        }
    }

    /** Re-runs the failed turn (same user text and history) without storing the user message again. */
    fun retry() {
        val turn = retryTurn ?: return
        if (_state.value.busy || session.value != turn.sessionId) return
        val sel = _state.value.llm ?: return
        retryTurn = null
        _state.update { it.copy(busy = true, error = null, streamingText = "", toolStatus = null) }
        cancelRevert()
        turnJob = launch { runTurn(turn, sel) }
    }

    private suspend fun ensureSession(c: Character): SessionRow {
        val now = clock.instant()
        val id = session.value
        if (id != null) {
            val row = chats.liveSession(id)
            if (row != null && row.characterId == c.id &&
                (skipGapOnce || !deps.sessionPolicy.needsNewSession(row.lastActivityAt, now))
            ) {
                skipGapOnce = false
                return row
            }
        }
        skipGapOnce = false
        val row = chats.startSession(c.id, now)
        session.value = row.id
        _state.update { it.copy(sessionId = row.id) }
        return row
    }

    private suspend fun runTurn(turn: Turn, sel: LlmSelection) {
        val engine = deps.engineFactory({ deps.clientFor(sel) }, deps.tools, deps.notionDatabaseId)
        var terminal: ChatEvent? = null
        activeTurn = turn
        try {
            // A turn that never ends would leave `busy` set and swallow every later send: give up after TURN_TIMEOUT_MS.
            withTimeoutOrNull(TURN_TIMEOUT_MS) {
                engine.send(turn.character, turn.history, turn.text, sel.model).flowOn(deps.ioDispatcher).collect { ev ->
                    if (terminal != null) return@collect // the contract says terminal is last; ignore anything after
                    if (activeTurn !== turn) { // detached by a session switch: keep running, but leave the screen alone
                        if (ev is ChatEvent.TurnComplete || ev is ChatEvent.Failed) terminal = ev
                        return@collect
                    }
                    when (ev) {
                        is ChatEvent.EmotionDetected -> showEmotion(turn.character, ev.emotion)
                        is ChatEvent.Text -> _state.update { it.copy(streamingText = it.streamingText + ev.delta) }
                        is ChatEvent.ToolRunning -> _state.update { it.copy(toolStatus = "ツールを実行中: ${toolLabel(ev.name)}") }
                        is ChatEvent.ToolFinished -> _state.update { it.copy(toolStatus = null) }
                        is ChatEvent.TurnComplete, is ChatEvent.Failed -> terminal = ev
                    }
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e // we were cancelled (new conversation, VM cleared)
            // otherwise a foreign cancellation (e.g. a client timeout): handled below as an interrupted turn
        } catch (_: Throwable) {
            // never shown: the message may carry secrets
        }
        when (val t = terminal) {
            is ChatEvent.TurnComplete -> complete(turn, sel, t)
            is ChatEvent.Failed -> if (activeTurn === turn) fail(turn, ChatError(t.error.kind, t.error.message ?: INTERRUPTED, true))
            else -> if (activeTurn === turn) fail(turn, ChatError(null, INTERRUPTED, true))
        }
        if (activeTurn === turn) activeTurn = null
    }

    private suspend fun complete(turn: Turn, sel: LlmSelection, ev: ChatEvent.TurnComplete) {
        val now = clock.instant()
        val reply = ev.assistantText
        val label = "${sel.provider.name}:${sel.model}"
        val row = try {
            if (reply.isNotBlank()) chats.append(turn.sessionId, "assistant", reply, ev.emotion, now, label) // ignored if deleted
            chats.liveSession(turn.sessionId)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            null
        } catch (_: Exception) {
            null
        }
        if (activeTurn !== turn) { // switched away meanwhile: the reply is saved in its own session, the screen is not touched
            if (row != null && reply.isNotBlank()) recordMemory(row, turn, label, reply, now)
            return
        }
        _state.update { it.copy(busy = false, streamingText = "", toolStatus = null, error = null) }
        _voiceReplies.tryEmit(VoiceReply.Reply(reply))
        if (row == null) { // deleted meanwhile: nothing was stored, so do not keep showing / animating it
            if (session.value == turn.sessionId) {
                session.value = null
                _state.update { it.copy(sessionId = null) }
            }
            controller?.apply(turn.character, Emotion.NEUTRAL)
            cancelRevert()
            return
        }
        if (reply.isNotBlank()) recordMemory(row, turn, label, reply, now)
        scheduleRevert(turn.character)
    }

    private fun recordMemory(row: SessionRow, turn: Turn, label: String, reply: String, now: Instant) {
        val name = turn.character.displayName
        deps.appScope.launch { // never viewModelScope: must survive rotation; never awaited by the chat
            try {
                deps.recorder.onTurnComplete(row, name, label, turn.text, reply, now)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // best effort by contract
            }
        }
    }

    private fun fail(turn: Turn?, error: ChatError) {
        retryTurn = turn?.takeIf { error.canRetry }
        _state.update { it.copy(busy = false, streamingText = "", toolStatus = null, error = error) }
        _voiceReplies.tryEmit(VoiceReply.Failed)
        turn?.let { scheduleRevert(it.character) }
    }

    // ---- sessions / switching ------------------------------------------------------------------------------

    private fun resetConversation() {
        if (activeTurn != null) { // a turn in flight finishes in the background and is saved to its session
            activeTurn = null
            _voiceReplies.tryEmit(VoiceReply.Failed) // its reply will not reach the screen: voice mode must not wait for it
        }
        else turnJob?.cancel() // not started yet: nothing to keep
        turnJob = null
        neutralNow()
        retryTurn = null
        skipGapOnce = false
        session.value = null
        _state.update { it.copy(sessionId = null, streamingText = "", toolStatus = null, error = null, busy = false) }
    }

    fun newConversation() = resetConversation()

    fun switchCharacter(id: Long) {
        launch {
            initJob.join()
            if (_state.value.character?.id == id) return@launch
            val c = _state.value.characters.firstOrNull { it.id == id }
                ?: runCatchingNonCancel { deps.characters.get(id) } ?: return@launch
            resetConversation()
            setCharacter(c)
            persistCharacter(c.id)
        }
    }

    fun switchLlm(selection: LlmSelection) {
        _state.update { it.copy(llm = selection) }
        inAppScope { deps.settings.setLlmSelection(selection) }
    }

    /** Explicitly resumes a past session (fire and forget; use [resumeSession] to learn the outcome). */
    fun resume(sessionId: Long) {
        launch { resumeSession(sessionId) }
    }

    /**
     * Resumes a past session: its character and messages; the next send skips the idle-gap rule. Returns false (and
     * changes nothing) when the session is gone or deleted, or its character no longer exists.
     */
    suspend fun resumeSession(sessionId: Long): Boolean = withContext(dispatcher) {
        initJob.join()
        val live = runCatchingNonCancel { chats.liveSession(sessionId) } ?: return@withContext false
        val c = runCatchingNonCancel { deps.characters.get(live.characterId) } ?: return@withContext false
        val row = runCatchingNonCancel { chats.resume(sessionId, clock.instant()) } ?: return@withContext false
        resetConversation()
        if (_state.value.character != c) {
            setCharacter(c)
            persistCharacter(c.id)
        }
        session.value = row.id
        skipGapOnce = true
        _state.update { it.copy(sessionId = row.id) }
        true
    }

    fun deleteSession(id: Long) {
        if (session.value == id) resetConversation()
        inAppScope { chats.deleteLocal(id) } // survives a quick screen exit (not viewModelScope)
    }

    private fun persistCharacter(id: Long) = inAppScope { deps.settings.setSelectedCharacterId(id) }

    private fun inAppScope(block: suspend () -> Unit) {
        deps.appScope.launch { runCatchingNonCancel { block() } }
    }

    private suspend fun <T> runCatchingNonCancel(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // ---- report --------------------------------------------------------------------------------------------

    /** Draft for reporting an assistant reply (null for user messages / unknown ids). Contains no secrets. */
    fun report(messageId: Long): ReportDraft? {
        val s = _state.value
        val m = s.messages.firstOrNull { it.id == messageId && it.role == "assistant" } ?: return null
        val llm = m.llmLabel // persisted with the reply: the model that actually produced it
            ?: s.llm?.let { "${it.provider.name}:${it.model}（報告時の選択）" }
            ?: "不明"
        val body = buildString {
            appendLine("次のAIの返事を報告します。")
            appendLine("理由（任意）:")
            appendLine()
            appendLine("プロバイダー:モデル: $llm")
            appendLine("キャラクター: ${s.character?.displayName ?: "不明"}")
            appendLine("日時: ${m.createdAt}")
            appendLine()
            appendLine("---- 返事 ----")
            appendLine(m.text)
        }
        return ReportDraft(ReportConfig.RECIPIENT, REPORT_SUBJECT, body)
    }

    companion object {
        /** After a reply, the face returns to NEUTRAL after this long unless a new turn starts first. */
        const val EMOTION_REVERT_MS = 5_000L
        const val NO_CHARACTER = "キャラクターが未設定です"
        const val NO_LLM = "LLMが選択されていません"
        const val TURN_TIMEOUT_MS = 300_000L
        const val INTERRUPTED = "応答が途中で終了しました"
        const val SAVE_FAILED = "メッセージを保存できませんでした"
        const val REPORT_SUBJECT = "[Character Chat] AIの返事の報告"
        private const val MAX_TOOL_LABEL = 40
        private val TOOL_LABEL_CHARS = Regex("[^A-Za-z0-9_.-]")

        /** LLM-supplied tool names are shown only as ASCII identifier characters, at most 40. */
        fun toolLabel(name: String): String = name.replace(TOOL_LABEL_CHARS, "").take(MAX_TOOL_LABEL).ifEmpty { "ツール" }
    }
}

class ChatViewModelFactory(
    private val deps: ChatDeps,
    private val clock: Clock,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ChatViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        return ChatViewModel(deps, clock, dispatcher) as T
    }
}
