package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer

/** Wires [BackupRestoreViewModel] to [BackupRestoreContent]. */
@Composable
fun BackupRestoreScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: BackupRestoreViewModel = viewModel(factory = BackupRestoreViewModelFactory(container.backupRestorePort()))
    val state by vm.state.collectAsStateWithLifecycle()
    val callbacks = remember(vm, onBack) {
        BackupRestoreCallbacks(
            onBack = onBack,
            onSelect = vm::select,
            onLoadMore = vm::loadMore,
            onRetry = vm::reload,
            onPick = vm::pickCharacter,
            onCancelPick = vm::cancelPick,
        )
    }
    BackupRestoreContent(state, callbacks, modifier)
}
