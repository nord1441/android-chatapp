package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer

/** Wires [BackupSettingsViewModel] to [BackupSettingsContent]. */
@Composable
fun BackupSettingsScreen(container: AppContainer, onBack: () -> Unit, onOpenRestore: () -> Unit = {}, modifier: Modifier = Modifier) {
    val vm: BackupSettingsViewModel = viewModel(factory = BackupSettingsViewModelFactory(container.backupSettingsPort()))
    val state by vm.state.collectAsStateWithLifecycle()
    val callbacks = remember(vm, onBack, onOpenRestore) {
        BackupSettingsCallbacks(
            onBack = onBack,
            onRequestEnable = vm::requestEnable,
            onConfirmEnable = vm::confirmEnable,
            onDismissEnable = vm::dismissEnable,
            onDisable = vm::disable,
            onSubmitDatabase = vm::submitDatabase,
            onDatabaseInputChanged = vm::clearDbInputError,
            onRecheckDatabase = vm::recheckDatabase,
            onRetryFailed = vm::retryFailed,
            onOpenRestore = onOpenRestore,
        )
    }
    val loginRequired by container.notionLoginRequired.collectAsStateWithLifecycle(initialValue = false)
    BackupSettingsContent(state, callbacks, modifier, loginRequired)
}
