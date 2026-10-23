package uk.nordtek.characterchat.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import uk.nordtek.characterchat.AppContainer

/**
 * PLACEHOLDER (Task 19 replaces the body, keeping this signature).
 *
 * Final intended contract: the settings hub (LLM provider/model/API keys, characters, background, MCP servers,
 * Notion memory) reading and writing through [container]; [onBack] returns to the chat.
 */
@Composable
fun SettingsHomeScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PlaceholderScreen(titleRes = uk.nordtek.characterchat.R.string.settings_title, onBack = onBack, modifier = modifier)
}
