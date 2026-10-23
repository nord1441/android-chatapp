package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.nordtek.characterchat.R

/** Stateless licenses screen: app name / version, own dependencies, then the bundled third-party license text. */
@Composable
fun LicensesContent(state: LicensesState, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val lines = remember(state.text) { state.text?.lines().orEmpty() }
    SettingsScaffold(stringResource(R.string.licenses_title), onBack, modifier) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 12.dp)) {
                    Text(
                        stringResource(R.string.licenses_app_version, stringResource(R.string.app_name), state.version ?: "-"),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(stringResource(R.string.licenses_deps_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                    Text(stringResource(R.string.licenses_deps_list), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.licenses_third_party_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                    when {
                        state.loading -> Text(stringResource(R.string.licenses_loading))
                        state.text == null -> Text(stringResource(R.string.licenses_missing), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            items(lines.size) { i ->
                Text(lines[i].ifEmpty { " " }, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
    }
}
