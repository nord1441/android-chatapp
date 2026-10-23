package uk.nordtek.characterchat.ui.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R

/** The settings screens the checklist rows open. Saved by name (rememberSaveable) in the app's navigation state. */
enum class OnboardingStep { Characters, Llm, Notion }

class OnboardingCallbacks(
    /** null = no back arrow (first run: Back leaves the app). */
    val onBack: (() -> Unit)? = null,
    val onAcceptConsent: () -> Unit = {},
    val onOpenStep: (OnboardingStep) -> Unit = {},
    val onStart: () -> Unit = {},
    val onLater: () -> Unit = {},
)

/** The first-run checklist. Stateless: items stay disabled until the notice is accepted. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingContent(state: OnboardingState, cb: OnboardingCallbacks, modifier: Modifier = Modifier) {
    val back = stringResource(R.string.nav_back)
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.onboarding_title), Modifier.semantics { heading() }) },
                navigationIcon = {
                    cb.onBack?.let { onBack ->
                        IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = back }) { Text("←") }
                    }
                },
            )
        },
    ) { padding ->
        if (!state.loaded) {
            Box(Modifier.fillMaxSize().padding(padding))
            return@Scaffold
        }
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.onboarding_notice_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    Text(stringResource(R.string.onboarding_notice), style = MaterialTheme.typography.bodyMedium)
                    if (state.consentAccepted) {
                        Text(stringResource(R.string.onboarding_consent_done), style = MaterialTheme.typography.labelLarge)
                    } else {
                        Button(onClick = cb.onAcceptConsent, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.onboarding_consent_button))
                        }
                    }
                }
            }
            if (state.saveFailed) {
                Text(stringResource(R.string.onboarding_save_failed), color = MaterialTheme.colorScheme.error)
            }
            Text(stringResource(R.string.onboarding_steps_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            if (!state.consentAccepted) {
                Text(stringResource(R.string.onboarding_locked_hint), style = MaterialTheme.typography.bodySmall)
            }
            Column {
                StepRow(R.string.onboarding_step_character, R.string.onboarding_step_character_desc, state.character, false, state.consentAccepted) { cb.onOpenStep(OnboardingStep.Characters) }
                HorizontalDivider()
                StepRow(R.string.onboarding_step_llm, R.string.onboarding_step_llm_desc, state.llm, false, state.consentAccepted) { cb.onOpenStep(OnboardingStep.Llm) }
                HorizontalDivider()
                StepRow(R.string.onboarding_step_notion, R.string.onboarding_step_notion_desc, state.notion, true, state.consentAccepted) { cb.onOpenStep(OnboardingStep.Notion) }
                HorizontalDivider()
            }
            Button(onClick = cb.onStart, enabled = state.canStart, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.onboarding_start))
            }
            if (state.consentAccepted) {
                TextButton(onClick = cb.onLater, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.onboarding_later))
                }
            }
        }
    }
}

@Composable
private fun StepRow(titleRes: Int, descRes: Int, done: Boolean, optional: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val status = stringResource(if (done) R.string.onboarding_status_done else R.string.onboarding_status_todo)
    val statusText = stringResource(if (done) R.string.onboarding_mark_done else R.string.onboarding_mark_todo)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { stateDescription = status }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(titleRes), style = MaterialTheme.typography.bodyLarge)
                if (optional) Text(stringResource(R.string.onboarding_optional_badge), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
            Text(stringResource(descRes), style = MaterialTheme.typography.bodySmall)
        }
        Text(
            statusText,
            style = MaterialTheme.typography.labelLarge,
            color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
