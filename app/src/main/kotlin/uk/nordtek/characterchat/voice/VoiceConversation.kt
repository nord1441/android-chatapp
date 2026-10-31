package uk.nordtek.characterchat.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.ui.VoiceReply

sealed interface SpeechEvent {
    data class Result(val text: String) : SpeechEvent
    data object NoSpeech : SpeechEvent
    data object Failed : SpeechEvent
}

/** Listens until [stop]: after each event it listens again by itself. All calls on the main thread. */
interface SpeechInput {
    fun start(onEvent: (SpeechEvent) -> Unit)
    fun stop()
}

/** [onDone] is called once when speaking ended: true = spoken, false = it failed. Not called after [stop]. */
interface SpeechOutput {
    fun speak(text: String, onDone: (success: Boolean) -> Unit)
    fun stop()
}

enum class Cue { START, SENT, END }

fun interface Cues {
    fun play(cue: Cue)
}

interface VoiceChatPort {
    /** False when the chat cannot take a message now (a turn is running); nothing was sent then. */
    fun trySend(text: String): Boolean
    val replies: Flow<VoiceReply>
}

enum class VoiceEnd { KEYWORD, IDLE, ERROR }

/**
 * Hands-free conversation: listen -> "どうぞ" sends -> wait for the reply -> speak it -> listen again, until "以上",
 * an error, or [idleTimeoutMs] without anything said. The mic is off while waiting and speaking. Not thread-safe:
 * call and deliver callbacks on one thread (the main thread).
 */
class VoiceConversation(
    private val scope: CoroutineScope,
    private val input: SpeechInput,
    private val output: SpeechOutput,
    private val cues: Cues,
    private val chat: VoiceChatPort,
    private val onEnded: (VoiceEnd) -> Unit,
    private val idleTimeoutMs: Long = 60_000,
) {
    private enum class State { IDLE, LISTENING, WAITING_REPLY, SPEAKING, ENDED }

    private var state = State.IDLE
    private val buffer = StringBuilder()
    private var idleJob: Job? = null
    private var repliesJob: Job? = null

    fun start() {
        if (state != State.IDLE) return
        repliesJob = scope.launch { chat.replies.collect(::onReply) }
        cues.play(Cue.START)
        listen()
    }

    /** Ends without a cue or [onEnded] (the owner is going away). */
    fun stop() {
        if (state == State.ENDED) return
        shutDown()
    }

    private fun listen() {
        state = State.LISTENING
        input.start(::onSpeech)
        armIdleTimer()
    }

    private fun armIdleTimer() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(idleTimeoutMs)
            end(VoiceEnd.IDLE)
        }
    }

    private fun onSpeech(event: SpeechEvent) {
        if (state != State.LISTENING) return
        when (event) {
            SpeechEvent.NoSpeech -> Unit
            SpeechEvent.Failed -> end(VoiceEnd.ERROR)
            is SpeechEvent.Result -> {
                if (event.text.isBlank()) return
                armIdleTimer()
                val parsed = parseUtterance(event.text)
                when (parsed.keyword) {
                    VoiceKeyword.END -> end(VoiceEnd.KEYWORD)
                    VoiceKeyword.SEND -> { buffer.append(parsed.text); trySend() }
                    null -> buffer.append(parsed.text)
                }
            }
        }
    }

    private fun trySend() {
        if (buffer.isEmpty() || !chat.trySend(buffer.toString())) return
        buffer.setLength(0)
        idleJob?.cancel()
        state = State.WAITING_REPLY
        input.stop()
        cues.play(Cue.SENT)
    }

    private fun onReply(reply: VoiceReply) {
        if (state != State.WAITING_REPLY) return
        when (reply) {
            VoiceReply.Failed -> end(VoiceEnd.ERROR)
            is VoiceReply.Reply -> if (reply.text.isBlank()) listen() else {
                state = State.SPEAKING
                output.speak(reply.text) { ok ->
                    if (state == State.SPEAKING) { if (ok) listen() else end(VoiceEnd.ERROR) }
                }
            }
        }
    }

    private fun end(reason: VoiceEnd) {
        if (state == State.ENDED) return
        shutDown()
        cues.play(Cue.END)
        onEnded(reason)
    }

    private fun shutDown() {
        state = State.ENDED
        idleJob?.cancel()
        repliesJob?.cancel()
        input.stop()
        output.stop()
    }
}
