package uk.nordtek.characterchat.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import uk.nordtek.characterchat.AppContainer

/**
 * Wires [OnboardingViewModel] to [OnboardingContent]. [onBack] is null on the first run (Back leaves the app) and
 * returns to the settings list when the guide was opened from there. [onFinished] runs after `onboardingDone` is stored.
 */
@Composable
fun OnboardingScreen(
    container: AppContainer,
    onOpenStep: (OnboardingStep) -> Unit,
    onFinished: () -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val vm: OnboardingViewModel = viewModel(factory = OnboardingViewModelFactory(container.onboardingPort(), container.clock))
    val state by vm.state.collectAsStateWithLifecycle()
    // The view model outlives this screen (activity scope): re-read the statuses on entry and whenever we resume.
    LaunchedEffect(vm) { vm.refresh() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    val finish by rememberUpdatedState(onFinished)
    LaunchedEffect(vm) { vm.finished.collect { finish() } }
    val cb = remember(vm, onOpenStep, onBack) {
        OnboardingCallbacks(
            onBack = onBack,
            onAcceptConsent = vm::acceptConsent,
            onOpenStep = onOpenStep,
            onStart = vm::start,
            onLater = vm::later,
        )
    }
    OnboardingContent(state, cb, modifier)
}
