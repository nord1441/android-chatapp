package uk.nordtek.characterchat.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** Android SpeechRecognizer in Japanese; listens again by itself after every result. Main thread only. */
class AndroidSpeechInput(private val context: Context) : SpeechInput {
    companion object {
        private const val RESTART_DELAY_MS = 300L
        private val BEEP_STREAMS = intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)

        fun isAvailable(context: Context): Boolean = SpeechRecognizer.isRecognitionAvailable(context)
    }

    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mutedByUs = mutableListOf<Int>()
    private var recognizer: SpeechRecognizer? = null
    private var callback: ((SpeechEvent) -> Unit)? = null
    private var active = false

    private val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }

    override fun start(onEvent: (SpeechEvent) -> Unit) {
        callback = onEvent
        active = true
        muteBeeps()
        listen()
    }

    override fun stop() {
        active = false
        callback = null
        main.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        unmuteBeeps()
    }

    private fun listen() {
        if (!active) return
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        r.startListening(intent)
    }

    /** Schedules the next listen first, then reports [event]; the receiver may [stop], which cancels the restart. */
    private fun deliver(event: SpeechEvent?) {
        if (!active) return
        main.postDelayed({ listen() }, RESTART_DELAY_MS)
        if (event != null) callback?.invoke(event)
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            deliver(if (best.isNullOrBlank()) SpeechEvent.NoSpeech else SpeechEvent.Result(best))
        }

        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> deliver(SpeechEvent.NoSpeech)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> deliver(null) // retry quietly
                else -> if (active) callback?.invoke(SpeechEvent.Failed)
            }
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /** Best effort: the recognizer beeps on every restart. Never fails the conversation. */
    private fun muteBeeps() {
        for (stream in BEEP_STREAMS) {
            try {
                if (!audio.isStreamMute(stream)) {
                    audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                    mutedByUs += stream
                }
            } catch (_: RuntimeException) {
                // e.g. Do Not Disturb policy forbids it
            }
        }
    }

    private fun unmuteBeeps() {
        for (stream in mutedByUs) {
            try {
                audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: RuntimeException) {
            }
        }
        mutedByUs.clear()
    }
}
