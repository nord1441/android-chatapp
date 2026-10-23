package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer

/** Wires [LlmSettingsViewModel] to [LlmSettingsContent]. */
@Composable
fun LlmSettingsScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: LlmSettingsViewModel = viewModel(factory = LlmSettingsViewModelFactory(container.llmSettings))
    val state by vm.state.collectAsStateWithLifecycle()
    val callbacks = remember(vm, onBack) {
        LlmSettingsCallbacks(
            onBack = onBack,
            onOpenKeyDialog = vm::openKeyDialog,
            onDismissKeyDialog = vm::dismissKeyDialog,
            onSaveKey = vm::saveKey,
            onRequestDeleteKey = vm::requestDeleteKey,
            onConfirmDeleteKey = vm::confirmDeleteKey,
            onDismissDeleteKey = vm::dismissDeleteKey,
            onTestConnection = vm::testConnection,
            onLoadModels = vm::loadModels,
            onModelChange = vm::onModelChange,
            onModelPicked = vm::onModelPicked,
            onSaveModel = vm::saveModel,
            onUseProvider = vm::useProvider,
        )
    }
    LlmSettingsContent(state, callbacks, modifier)
}
