package uk.nordtek.characterchat.ui.sessions

import androidx.activity.compose.BackHandler
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.R

/**
 * Wires [SessionListViewModel] to [SessionListContent]. [onOpenChat] runs after a successful resume or a new
 * conversation; a failed resume stays here and shows a fixed snackbar text.
 */
@Composable
fun SessionListScreen(
    port: SessionListPort,
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: SessionListViewModel = viewModel(factory = SessionListViewModelFactory(port))
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val failedText = stringResource(R.string.sessions_resume_failed)
    val openChat by rememberUpdatedState(onOpenChat)
    // A new visit: drop a dialog or events left over from the previous one (the view model outlives the screen).
    DisposableEffect(vm) {
        vm.onScreenEntered()
        onDispose { vm.onScreenLeft() }
    }
    LaunchedEffect(vm) { handleSessionEvents(vm.events, snackbar, failedText) { openChat() } }
    val cb = remember(vm, onBack) {
        SessionListCallbacks(
            onBack = { if (!vm.back()) onBack() },
            onSelectGroup = vm::selectGroup,
            onNew = vm::newConversation,
            onResume = vm::resume,
            onRequestDelete = vm::requestDelete,
            onConfirmDelete = vm::confirmDelete,
            onDismissDelete = vm::dismissDelete,
        )
    }
    // Registered after AppRoot's handler, so inside a selected group the system back gesture returns to the group list first.
    BackHandler(enabled = state.selected != null) { vm.back() }
    SessionListContent(state, cb, modifier, snackbar)
}

/**
 * Handles each event in its own coroutine: a visible snackbar (showSnackbar suspends until it is gone) never delays
 * navigation, and a newer failure replaces the current snackbar.
 */
internal suspend fun handleSessionEvents(
    events: Flow<SessionListEvent>,
    snackbar: SnackbarHostState,
    failedText: String,
    openChat: () -> Unit,
) = coroutineScope {
    events.collect { e ->
        when (e) {
            SessionListEvent.OpenChat -> openChat()
            SessionListEvent.ResumeFailed -> launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(failedText)
            }
        }
    }
}
