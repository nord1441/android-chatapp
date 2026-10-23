package uk.nordtek.characterchat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.ui.theme.AppTheme

/** Top-level destinations. Saved by [Screen.name] so rotation and process death keep the position. */
enum class Screen { Chat, Sessions, Settings }

/** State-based navigation (no library): Chat is the root; Sessions and Settings go back to Chat. */
@Composable
fun AppRoot(container: AppContainer, viewModel: ChatViewModel, modifier: Modifier = Modifier) {
    var screen by rememberSaveable { mutableStateOf(Screen.Chat) }
    val llmChoices by container.llmChoices.collectAsStateWithLifecycle(initialValue = emptyList<LlmSelection>())
    AppTheme {
        BackHandler(enabled = screen != Screen.Chat) { screen = Screen.Chat }
        when (screen) {
            Screen.Chat -> ChatScreen(
                viewModel = viewModel,
                background = container.settings.background,
                onOpenSessions = { screen = Screen.Sessions },
                onOpenSettings = { screen = Screen.Settings },
                modifier = modifier,
                llmChoices = llmChoices,
            )
            Screen.Sessions -> SessionListScreen(
                onBack = { screen = Screen.Chat },
                onResume = { id -> viewModel.resume(id); screen = Screen.Chat },
                onDelete = viewModel::deleteSession,
                modifier = modifier,
            )
            Screen.Settings -> SettingsHomeScreen(container, onBack = { screen = Screen.Chat }, modifier = modifier, onCharacterSelected = viewModel::switchCharacter)
        }
    }
}
