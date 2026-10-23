package uk.nordtek.characterchat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.ui.settings.BackgroundSettingsScreen
import uk.nordtek.characterchat.ui.settings.CharacterSettingsScreen
import uk.nordtek.characterchat.ui.settings.LicensesScreen
import uk.nordtek.characterchat.ui.settings.LlmSettingsScreen
import uk.nordtek.characterchat.ui.settings.McpSettingsScreen
import uk.nordtek.characterchat.ui.settings.NotionSettingsScreen
import uk.nordtek.characterchat.ui.settings.SettingsHomeContent
import uk.nordtek.characterchat.ui.settings.SettingsRoute

/**
 * The settings area: a list of sub-screens (LLM / Notion / MCP / characters / background / licenses). The current
 * [SettingsRoute] is saved with rememberSaveable; Back pops one level (sub-screen -> list -> [onBack] to the chat).
 */
@Composable
fun SettingsHomeScreen(
    container: AppContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** The chat's view model switches to the character chosen in the character list. */
    onCharacterSelected: (Long) -> Unit = {},
) {
    var route by rememberSaveable { mutableStateOf(SettingsRoute.Home) }
    val toHome = { route = SettingsRoute.Home }
    BackHandler(enabled = route != SettingsRoute.Home) { toHome() }
    when (route) {
        SettingsRoute.Home -> SettingsHomeContent(onOpen = { route = it }, onBack = onBack, modifier = modifier)
        SettingsRoute.Llm -> LlmSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Notion -> NotionSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Mcp -> McpSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Characters -> CharacterSettingsScreen(container, onBack = toHome, modifier = modifier, onCharacterSelected = onCharacterSelected)
        SettingsRoute.Background -> BackgroundSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Licenses -> LicensesScreen(container, onBack = toHome, modifier = modifier)
    }
}
