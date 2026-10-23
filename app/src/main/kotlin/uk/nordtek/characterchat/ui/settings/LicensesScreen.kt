package uk.nordtek.characterchat.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer

@Composable
fun LicensesScreen(container: AppContainer, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val vm: LicensesViewModel = viewModel(factory = LicensesViewModelFactory(container.licensesPort()))
    val state by vm.state.collectAsStateWithLifecycle()
    LicensesContent(state, onBack, modifier)
}
