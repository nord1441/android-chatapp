package uk.nordtek.characterchat.voice

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.data.SettingsStore
import uk.nordtek.characterchat.ui.VoiceReply

/** The Android pieces of one voice session; [release] frees the mic, the speech engine and the tone generator. */
class VoiceParts(val input: SpeechInput, val output: SpeechOutput, val cues: Cues, val release: () -> Unit)

/** Adapts the chat screen's view model; a message is refused while a turn is running. */
class ChatVoicePort(
    private val isBusy: () -> Boolean,
    private val send: (String) -> Unit,
    override val replies: Flow<VoiceReply>,
) : VoiceChatPort {
    override fun trySend(text: String): Boolean {
        if (isBusy()) return false
        send(text)
        return true
    }
}

/** Builds the real recognizer / text-to-speech / tones; null when this device cannot do Japanese voice chat. */
class AndroidVoicePartsFactory(private val context: Context, private val settings: SettingsStore) {
    suspend fun create(): VoiceParts? {
        if (!AndroidSpeechInput.isAvailable(context)) return null
        val output = AndroidSpeechOutput(
            context, settings.voicePitch.first(), settings.voiceRate.first(), settings.voiceChoice.first(),
        )
        val ready = try {
            withTimeoutOrNull(READY_TIMEOUT_MS) { output.awaitReady() } == true
        } catch (e: CancellationException) {
            output.shutdown() // begin() was superseded while the engine was starting
            throw e
        }
        if (!ready) {
            output.shutdown()
            return null
        }
        val input = AndroidSpeechInput(context)
        val cues = ToneCues()
        return VoiceParts(input, output, cues, release = { input.stop(); output.shutdown(); cues.release() })
    }

    private companion object {
        const val READY_TIMEOUT_MS = 9_000L // room for a silent saved engine, then the default
    }
}

/**
 * Owns the running [VoiceConversation] so a screen rotation does not end it. [begin] always starts from scratch;
 * [end] and clearing release the mic.
 */
class VoiceViewModel(
    private val isEnabled: suspend () -> Boolean,
    private val chat: VoiceChatPort,
    private val partsFactory: suspend () -> VoiceParts?,
    private val keepAlive: KeepAlive = KeepAlive.None,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel() {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private val _notice = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    /** A `@StringRes` to show to the user (voice mode could not start). */
    val notice: SharedFlow<Int> = _notice

    private var beginJob: Job? = null
    private var conversation: VoiceConversation? = null
    private var parts: VoiceParts? = null

    /** [ignoreSetting] = the user asked by hand (mic button), so the start-up switch does not apply. */
    fun begin(ignoreSetting: Boolean = false) {
        stopCurrent()
        beginJob = viewModelScope.launch(dispatcher) {
            if (!ignoreSetting && !isEnabled()) return@launch
            val made = partsFactory()
            if (!isActive) { made?.release?.invoke(); return@launch }
            if (made == null) { _notice.tryEmit(R.string.voice_unavailable); return@launch }
            parts = made
            val scope = CoroutineScope(viewModelScope.coroutineContext + dispatcher)
            val c = VoiceConversation(scope, made.input, made.output, made.cues, chat, onEnded = { finished() })
            conversation = c
            _active.value = true
            keepAlive.start { end() }
            c.start()
        }
    }

    fun end() = stopCurrent()

    private fun finished() {
        conversation = null
        releaseParts()
        keepAlive.stop()
        _active.value = false
    }

    private fun stopCurrent() {
        beginJob?.cancel()
        beginJob = null
        conversation?.stop()
        conversation = null
        releaseParts()
        keepAlive.stop()
        _active.value = false
    }

    private fun releaseParts() {
        parts?.release?.invoke()
        parts = null
    }

    override fun onCleared() = stopCurrent()
}
