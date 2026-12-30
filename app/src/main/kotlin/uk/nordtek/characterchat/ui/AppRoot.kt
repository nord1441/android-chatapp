package uk.nordtek.characterchat.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.chat.SessionRow
import uk.nordtek.characterchat.data.LlmSelection
import uk.nordtek.characterchat.ui.onboarding.OnboardingScreen
import uk.nordtek.characterchat.ui.onboarding.OnboardingStep
import uk.nordtek.characterchat.ui.sessions.SessionListPort
import uk.nordtek.characterchat.ui.sessions.SessionListScreen
import uk.nordtek.characterchat.ui.settings.SettingsRoute
import uk.nordtek.characterchat.ui.theme.AppTheme

/**
 * Top-level destinations. Saved by name (rememberSaveable) so rotation and process death keep the position.
 * [OnboardingSettings] is a settings screen opened from the onboarding checklist; Back returns to [Onboarding].
 */
enum class Screen { Chat, Sessions, Settings, Onboarding, OnboardingSettings }

/** The first screen once the settings are known; null while they are still being read (nothing is drawn yet). */
fun startDestination(onboardingDone: Boolean, loaded: Boolean): Screen? = when {
    !loaded -> null
    onboardingDone -> Screen.Chat
    else -> Screen.Onboarding
}

/** State-based navigation (no library): Chat is the root; Sessions and Settings go back to Chat. */
@Composable
fun AppRoot(
    container: AppContainer,
    viewModel: ChatViewModel,
    modifier: Modifier = Modifier,
    voiceActive: Boolean = false,
    onVoiceToggle: () -> Unit = {},
) {
    // null = the start destination is not decided yet (settings not read): draw only the background, never the chat.
    var screen by rememberSaveable { mutableStateOf<Screen?>(null) }
    var step by rememberSaveable { mutableStateOf(OnboardingStep.Characters) }
    // The checklist was opened from the settings list (Back returns there) instead of being the first-run root.
    var guideFromSettings by rememberSaveable { mutableStateOf(false) }
    val onboardingDone by remember(container) { container.settings.onboardingDone.map<Boolean, Boolean?> { it } }
        .collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(onboardingDone) {
        val done = onboardingDone
        if (screen == null && done != null) screen = startDestination(done, loaded = true)
    }
    val llmChoices by container.llmChoices.collectAsStateWithLifecycle(initialValue = emptyList<LlmSelection>())
    val sessionPort = remember(container, viewModel) { sessionListPort(container, viewModel) }
    AppTheme {
        val current = screen
        BackHandler(enabled = current == Screen.Sessions || current == Screen.Settings) { screen = Screen.Chat }
        BackHandler(enabled = current == Screen.Onboarding && guideFromSettings) { screen = Screen.Settings }
        when (current) {
            null -> Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
            Screen.Chat -> ChatScreen(
                viewModel = viewModel,
                background = container.settings.background,
                notionLoginRequired = container.notionLoginRequired,
                onOpenSessions = { screen = Screen.Sessions },
                onOpenSettings = { screen = Screen.Settings },
                modifier = modifier,
                llmChoices = llmChoices,
                voiceActive = voiceActive,
                onVoiceToggle = onVoiceToggle,
                photoRoot = container.attachmentFiles.root,
            )
            Screen.Sessions -> SessionListScreen(
                port = sessionPort,
                onBack = { screen = Screen.Chat },
                onOpenChat = { screen = Screen.Chat },
                modifier = modifier,
            )
            Screen.Settings -> SettingsHomeScreen(
                container,
                onBack = { screen = Screen.Chat },
                modifier = modifier,
                onCharacterSelected = viewModel::switchCharacter,
                onOpenGuide = { guideFromSettings = true; screen = Screen.Onboarding },
            )
            Screen.Onboarding -> OnboardingScreen(
                container = container,
                onOpenStep = { step = it; screen = Screen.OnboardingSettings },
                onFinished = { guideFromSettings = false; screen = Screen.Chat },
                onBack = if (guideFromSettings) ({ screen = Screen.Settings }) else null,
                modifier = modifier,
            )
            Screen.OnboardingSettings -> SettingsHomeScreen(
                container,
                onBack = { screen = Screen.Onboarding },
                modifier = modifier,
                onCharacterSelected = viewModel::switchCharacter,
                entry = when (step) {
                    OnboardingStep.Characters -> SettingsRoute.Characters
                    OnboardingStep.Llm -> SettingsRoute.Llm
                    OnboardingStep.Notion -> SettingsRoute.Notion
                },
                newCharacter = step == OnboardingStep.Characters,
            )
        }
    }
}

/** The session list's view of the repositories and of the chat view model. */
private fun sessionListPort(container: AppContainer, chat: ChatViewModel): SessionListPort = object : SessionListPort {
    override val sessions: Flow<List<SessionRow>> get() = container.chats.observeSessions()
    override val characters: Flow<List<Character>> get() = container.characters.observeAll()
    override val currentSessionId: Flow<Long?> get() = chat.uiState.map { it.sessionId }
    override suspend fun resume(id: Long): Boolean = chat.resumeSession(id)
    override fun delete(id: Long) = chat.deleteSession(id)
    override fun newConversation(characterId: Long?) = chat.startConversationWith(characterId)
}
