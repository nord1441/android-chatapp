package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.data.VoiceChoice
import uk.nordtek.characterchat.voice.AndroidSpeechOutput
import uk.nordtek.characterchat.voice.installedTtsEngines

/** [saved] as the screen shows it: what cannot be used now reads as the device default. [engines] = usable engines. */
internal fun shownChoice(saved: VoiceChoice, engines: Set<String>, voices: List<String>): VoiceChoice {
    val engine = saved.engine?.takeIf { it in engines }
    return VoiceChoice(engine, saved.voice?.takeIf { engine == saved.engine && it in voices })
}

/** What to save when [picked] is chosen as the engine; null = it is the saved one, so keep its voice. */
internal fun engineChange(saved: VoiceChoice, picked: String?): VoiceChoice? =
    if (picked == saved.engine) null else VoiceChoice(picked)

/** Wires the pickers and sliders to the settings store; the preview speaks a sample with the values on screen. */
@Composable
fun VoiceSettingsScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    var pitch by remember { mutableFloatStateOf(1f) }
    var rate by remember { mutableFloatStateOf(1f) }
    var choice by remember { mutableStateOf<VoiceChoice?>(null) }
    var voices by remember { mutableStateOf(emptyList<String>()) }
    var failedEngine by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(container) {
        choice = container.settings.voiceChoice.first()
        pitch = container.settings.voicePitch.first()
        rate = container.settings.voiceRate.first()
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sample = stringResource(R.string.voice_sample)
    val engines = remember { installedTtsEngines(context) }
    val loaded = choice != null
    val savedEngine = choice?.engine
    // The voices belong to an engine, so they are read again whenever it changes.
    LaunchedEffect(loaded, savedEngine) {
        voices = emptyList()
        failedEngine = null
        if (!loaded) return@LaunchedEffect
        val probe = AndroidSpeechOutput(context, choice = VoiceChoice(savedEngine))
        try {
            val ready = probe.awaitReady()
            if (!ready || probe.connectedEngine != savedEngine) failedEngine = savedEngine
            if (ready) voices = probe.voiceNames()
        } finally {
            probe.shutdown()
        }
    }
    val usable = engines.map { it.packageName }.filter { it != failedEngine }.toSet()
    val shown = shownChoice(choice ?: VoiceChoice(), usable, voices)
    fun save(next: VoiceChoice) {
        choice = next
        container.appScope.launch { container.settings.setVoiceChoice(next) }
    }
    VoiceSettingsContent(
        pitch = pitch,
        rate = rate,
        onPitch = { pitch = it; container.appScope.launch { container.settings.setVoicePitch(it) } },
        onRate = { rate = it; container.appScope.launch { container.settings.setVoiceRate(it) } },
        onPreview = {
            scope.launch {
                val out = AndroidSpeechOutput(context, pitch, rate, choice ?: VoiceChoice())
                if (out.awaitReady()) out.speak(sample) { out.shutdown() } else out.shutdown()
            }
        },
        onBack = onBack,
        modifier = modifier,
        engines = engines,
        engine = shown.engine,
        voices = voices,
        voice = shown.voice,
        // Compared with the saved engine, so picking the default also replaces an unusable one.
        onEngine = { picked -> engineChange(choice ?: VoiceChoice(), picked)?.let { save(it) } },
        onVoice = { save(VoiceChoice(shown.engine, it)) },
    )
}
