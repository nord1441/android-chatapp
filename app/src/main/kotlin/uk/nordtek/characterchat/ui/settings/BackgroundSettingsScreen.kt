package uk.nordtek.characterchat.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer

/** Wires [BackgroundSettingsViewModel] to [BackgroundSettingsContent]; the picker is OpenDocument restricted to images and videos. */
@Composable
fun BackgroundSettingsScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: BackgroundSettingsViewModel = viewModel(factory = BackgroundSettingsViewModelFactory(container.backgroundSettingsPort()))
    val state by vm.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.pick(uri) }
    val cb = remember(vm, onBack) {
        BackgroundSettingsCallbacks(onBack = onBack, onPick = { picker.launch(arrayOf("image/*", "video/*")) }, onReset = vm::reset)
    }
    BackgroundSettingsContent(state, cb, modifier)
}
