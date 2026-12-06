package uk.nordtek.characterchat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.ui.settings.BackgroundSettingsScreen
import uk.nordtek.characterchat.ui.settings.BackupRestoreScreen
import uk.nordtek.characterchat.ui.settings.BackupSettingsScreen
import uk.nordtek.characterchat.ui.settings.CharacterSettingsScreen
import uk.nordtek.characterchat.ui.settings.LicensesScreen
import uk.nordtek.characterchat.ui.settings.LlmSettingsScreen
import uk.nordtek.characterchat.ui.settings.McpSettingsScreen
import uk.nordtek.characterchat.ui.settings.NotionSettingsScreen
import uk.nordtek.characterchat.ui.settings.SettingsHomeContent
import uk.nordtek.characterchat.ui.settings.SettingsRoute
import uk.nordtek.characterchat.ui.settings.VoiceSettingsScreen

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
    /** Re-opens the first-run checklist. */
    onOpenGuide: () -> Unit = {},
    /**
     * Deep link from the onboarding checklist: start inside this sub-screen and leave settings ([onBack]) instead of
     * showing the list when it is closed.
     */
    entry: SettingsRoute? = null,
    /** With [entry] = Characters: open the editor for a new character right away. */
    newCharacter: Boolean = false,
) {
    var route by rememberSaveable { mutableStateOf(entry ?: SettingsRoute.Home) }
    val toHome = { if (entry != null) onBack() else route = SettingsRoute.Home }
    BackHandler(enabled = route != SettingsRoute.Home) { route.parent.let { if (it == SettingsRoute.Home) toHome() else route = it } }
    when (route) {
        SettingsRoute.Home -> {
            val voiceMode by container.settings.voiceModeEnabled.collectAsStateWithLifecycle(initialValue = false)
            val delayedReply by container.settings.delayedReplyEnabled.collectAsStateWithLifecycle(initialValue = false)
            val proactive by container.settings.proactiveEnabled.collectAsStateWithLifecycle(initialValue = false)
            val proactiveIdle by container.settings.proactiveIdleMinutes.collectAsStateWithLifecycle(initialValue = uk.nordtek.characterchat.data.ProactiveIdle.DEFAULT)
            val transparency by container.settings.historyTransparency.collectAsStateWithLifecycle(initialValue = uk.nordtek.characterchat.data.HistoryTransparency.DEFAULT)
            SettingsHomeContent(
                onOpen = { route = it }, onBack = onBack, onOpenGuide = onOpenGuide, modifier = modifier,
                voiceModeEnabled = voiceMode,
                onVoiceModeChange = { container.appScope.launch { container.settings.setVoiceModeEnabled(it) } },
                delayedReplyEnabled = delayedReply,
                onDelayedReplyChange = { container.appScope.launch { container.settings.setDelayedReplyEnabled(it) } },
                proactiveEnabled = proactive,
                onProactiveChange = { container.appScope.launch { container.settings.setProactiveEnabled(it) } },
                proactiveIdleMinutes = proactiveIdle,
                onProactiveIdleChange = { container.appScope.launch { container.settings.setProactiveIdleMinutes(it) } },
                historyTransparency = transparency,
                onHistoryTransparencyChange = { container.appScope.launch { container.settings.setHistoryTransparency(it) } },
            )
        }
        SettingsRoute.Llm -> LlmSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Notion -> NotionSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Backup -> BackupSettingsScreen(container, onBack = toHome, onOpenRestore = { route = SettingsRoute.BackupRestore }, modifier = modifier)
        SettingsRoute.BackupRestore -> BackupRestoreScreen(container, onBack = { route = SettingsRoute.BackupRestore.parent }, modifier = modifier)
        SettingsRoute.Mcp -> McpSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Characters -> CharacterSettingsScreen(container, onBack = toHome, modifier = modifier, onCharacterSelected = onCharacterSelected, startWithNew = entry == SettingsRoute.Characters && newCharacter)
        SettingsRoute.Voice -> VoiceSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Background -> BackgroundSettingsScreen(container, onBack = toHome, modifier = modifier)
        SettingsRoute.Licenses -> LicensesScreen(container, onBack = toHome, modifier = modifier)
    }
}
