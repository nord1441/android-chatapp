package uk.nordtek.characterchat.ui.settings

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.mcp.openCustomTab

/** Wires [NotionSettingsViewModel] to [NotionSettingsContent]; opens the Notion login in a Custom Tab. */
@Composable
fun NotionSettingsScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: NotionSettingsViewModel = viewModel(factory = NotionSettingsViewModelFactory(container.notionSettingsPort()))
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The OAuth redirect comes back through another activity launch: re-read the login state when we resume.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    LaunchedEffect(vm) {
        vm.openLogin.collect { uri ->
            try {
                openCustomTab(context, uri)
            } catch (_: Exception) {
                Toast.makeText(context, R.string.notion_connect_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
    val callbacks = remember(vm, onBack) {
        NotionSettingsCallbacks(
            onBack = onBack,
            onConnect = vm::connect,
            onRequestLogout = vm::requestLogout,
            onConfirmLogout = vm::confirmLogout,
            onDismissLogout = vm::dismissLogout,
            onSubmitDatabase = vm::submitDatabase,
            onDatabaseInputChanged = vm::clearDbInputError,
            onRecheckDatabase = vm::recheckDatabase,
            onRequestClearDatabase = vm::requestClearDatabase,
            onConfirmClearDatabase = vm::confirmClearDatabase,
            onDismissClearDatabase = vm::dismissClearDatabase,
            onRetryFailed = vm::retryFailed,
        )
    }
    val loginRequired by container.notionLoginRequired.collectAsStateWithLifecycle(initialValue = false)
    NotionSettingsContent(state, callbacks, modifier, loginRequired)
}
