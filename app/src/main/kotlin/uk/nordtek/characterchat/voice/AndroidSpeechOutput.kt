package uk.nordtek.characterchat.voice

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale
import uk.nordtek.characterchat.data.VoiceChoice

/** How long an engine with another one left to try may take to start. */
private const val CONNECT_TIMEOUT_MS = 4_000L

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

/**
 * Android TextToSpeech in Japanese with the chosen engine and voice, falling back to the device default when they
 * cannot be used. Build, then [awaitReady]; call [shutdown] when done. Main thread.
 */
class AndroidSpeechOutput(
    context: Context,
    private val pitch: Float = 1f,
    private val rate: Float = 1f,
    choice: VoiceChoice = VoiceChoice(),
    installed: Set<String> = installedTtsEngines(context).map { it.packageName }.toSet(),
) : SpeechOutput {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val ready = CompletableDeferred<Boolean>()
    private val attempts = connectionAttempts(choice, installed)
    private var tts: TextToSpeech? = null
    private var closed = false
    private var current = 0
    private var batch = 0
    private var pendingDone: ((Boolean) -> Unit)? = null

    /** The engine asked for by the connection in use (null = the device default). Valid once [awaitReady] is true. */
    var connectedEngine: String? = null
        private set

    init {
        connect(0)
    }

    private fun connect(index: Int) {
        current = index
        val attempt = attempts.getOrNull(index)
        if (attempt == null) { ready.complete(false); return }
        // Posted: the engine may report inside the constructor, before [tts] is assigned.
        tts = TextToSpeech(app, { status -> main.post { onInit(index, attempt, status) } }, attempt.engine)
        if (index < attempts.lastIndex) {
            main.postDelayed({ if (isAwaiting(index)) giveUp(index) }, CONNECT_TIMEOUT_MS)
        }
    }

    /** False once the answer of attempt [index] no longer matters (answered, replaced or shut down). */
    private fun isAwaiting(index: Int): Boolean = !closed && !ready.isCompleted && index == current

    private fun giveUp(index: Int) {
        tts?.shutdown()
        tts = null
        connect(index + 1)
    }

    private fun onInit(index: Int, attempt: VoiceChoice, status: Int) {
        if (!isAwaiting(index)) return
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS || !engine.speaksJapanese()) {
            giveUp(index)
            return
        }
        attempt.voice?.let { engine.useVoice(it) }
        engine.setOnUtteranceProgressListener(listener)
        engine.setPitch(pitch)
        engine.setSpeechRate(rate)
        connectedEngine = attempt.engine
        ready.complete(true)
    }

    private fun TextToSpeech.speaksJapanese(): Boolean =
        setLanguage(Locale.JAPANESE).let { it != TextToSpeech.LANG_MISSING_DATA && it != TextToSpeech.LANG_NOT_SUPPORTED }

    /** Keeps the engine's own Japanese voice when [name] is not usable. */
    private fun TextToSpeech.useVoice(name: String) {
        val wanted = usableJapaneseVoices(voicesOrNull()).firstOrNull { it.name == name } ?: return
        if (setVoice(wanted) != TextToSpeech.SUCCESS) setLanguage(Locale.JAPANESE)
    }

    /** Some engines throw instead of listing their voices. */
    private fun TextToSpeech.voicesOrNull(): Set<Voice>? = try { voices } catch (_: RuntimeException) { null }

    /** Names of the connected engine's usable Japanese voices. */
    fun voiceNames(): List<String> = usableJapaneseVoices(tts?.voicesOrNull()).map { it.name }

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
        closed = true
        ready.complete(false)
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
