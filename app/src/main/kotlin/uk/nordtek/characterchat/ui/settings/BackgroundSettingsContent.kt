package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.background.BackgroundType
import java.io.File

data class BackgroundSettingsCallbacks(
    val onBack: () -> Unit = {},
    val onPick: () -> Unit = {},
    val onReset: () -> Unit = {},
)

/** Stateless background screen: current background (file name + image / video), pick, reset to the default. */
@Composable
fun BackgroundSettingsContent(state: BackgroundSettingsState, cb: BackgroundSettingsCallbacks, modifier: Modifier = Modifier) {
    SettingsScaffold(stringResource(R.string.background_title), cb.onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.background_current), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    val cur = state.current
                    if (cur == null) {
                        Text(stringResource(R.string.background_none), style = MaterialTheme.typography.bodyLarge)
                    } else {
                        Text(File(cur.path).name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            stringResource(if (cur.type == BackgroundType.VIDEO) R.string.background_kind_video else R.string.background_kind_image),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            Button(onClick = cb.onPick, enabled = !state.busy, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.background_pick))
            }
            OutlinedButton(onClick = cb.onReset, enabled = !state.busy, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.background_reset))
            }
            if (state.busy) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.sizeIn(maxWidth = 24.dp, maxHeight = 24.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.background_busy))
                }
            }
            state.problem?.let {
                Text(
                    stringResource(
                        when (it) {
                            BackgroundProblem.UNSUPPORTED -> R.string.background_err_unsupported
                            BackgroundProblem.TOO_LARGE -> R.string.background_err_too_large
                            BackgroundProblem.IO -> R.string.background_err_io
                        },
                    ),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Text(stringResource(R.string.background_hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}
