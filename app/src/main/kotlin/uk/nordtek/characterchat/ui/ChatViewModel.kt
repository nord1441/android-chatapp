package uk.nordtek.characterchat.ui

import android.net.Uri
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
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
import uk.nordtek.characterchat.chat.NewAttachment
import uk.nordtek.characterchat.chat.PhotoSource
import uk.nordtek.characterchat.chat.PhotoText
import uk.nordtek.characterchat.chat.withoutImages
import uk.nordtek.characterchat.chat.SessionPolicy
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.data.PendingReply
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.llm.LlmClient
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.llm.LlmException
import uk.nordtek.characterchat.llm.LlmImage
import uk.nordtek.characterchat.llm.LlmMessage
import uk.nordtek.characterchat.mcp.ToolHost
import java.time.Clock
import java.time.Instant

/** One conversation turn as a stream of [ChatEvent]s (implemented by [ChatEngine]). */
fun interface ChatTurnSource {
    fun send(character: Character, history: List<LlmMessage>, userText: String, model: String, userImages: List<LlmImage>): Flow<ChatEvent>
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
    /** Imports picked photos into the attachments directory (same directory as [chats]). */
    val photos: PhotoSource,
    /** The engine (key lookup, HTTP, tools) runs here, off the main thread. */
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val sessionPolicy: SessionPolicy = SessionPolicy(),
    /** How long the character takes to answer when delayed replies are on (milliseconds, 0..[MAX_REPLY_DELAY_MS]). */
    val replyDelayMillis: () -> Long = { kotlin.random.Random.nextLong(0, MAX_REPLY_DELAY_MS + 1) },
    val engineFactory: (client: () -> LlmClient?, tools: ToolHost, notionDatabaseId: () -> String?) -> ChatTurnSource = DEFAULT_ENGINE,
    /** Which conversations have a reply on the way (shared with the backup catch-up, which must not touch them). */
    val turns: uk.nordtek.characterchat.chat.TurnRegistry = uk.nordtek.characterchat.chat.TurnRegistry(),
) {
    companion object {
        const val HISTORY_TURNS = 20
        const val MAX_REPLY_DELAY_MS = 2 * 60 * 1000L
        val DEFAULT_ENGINE: (() -> LlmClient?, ToolHost, () -> String?) -> ChatTurnSource = { client, tools, db ->
            val engine = ChatEngine(client, tools, HISTORY_TURNS, db)
            ChatTurnSource(engine::send)
        }
    }
}

/**
 * A user-visible error: [message] is an LlmException message or a fixed text, never a raw Throwable message.
 * [canRetryWithoutPhotos]: the request carried images and was rejected (HTTP 400/413/422), so the model may not take images.
 */
data class ChatError(val kind: LlmErrorKind?, val message: String, val canRetry: Boolean, val canRetryWithoutPhotos: Boolean = false)

/** A transient hint about photos; the UI turns it into text (PHOTOS_UNSUPPORTED names the selected provider). */
enum class ChatNotice { PHOTOS_UNSUPPORTED, PHOTO_UNREADABLE, PHOTOS_LIMIT }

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
    /** Delayed replies: the character is "away" until the random delay is over. [busy] stays set, but sending is allowed. */
    val waiting: Boolean = false,
    /** The model is generating the reply right now (not while waiting out the delay). */
    val typing: Boolean = false,
    /** The character reads the message and answers, and stays online for [ChatViewModel.ONLINE_AFTER_REPLY_MS] after the reply. */
    val online: Boolean = false,
    /** See-through-ness of the history bubbles (settings). */
    val historyTransparency: Float = uk.nordtek.characterchat.data.HistoryTransparency.DEFAULT,
    /** A wait or a turn is running, also one left behind by a conversation switch: the process must be kept alive. */
    val working: Boolean = false,
    /** False until the stored selection and characters have been loaded. */
    val ready: Boolean = false,
    /** The message being written: text and photos (already imported, not yet sent). */
    val draftText: String = "",
    val draftPhotos: List<NewAttachment> = emptyList(),
    /** The selected model takes image input (from the client's capabilities). */
    val photosSupported: Boolean = false,
    val notice: ChatNotice? = null,
    /** Branch-edit mode: the draft is an edit of this user message, and sending continues it as a new session. */
    val branchFromMessageId: Long? = null,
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
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    // Draft text and branch-edit mode survive process death (draft photos do not: the orphan sweep removes them).
    private val _state = MutableStateFlow(
        ChatUiState(draftText = savedState[KEY_DRAFT_TEXT] ?: "", branchFromMessageId = savedState[KEY_BRANCH_FROM]),
    )
    val uiState: StateFlow<ChatUiState> = _state.asStateFlow()

    private val _backgroundReplies = MutableSharedFlow<VoiceReply>(extraBufferCapacity = 4)
    /** One event per reply (or failure) of a turn the screen no longer follows (left behind by a conversation switch). */
    val backgroundReplies: SharedFlow<VoiceReply> = _backgroundReplies

    private val _voiceReplies = MutableSharedFlow<VoiceReply>(extraBufferCapacity = 1)
    /** One event per finished turn that the screen follows (not for a turn detached by a session switch). */
    val voiceReplies: SharedFlow<VoiceReply> = _voiceReplies

    /** [text] is the user's text as stored; [photoCount] photos were attached, [images] of them are sent as images. */
    private class Turn(
        val sessionId: Long, val character: Character, val history: List<LlmMessage>, val text: String,
        val images: List<LlmImage> = emptyList(), val photoCount: Int = 0,
    ) {
        /** What the model reads: photos not sent as images are named by a placeholder. */
        val llmText: String get() = if (images.isEmpty()) PhotoText.placeholder(photoCount, text) else text
        /** What long-term memory records (photos never go to Notion). */
        val memoryText: String get() = PhotoText.placeholder(photoCount, text)
        val sendsImages: Boolean get() = images.isNotEmpty() || history.any { it is LlmMessage.User && it.images.isNotEmpty() }

        fun withoutImages() = Turn(
            sessionId, character, history.map { if (it is LlmMessage.User) it.withoutImages() else it }, text, emptyList(), photoCount,
        )
    }

    /** A delayed reply being waited out: the user messages sent meanwhile (oldest first) are answered together. */
    private class Waiting(val base: Turn, val texts: MutableList<String>, val photos: MutableList<NewAttachment>) {
        /** The conversation was left: the wait goes on and the reply is saved to its session, the screen is not touched. */
        var detached = false
    }

    private val chats get() = deps.chats
    private val session = MutableStateFlow<Long?>(null)
    private var skipGapOnce = false
    private var turnJob: Job? = null
    private var activeTurn: Turn? = null // the turn the screen follows; a turn left behind by a session switch is detached
    private var revertJob: Job? = null
    private var waiting: Waiting? = null
    private var onlineJob: Job? = null
    private var retryTurn: Turn? = null
    private var controller: AvatarController? = null
    private var host: AvatarHost? = null
    private val initJob: Job

    private fun launch(block: suspend CoroutineScope.() -> Unit): Job = viewModelScope.launch(dispatcher, block = block)

    init {
        launch {
            _state.map { it.draftText to it.branchFromMessageId }.distinctUntilChanged().collect { (text, branchFrom) ->
                savedState[KEY_DRAFT_TEXT] = text
                savedState[KEY_BRANCH_FROM] = branchFrom
            }
        }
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
            deps.settings.historyTransparency.distinctUntilChanged().collect { v -> _state.update { it.copy(historyTransparency = v) } }
        }
        launch {
            initJob.join()
            deps.characters.observeAll().collect { onCharacters(it) }
        }
        launch {
            initJob.join()
            _state.map { it.llm }.distinctUntilChanged().collectLatest { sel -> refreshPhotoSupport(sel) }
        }
        launch {
            initJob.join()
            restoreWait()
        }
    }

    /** The app was closed during a delay: carry on with the time that is left (nothing left = answer now). */
    private suspend fun restoreWait() {
        val all = runCatchingNonCancel { deps.settings.pendingReplies() }.orEmpty()
        if (all.isEmpty()) return
        val s = _state.value
        val c = s.character
        val sel = s.llm
        // Only the shown conversation is carried on; waits of other conversations are dropped.
        val p = all.firstOrNull { it.sessionId == s.sessionId }
        suspend fun clear() { runCatchingNonCancel { deps.settings.removePendingReply(null) } }
        if (s.busy || p == null || c == null || sel == null) { if (!s.busy) clear(); return }
        clear() // the shown conversation's wait is recorded again when it resumes
        val imagesAllowed = refreshPhotoSupport(sel)
        val pending = runCatchingNonCancel { withContext(deps.ioDispatcher) { chats.historyAndPending(p.sessionId, imagesAllowed) } } ?: return
        if (pending.texts.isEmpty()) { clear(); return }
        if (_state.value.busy) return // the user sent something while this was loading
        _state.update { it.copy(busy = true, error = null, streamingText = "", toolStatus = null) }
        cancelRevert()
        val base = Turn(p.sessionId, c, pending.history, "")
        turnJob = launch { waitThenRun(base, pending.texts, pending.photos, sel, (p.deadlineEpochMs - clock.millis()).coerceAtLeast(0)) }
    }

    /** Looks up the selected client's image capability off the main thread; stores it if [sel] is still selected. */
    private suspend fun refreshPhotoSupport(sel: LlmSelection?): Boolean {
        val ok = sel != null && withContext(deps.ioDispatcher) {
            runCatchingNonCancel { deps.clientFor(sel)?.capabilities?.images == true } ?: false
        }
        if (_state.value.llm == sel) _state.update { it.copy(photosSupported = ok) }
        return ok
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
            // A restored branch edit is kept only while its user message is still in the continued session.
            val branchFrom = _state.value.branchFromMessageId?.takeIf { id ->
                continued != null && chats.observeMessages(continued).first().any { it.id == id && it.role == "user" }
            }
            session.value = continued
            _state.update {
                it.copy(characters = chars, character = c, llm = sel ?: it.llm, sessionId = continued, ready = true, branchFromMessageId = branchFrom)
            }
            c?.let { host?.applyCharacter(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(ready = true, branchFromMessageId = null) }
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

    fun setDraftText(t: String) = _state.update { it.copy(draftText = t) }

    /**
     * Imports picked photos into the draft, at most [MAX_PHOTOS] in all: extra ones are not imported
     * ([ChatNotice.PHOTOS_LIMIT]); unreadable ones are skipped ([ChatNotice.PHOTO_UNREADABLE]).
     */
    fun addPhotos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launch {
            val room = (MAX_PHOTOS - _state.value.draftPhotos.size).coerceAtLeast(0)
            var notice: ChatNotice? = if (uris.size > room) ChatNotice.PHOTOS_LIMIT else null
            for (u in uris.take(room)) {
                val a = runCatchingNonCancel { deps.photos.import(u) }
                if (a == null) { notice = ChatNotice.PHOTO_UNREADABLE; continue }
                var added = false
                _state.update {
                    added = it.draftPhotos.size < MAX_PHOTOS // another pick may have filled the draft meanwhile
                    if (added) it.copy(draftPhotos = it.draftPhotos + a) else it
                }
                if (!added) { discard(a); notice = ChatNotice.PHOTOS_LIMIT }
            }
            notice?.let { n -> _state.update { it.copy(notice = n) } }
        }
    }

    /** Removes a draft photo and deletes its file. */
    fun removePhoto(index: Int) {
        val p = _state.value.draftPhotos.getOrNull(index) ?: return
        _state.update { it.copy(draftPhotos = it.draftPhotos.filterIndexed { i, _ -> i != index }) }
        discard(p)
    }

    /** True when the photo picker may open; otherwise shows [ChatNotice.PHOTOS_UNSUPPORTED]. */
    /**
     * Re-checks the selected model's image capability (a key may have been added or replaced), then calls [open] when
     * the photo picker may open; otherwise shows [ChatNotice.PHOTOS_UNSUPPORTED].
     */
    fun onAttachPressed(open: () -> Unit) {
        launch {
            initJob.join()
            val sel = _state.value.llm
            if (refreshPhotoSupport(sel) && _state.value.llm == sel) open()
            else _state.update { it.copy(notice = ChatNotice.PHOTOS_UNSUPPORTED) }
        }
    }

    /** Re-reads the selected model's image capability (call when the screen resumes or the configured LLMs change). */
    fun recheckPhotoSupport() {
        launch {
            initJob.join()
            refreshPhotoSupport(_state.value.llm)
        }
    }

    /**
     * Enters branch-edit mode for a user message of the current session: the draft becomes its text and copies of its
     * photos (the unsent draft photos are discarded). Ignored while busy and for other messages.
     */
    fun startBranchEdit(messageId: Long) {
        val s = _state.value
        if (s.busy) return
        val m = s.messages.firstOrNull { it.id == messageId && it.role == "user" } ?: return
        val sid = session.value ?: return
        launch {
            val copies = runCatchingNonCancel { withContext(deps.ioDispatcher) { chats.copyAttachmentsForDraft(m.id) } } ?: return@launch
            if (_state.value.busy || session.value != sid) { copies.forEach(::discard); return@launch } // overtaken meanwhile
            val old = _state.value.draftPhotos
            _state.update { it.copy(draftText = m.text, draftPhotos = copies, branchFromMessageId = m.id, notice = null) }
            old.forEach(::discard)
        }
    }

    /** Leaves branch-edit mode: the draft is emptied and its photos (the copies) are discarded. Ignored while busy. */
    fun cancelBranchEdit() {
        val s = _state.value
        if (s.busy || s.branchFromMessageId == null) return
        _state.update { it.copy(draftText = "", draftPhotos = emptyList(), branchFromMessageId = null) }
        s.draftPhotos.forEach(::discard)
    }

    fun dismissNotice() = _state.update { it.copy(notice = null) }

    private fun discard(a: NewAttachment) {
        try { deps.photos.discard(a) } catch (_: Exception) { } // a leftover file is swept later
    }

    /**
     * Sends [text] alone (voice mode): no photos, and the draft (text and photos) is left untouched. No effect while
     * busy or for blank text.
     */
    fun send(text: String) {
        if (_state.value.busy && !_state.value.waiting) return
        val t = text.trim()
        if (t.isEmpty()) return
        startTurn(t, emptyList(), fromDraft = false)
    }

    /**
     * Sends the draft (text and/or photos). Photos with a model that takes no images are refused with
     * [ChatNotice.PHOTOS_UNSUPPORTED] and stay in the draft (the capability is re-checked when the turn starts, so a
     * stale cached flag puts the draft back instead of sending the photos as placeholders). The draft is cleared when the turn starts and put back
     * if the user message could not be stored. In branch-edit mode the current session is first branched at the
     * edited message and the screen switches to the branch (the original is left as it was); if that fails the
     * draft and the mode are kept.
     */
    fun send() {
        val s = _state.value
        if (s.busy && !(s.waiting && s.branchFromMessageId == null)) return // while the character is away more can be sent
        val t = s.draftText.trim()
        val photos = s.draftPhotos
        if (t.isEmpty() && photos.isEmpty()) return
        if (photos.isNotEmpty() && !s.photosSupported) {
            _state.update { it.copy(notice = ChatNotice.PHOTOS_UNSUPPORTED) }
            return
        }
        startTurn(t, photos, fromDraft = true, branchAt = s.branchFromMessageId)
    }

    /**
     * [fromDraft]: the message is the draft, which is cleared now and put back if the turn cannot start.
     * [branchAt]: the user message of the current session to branch at before sending.
     */
    private fun startTurn(t: String, photos: List<NewAttachment>, fromDraft: Boolean, branchAt: Long? = null) {
        if (_state.value.waiting) { addWhileWaiting(t, photos, fromDraft); return }
        _state.update {
            val base = it.copy(busy = true, error = null, streamingText = "", toolStatus = null)
            if (fromDraft) base.copy(draftText = "", draftPhotos = emptyList(), notice = null) else base
        }
        cancelRevert()
        retryTurn = null
        turnJob = launch {
            initJob.join()
            fun notStarted(message: String) {
                if (fromDraft) restoreDraft(t, photos)
                fail(null, ChatError(null, message, false))
            }
            val c = _state.value.character ?: return@launch notStarted(NO_CHARACTER)
            val sel = _state.value.llm ?: return@launch notStarted(NO_LLM)
            val imagesAllowed = refreshPhotoSupport(sel)
            if (photos.isNotEmpty() && !imagesAllowed) { // the cached flag was stale: never send photos as placeholders
                restoreDraft(t, photos)
                _state.update { it.copy(busy = false, notice = ChatNotice.PHOTOS_UNSUPPORTED) }
                return@launch
            }
            val (row, history) = try {
                if (branchAt != null) switchToBranch(branchAt)
                val row = ensureSession(c)
                // read BEFORE the new user message
                val history = withContext(deps.ioDispatcher) { chats.toHistory(row.id, imagesAllowed) }
                chats.append(row.id, "user", t, null, clock.instant(), attachments = photos)
                row to history
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                return@launch notStarted(SAVE_FAILED)
            } catch (_: Exception) {
                return@launch notStarted(SAVE_FAILED)
            }
            val delayed = try { deps.settings.delayedReplyEnabled.first() } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            if (delayed) {
                val delayMs = deps.replyDelayMillis().coerceIn(0, ChatDeps.MAX_REPLY_DELAY_MS)
                waitThenRun(Turn(row.id, c, history, ""), listOf(t), photos, sel, delayMs)
            } else {
                val images = if (imagesAllowed && photos.isNotEmpty()) withContext(deps.ioDispatcher) { chats.loadImages(photos) } else emptyList()
                runTurn(Turn(row.id, c, history, t, images, photos.size), sel)
            }
        }
    }

    /** A message sent while the character is away: it is stored now and answered together with the earlier ones. */
    private fun addWhileWaiting(t: String, photos: List<NewAttachment>, fromDraft: Boolean) {
        val w = waiting ?: return
        if (fromDraft) _state.update { it.copy(draftText = "", draftPhotos = emptyList(), notice = null) }
        launch {
            try {
                chats.append(w.base.sessionId, "user", t, null, clock.instant(), attachments = photos)
                if (waiting === w) { w.texts += t; w.photos += photos }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (fromDraft) restoreDraft(t, photos)
                _state.update { it.copy(error = ChatError(null, SAVE_FAILED, false)) }
            }
        }
    }

    /**
     * The character is away for [delayMs], then reads all [texts] (and [photos]) and answers them in one turn,
     * online. [base] carries the session, the character and the history from before the first message.
     */
    private suspend fun waitThenRun(base: Turn, texts: List<String>, photos: List<NewAttachment>, sel: LlmSelection, delayMs: Long) = tracked(base.sessionId) {
        val w = Waiting(base, texts.toMutableList(), photos.toMutableList())
        waiting = w
        onlineJob?.cancel()
        // The wait is recorded first, so a restart keeps the remaining time; a left-behind wait is not restored (only the shown one is).
        runCatchingNonCancel { deps.settings.putPendingReply(PendingReply(base.sessionId, clock.millis() + delayMs)) }
        _state.update { it.copy(waiting = true, online = false) }
        delay(delayMs)
        runCatchingNonCancel { deps.settings.removePendingReply(base.sessionId) }
        if (!w.detached) _state.update { it.copy(waiting = false, online = true) }
        val imagesAllowed = w.photos.isNotEmpty() && refreshPhotoSupport(sel)
        val images = if (imagesAllowed) withContext(deps.ioDispatcher) { chats.loadImages(w.photos) } else emptyList()
        val text = w.texts.filter { it.isNotBlank() }.joinToString("\n")
        val detached = w.detached // read last: the conversation may have been left while the photos loaded
        if (waiting === w) waiting = null
        runTurn(Turn(base.sessionId, base.character, base.history, text, images, w.photos.size), sel, detached)
    }

    /** Counts the waits and turns in flight (also detached ones) so [ChatUiState.working] keeps the process alive. */
    private var inFlight = 0
    private suspend fun <T> tracked(sessionId: Long, block: suspend () -> T): T {
        inFlight++
        deps.turns.begin(sessionId)
        _state.update { it.copy(working = true) }
        try {
            return block()
        } finally {
            deps.turns.end(sessionId)
            inFlight--
            if (inFlight == 0) _state.update { it.copy(working = false) }
        }
    }

    /** The character stays online for a while after answering, then goes offline. */
    private fun offlineSoon() {
        if (!_state.value.online) return
        onlineJob?.cancel()
        onlineJob = launch {
            delay(ONLINE_AFTER_REPLY_MS)
            _state.update { it.copy(online = false) }
        }
    }

    /** Puts an unsent message back into the draft unless the user has started a new one meanwhile. */
    private fun restoreDraft(text: String, photos: List<NewAttachment>) {
        var restored = false
        _state.update {
            restored = it.draftText.isEmpty() && it.draftPhotos.isEmpty()
            if (restored) it.copy(draftText = text, draftPhotos = photos) else it
        }
        if (!restored) photos.forEach(::discard)
    }

    /** Re-runs the failed turn (same user text, photos and history) without storing the user message again. */
    fun retry() = rerun { it }

    /** Re-runs the failed turn with every image (this turn's and the history's) replaced by a "[写真N枚]" placeholder. */
    fun retryWithoutPhotos() = rerun { it.withoutImages() }

    private fun rerun(transform: (Turn) -> Turn) {
        val turn = retryTurn ?: return
        if (_state.value.busy || session.value != turn.sessionId) return
        val sel = _state.value.llm ?: return
        retryTurn = null
        _state.update { it.copy(busy = true, error = null, streamingText = "", toolStatus = null) }
        cancelRevert()
        val next = transform(turn)
        turnJob = launch { runTurn(next, sel) }
    }

    /** Branches the current session at [messageId] and follows the branch; the first send there skips the gap rule. */
    private suspend fun switchToBranch(messageId: Long) {
        val source = requireNotNull(session.value) { "No session to branch" }
        val now = clock.instant()
        val row = withContext(deps.ioDispatcher) { chats.branch(source, messageId, now) } // copies photo files
        session.value = row.id
        skipGapOnce = true
        _state.update { it.copy(sessionId = row.id, branchFromMessageId = null) }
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

    /** [detached]: the conversation was left during the wait, so the screen is not followed. */
    private suspend fun runTurn(turn: Turn, sel: LlmSelection, detached: Boolean = false) = tracked(turn.sessionId) { runTurnTracked(turn, sel, detached) }

    private suspend fun runTurnTracked(turn: Turn, sel: LlmSelection, detached: Boolean) {
        val engine = deps.engineFactory({ deps.clientFor(sel) }, deps.tools, deps.notionDatabaseId)
        var terminal: ChatEvent? = null
        if (!detached) {
            activeTurn = turn
            onlineJob?.cancel() // she reads the message now: online until 30 s after the reply
            _state.update { it.copy(typing = true, online = true) }
        }
        try {
            // A turn that never ends would leave `busy` set and swallow every later send: give up after TURN_TIMEOUT_MS.
            withTimeoutOrNull(TURN_TIMEOUT_MS) {
                engine.send(turn.character, turn.history, turn.llmText, sel.model, turn.images).flowOn(deps.ioDispatcher).collect { ev ->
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
            is ChatEvent.Failed -> if (activeTurn === turn) fail(turn, errorFor(turn, t.error)) else _backgroundReplies.tryEmit(VoiceReply.Failed)
            else -> if (activeTurn === turn) fail(turn, ChatError(null, INTERRUPTED, true)) else _backgroundReplies.tryEmit(VoiceReply.Failed)
        }
        if (activeTurn === turn) activeTurn = null
    }

    /** A rejected payload (400/413/422, not a key problem) for a request with images: the model may not take images. */
    private fun errorFor(turn: Turn, e: LlmException): ChatError =
        if (e.httpCode in PAYLOAD_REJECTED && e.kind == LlmErrorKind.OTHER && turn.sendsImages) {
            ChatError(e.kind, PHOTOS_MAYBE_UNSUPPORTED, canRetry = true, canRetryWithoutPhotos = true)
        } else {
            ChatError(e.kind, e.message ?: INTERRUPTED, true)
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
            if (reply.isNotBlank()) _backgroundReplies.tryEmit(VoiceReply.Reply(reply))
            return
        }
        _state.update { it.copy(busy = false, typing = false, streamingText = "", toolStatus = null, error = null) }
        offlineSoon()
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
                deps.recorder.onTurnComplete(row, name, label, turn.memoryText, reply, now)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // best effort by contract
            }
        }
    }

    private fun fail(turn: Turn?, error: ChatError) {
        retryTurn = turn?.takeIf { error.canRetry }
        _state.update { it.copy(busy = false, typing = false, streamingText = "", toolStatus = null, error = error) }
        offlineSoon()
        _voiceReplies.tryEmit(VoiceReply.Failed)
        turn?.let { scheduleRevert(it.character) }
    }

    // ---- sessions / switching ------------------------------------------------------------------------------

    private fun resetConversation() {
        if (activeTurn != null) { // a turn in flight finishes in the background and is saved to its session
            activeTurn = null
            _voiceReplies.tryEmit(VoiceReply.Failed) // its reply will not reach the screen: voice mode must not wait for it
        }
        else if (waiting != null) { // the character is still away: the wait goes on and the reply is saved to its session
            waiting?.detached = true
            waiting = null
            _voiceReplies.tryEmit(VoiceReply.Failed)
        }
        else turnJob?.cancel() // not started yet: nothing to keep
        turnJob = null
        neutralNow()
        retryTurn = null
        skipGapOnce = false
        session.value = null
        val unsent = _state.value.draftPhotos
        _state.update {
            // A branch edit belongs to the conversation being left: its text goes too.
            val text = if (it.branchFromMessageId != null) "" else it.draftText
            it.copy(sessionId = null, streamingText = "", toolStatus = null, error = null, busy = false, waiting = false, typing = false, online = false, draftPhotos = emptyList(), notice = null,
                draftText = text, branchFromMessageId = null)
        }
        unsent.forEach(::discard)
    }

    override fun onCleared() {
        _state.value.draftPhotos.forEach(::discard) // unsent photos would otherwise wait for the orphan sweep
    }

    fun newConversation() = resetConversation()

    /**
     * A new conversation with [characterId]; null keeps the current character. Switching to another character already
     * starts a new session, and [switchCharacter] does nothing for the current one, hence the explicit reset.
     */
    fun startConversationWith(characterId: Long?) {
        if (characterId == null) return newConversation()
        launch {
            initJob.join()
            if (_state.value.character?.id == characterId) newConversation() else switchCharacter(characterId)
        }
    }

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
        const val ONLINE_AFTER_REPLY_MS = 30_000L
        const val INTERRUPTED = "応答が途中で終了しました"
        const val SAVE_FAILED = "メッセージを保存できませんでした"
        /** = strings.xml chat_photos_maybe_unsupported. */
        const val PHOTOS_MAYBE_UNSUPPORTED = "いまのモデルは画像に対応していないかもしれません"
        /** HTTP codes that, for a request with images, suggest the model does not take them. */
        private val PAYLOAD_REJECTED = setOf(400, 413, 422)
        /** Photos per message. */
        const val MAX_PHOTOS = 4
        private const val KEY_DRAFT_TEXT = "chat.draftText"
        private const val KEY_BRANCH_FROM = "chat.branchFromMessageId"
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
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        require(modelClass.isAssignableFrom(ChatViewModel::class.java)) { "Unknown ViewModel $modelClass" }
        // The activity supplies a saved-state owner (process death); a bare ViewModelProvider gets a fresh handle.
        val saved = if (extras[SAVED_STATE_REGISTRY_OWNER_KEY] != null && extras[VIEW_MODEL_STORE_OWNER_KEY] != null) {
            extras.createSavedStateHandle()
        } else SavedStateHandle()
        return ChatViewModel(deps, clock, dispatcher, saved) as T
    }
}
