package uk.nordtek.characterchat.ui.settings

import android.widget.Toast
import androidx.activity.compose.BackHandler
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

/** Wires [McpSettingsViewModel] to [McpSettingsContent]; OAuth logins open in a Custom Tab. */
@Composable
fun McpSettingsScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: McpSettingsViewModel = viewModel(factory = McpSettingsViewModelFactory(container.mcpSettingsPort()))
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The OAuth redirect completes while the app is in the background: re-read login states on resume.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    // Inner levels (form / tools) pop before the settings list does.
    BackHandler(enabled = state.form != null) { vm.closeForm() }
    BackHandler(enabled = state.form == null && state.tools != null) { vm.closeTools() }
    LaunchedEffect(vm) {
        vm.openLogin.collect { uri ->
            try {
                openCustomTab(context, uri)
            } catch (_: Exception) {
                Toast.makeText(context, R.string.mcp_login_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
    LaunchedEffect(state.notice) {
        val res = when (state.notice) {
            McpNotice.LOGIN_FAILED -> R.string.mcp_login_failed
            McpNotice.ACTION_FAILED -> R.string.mcp_action_failed
            null -> return@LaunchedEffect
        }
        Toast.makeText(context, res, Toast.LENGTH_LONG).show()
        vm.noticeShown()
    }
    val callbacks = remember(vm, onBack) {
        McpSettingsCallbacks(
            onBack = onBack,
            onAdd = vm::openAdd,
            onEdit = vm::openEdit,
            onSetEnabled = vm::setEnabled,
            onViewTools = vm::openTools,
            onLogin = vm::login,
            onRequestLogout = vm::requestLogout,
            onConfirmLogout = vm::confirmLogout,
            onDismissLogout = vm::dismissLogout,
            onRequestDelete = vm::requestDelete,
            onConfirmDelete = vm::confirmDelete,
            onDismissDelete = vm::dismissDelete,
            onDismissCredentialsCleared = vm::dismissCredentialsCleared,
            onCloseForm = vm::closeForm,
            onNameChange = vm::setName,
            onUrlChange = vm::setUrl,
            onAuthChange = vm::setAuth,
            onFormEnabledChange = vm::setFormEnabled,
            onTokenEdited = vm::tokenEdited,
            onSave = vm::save,
            onDismissNotionWarning = vm::dismissNotionWarning,
            onCloseTools = vm::closeTools,
            onToolToggle = vm::setToolEnabled,
        )
    }
    McpSettingsContent(state, callbacks, modifier)
}
