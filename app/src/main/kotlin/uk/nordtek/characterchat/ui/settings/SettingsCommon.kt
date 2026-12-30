package uk.nordtek.characterchat.ui.settings

import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import uk.nordtek.characterchat.R

/** Title bar with a back arrow; the Scaffold applies the system-bar insets (edge-to-edge). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScaffold(title: String, onBack: () -> Unit, modifier: Modifier = Modifier, fab: @Composable () -> Unit = {}, actions: @Composable RowScope.() -> Unit = {}, content: @Composable () -> Unit) {
    val back = stringResource(R.string.nav_back)
    Scaffold(
        modifier = modifier,
        floatingActionButton = fab,
        topBar = {
            TopAppBar(
                title = { Text(title, modifier = Modifier.semantics { heading() }) },
                actions = actions,
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = back }) { Text("←") }
                },
            )
        },
    ) { padding -> Box(Modifier.fillMaxSize().padding(padding)) { content() } }
}

/** Shown wherever Notion work is stuck because the login is gone. */
@Composable
internal fun NotionLoginRequired() {
    Text(
        stringResource(R.string.notion_login_required),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
