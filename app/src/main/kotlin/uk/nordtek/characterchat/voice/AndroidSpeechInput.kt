package uk.nordtek.characterchat.voice

import android.content.Context
import android.content.Intent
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

        fun isAvailable(context: Context): Boolean = SpeechRecognizer.isRecognitionAvailable(context)
    }

    private val main = Handler(Looper.getMainLooper())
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
        listen()
    }

    override fun stop() {
        active = false
        callback = null
        main.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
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
        main.removeCallbacksAndMessages(null) // one pending restart at most, whatever the recognizer sends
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
}
