package uk.nordtek.characterchat.ui.sessions

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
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
    LaunchedEffect(vm) {
        vm.events.collect { e ->
            when (e) {
                SessionListEvent.OpenChat -> openChat()
                SessionListEvent.ResumeFailed -> snackbar.showSnackbar(failedText)
            }
        }
    }
    val cb = remember(vm, onBack) {
        SessionListCallbacks(
            onBack = onBack,
            onNew = vm::newConversation,
            onResume = vm::resume,
            onRequestDelete = vm::requestDelete,
            onConfirmDelete = vm::confirmDelete,
            onDismissDelete = vm::dismissDelete,
        )
    }
    SessionListContent(state, cb, modifier, snackbar)
}
