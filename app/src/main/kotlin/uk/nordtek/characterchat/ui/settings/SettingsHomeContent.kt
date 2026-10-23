package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import uk.nordtek.characterchat.R

/** The settings list. Stateless: [onOpen] receives the tapped route. */
@Composable
fun SettingsHomeContent(
    onOpen: (SettingsRoute) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenGuide: () -> Unit = {},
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
            SettingsRoute.entries.filter { it != SettingsRoute.Home }.forEach { r ->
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
