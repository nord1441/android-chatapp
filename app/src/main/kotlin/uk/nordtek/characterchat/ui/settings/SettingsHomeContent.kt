package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.data.HistoryTransparency
import kotlin.math.roundToInt

/** The settings list. Stateless: [onOpen] receives the tapped route. */
@Composable
fun SettingsHomeContent(
    onOpen: (SettingsRoute) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenGuide: () -> Unit = {},
    voiceModeEnabled: Boolean = false,
    onVoiceModeChange: (Boolean) -> Unit = {},
    delayedReplyEnabled: Boolean = false,
    onDelayedReplyChange: (Boolean) -> Unit = {},
    historyTransparency: Float = HistoryTransparency.DEFAULT,
    onHistoryTransparencyChange: (Float) -> Unit = {},
) {
    SettingsScaffold(stringResource(R.string.settings_title), onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .clickable(onClickLabel = null, onClick = onOpenGuide)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) { Text(stringResource(R.string.settings_item_guide)) }
            HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(value = voiceModeEnabled, role = Role.Switch, onValueChange = onVoiceModeChange)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_voice_mode), Modifier.weight(1f))
                Switch(checked = voiceModeEnabled, onCheckedChange = null)
            }
            HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(value = delayedReplyEnabled, role = Role.Switch, onValueChange = onDelayedReplyChange)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_delayed_reply), Modifier.weight(1f))
                Switch(checked = delayedReplyEnabled, onCheckedChange = null)
            }
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.settings_history_transparency, (historyTransparency * 100).roundToInt()))
                Slider(
                    value = historyTransparency,
                    onValueChange = onHistoryTransparencyChange,
                    valueRange = 0f..HistoryTransparency.MAX,
                )
            }
            HorizontalDivider()
            SettingsRoute.entries.filter { it != SettingsRoute.Home && it != SettingsRoute.BackupRestore }.forEach { r ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .clickable(onClickLabel = null, onClick = { onOpen(r) })
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) { Text(stringResource(r.titleRes!!)) }
                HorizontalDivider()
            }
        }
    }
}
