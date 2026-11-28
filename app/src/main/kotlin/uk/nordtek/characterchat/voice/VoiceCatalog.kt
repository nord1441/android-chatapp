package uk.nordtek.characterchat.voice

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import uk.nordtek.characterchat.data.VoiceChoice

/** An installed speech engine; [label] is the name it shows to the user. */
data class TtsEngine(val packageName: String, val label: String)

/** The speech engines installed on this device, by label. */
fun installedTtsEngines(context: Context): List<TtsEngine> {
    val pm = context.packageManager
    return pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        .mapNotNull { info -> info.serviceInfo?.let { TtsEngine(it.packageName, info.loadLabel(pm).toString()) } }
        .distinctBy { it.packageName }
        .sortedBy { it.label }
}

/** The Japanese voices that work offline right now (no network, data installed), by name. */
internal fun usableJapaneseVoices(voices: Collection<Voice>?): List<Voice> = voices.orEmpty()
    .filter {
        it.locale.language in setOf("ja", "jpn") && !it.isNetworkConnectionRequired &&
            it.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
    }
    .sortedBy { it.name }

/** What to try, in order: the saved choice, then the device default. A missing engine's voice is not tried elsewhere. */
internal fun connectionAttempts(saved: VoiceChoice, installed: Set<String>): List<VoiceChoice> = when (saved.engine) {
    null -> listOf(saved)
    in installed -> listOf(saved, VoiceChoice())
    else -> listOf(VoiceChoice())
}
