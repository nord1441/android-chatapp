package uk.nordtek.characterchat.voice

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale

private const val SENTENCE_ENDS = "。！？!?\n"

/** Splits [text] into pieces of at most [maxLen] chars, preferring to cut after a sentence end. Blank text -> no pieces. */
internal fun splitForSpeech(text: String, maxLen: Int): List<String> {
    if (text.isBlank()) return emptyList()
    val out = mutableListOf<String>()
    var rest = text
    while (rest.length > maxLen) {
        val cut = rest.take(maxLen).indexOfLast { it in SENTENCE_ENDS }.let { if (it < 0) maxLen else it + 1 }
        out += rest.take(cut)
        rest = rest.drop(cut)
    }
    if (rest.isNotBlank()) out += rest
    return out
}

/** Android TextToSpeech in Japanese. Build, then [awaitReady]; call [shutdown] when done. Main thread. */
class AndroidSpeechOutput(context: Context, private val pitch: Float = 1f, private val rate: Float = 1f) : SpeechOutput {
    private val main = Handler(Looper.getMainLooper())
    private val ready = CompletableDeferred<Boolean>()
    private var tts: TextToSpeech? = null
    private var batch = 0
    private var pendingDone: ((Boolean) -> Unit)? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            val engine = tts
            val ok = status == TextToSpeech.SUCCESS && engine != null &&
                engine.setLanguage(Locale.JAPANESE).let { it != TextToSpeech.LANG_MISSING_DATA && it != TextToSpeech.LANG_NOT_SUPPORTED }
            if (ok) {
                engine!!.setOnUtteranceProgressListener(listener)
                engine.setPitch(pitch)
                engine.setSpeechRate(rate)
            }
            ready.complete(ok)
        }
    }

    /** True when the engine started and has a Japanese voice. */
    suspend fun awaitReady(): Boolean = ready.await()

    override fun speak(text: String, onDone: (Boolean) -> Unit) {
        val engine = tts
        val chunks = splitForSpeech(text, minOf(TextToSpeech.getMaxSpeechInputLength(), 1000))
        if (engine == null) { onDone(false); return }
        if (chunks.isEmpty()) { onDone(true); return }
        val id = ++batch
        pendingDone = onDone
        chunks.forEachIndexed { i, chunk ->
            val last = i == chunks.lastIndex
            val result = engine.speak(chunk, TextToSpeech.QUEUE_ADD, Bundle(), "v$id-${if (last) "last" else i}")
            if (result != TextToSpeech.SUCCESS) { finish(id, false); return }
        }
    }

    override fun stop() {
        pendingDone = null
        tts?.stop()
    }

    fun shutdown() {
        pendingDone = null
        tts?.shutdown()
        tts = null
    }

    private fun finish(id: Int, ok: Boolean) {
        if (id != batch) return
        val done = pendingDone ?: return
        pendingDone = null
        tts?.stop()
        done(ok)
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit
        override fun onDone(utteranceId: String?) { if (utteranceId?.endsWith("-last") == true) post(utteranceId, true) }
        @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { post(utteranceId, false) }
        override fun onError(utteranceId: String?, errorCode: Int) { post(utteranceId, false) }

        private fun post(utteranceId: String?, ok: Boolean) {
            val id = utteranceId?.removePrefix("v")?.substringBefore('-')?.toIntOrNull() ?: return
            main.post { finish(id, ok) }
        }
    }
}
