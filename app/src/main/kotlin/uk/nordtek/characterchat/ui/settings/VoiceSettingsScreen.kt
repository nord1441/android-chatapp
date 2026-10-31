package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import uk.nordtek.characterchat.voice.AndroidSpeechOutput

/** Wires the sliders to the settings store; the preview speaks a sample with the slider values (not yet saved ones). */
@Composable
fun VoiceSettingsScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    var pitch by remember { mutableFloatStateOf(1f) }
    var rate by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(container) {
        pitch = container.settings.voicePitch.first()
        rate = container.settings.voiceRate.first()
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sample = stringResource(R.string.voice_sample)
    VoiceSettingsContent(
        pitch = pitch,
        rate = rate,
        onPitch = { pitch = it; container.appScope.launch { container.settings.setVoicePitch(it) } },
        onRate = { rate = it; container.appScope.launch { container.settings.setVoiceRate(it) } },
        onPreview = {
            scope.launch {
                val out = AndroidSpeechOutput(context, pitch, rate)
                if (out.awaitReady()) out.speak(sample) { out.shutdown() } else out.shutdown()
            }
        },
        onBack = onBack,
        modifier = modifier,
    )
}
