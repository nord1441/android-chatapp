package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.data.VoiceRange
import uk.nordtek.characterchat.voice.TtsEngine

/**
 * Engine, voice, pitch and speed (1 = normal) of the spoken reply; a null [engine] or [voice] is the device default.
 * Stateless apart from the open menus; [onPreview] speaks a sample with the current values.
 */
@Composable
fun VoiceSettingsContent(
    pitch: Float,
    rate: Float,
    onPitch: (Float) -> Unit,
    onRate: (Float) -> Unit,
    onPreview: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    engines: List<TtsEngine> = emptyList(),
    engine: String? = null,
    voices: List<String> = emptyList(),
    voice: String? = null,
    onEngine: (String?) -> Unit = {},
    onVoice: (String?) -> Unit = {},
) {
    SettingsScaffold(stringResource(R.string.settings_item_voice), onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            val deviceDefault = stringResource(R.string.voice_device_default)
            Picker(
                label = stringResource(R.string.voice_engine, engines.firstOrNull { it.packageName == engine }?.label ?: deviceDefault),
                options = listOf<Pair<String?, String>>(null to deviceDefault) + engines.map { it.packageName to it.label },
                onPick = onEngine,
            )
            Picker(
                label = stringResource(R.string.voice_name, voice ?: deviceDefault),
                options = listOf<Pair<String?, String>>(null to deviceDefault) + voices.map { it to it },
                onPick = onVoice,
            )
            LabeledSlider(stringResource(R.string.voice_pitch), pitch, onPitch)
            LabeledSlider(stringResource(R.string.voice_rate), rate, onRate)
            Button(onClick = onPreview, modifier = Modifier.padding(top = 16.dp).sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.voice_preview))
            }
        }
    }
}

/** A button showing the current choice; tapping it opens a (scrollable) menu of [options] as value to text. */
@Composable
private fun Picker(label: String, options: List<Pair<String?, String>>, onPick: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(bottom = 8.dp)) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
            Text(label)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onPick(value) })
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
