package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.data.VoiceRange

/** Pitch and speed of the spoken reply (1 = normal). Stateless; [onPreview] speaks a sample with the current values. */
@Composable
fun VoiceSettingsContent(
    pitch: Float,
    rate: Float,
    onPitch: (Float) -> Unit,
    onRate: (Float) -> Unit,
    onPreview: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SettingsScaffold(stringResource(R.string.settings_item_voice), onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            LabeledSlider(stringResource(R.string.voice_pitch), pitch, onPitch)
            LabeledSlider(stringResource(R.string.voice_rate), rate, onRate)
            Button(onClick = onPreview, modifier = Modifier.padding(top = 16.dp).sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.voice_preview))
            }
        }
    }
}

@Composable
private fun LabeledSlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Text("$label  ${"%.1f".format(value)}×", modifier = Modifier.padding(top = 8.dp))
    Slider(
        value = value,
        onValueChange = onChange,
        valueRange = VoiceRange.MIN..VoiceRange.MAX,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
    )
}
