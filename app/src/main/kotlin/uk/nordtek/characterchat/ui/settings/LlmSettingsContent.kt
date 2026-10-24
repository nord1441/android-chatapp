package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.data.Provider
import uk.nordtek.characterchat.llm.ApiKeyValidator
import uk.nordtek.characterchat.llm.LlmErrorKind
import uk.nordtek.characterchat.ui.chat.providerLabel

/** Everything the LLM settings screen can ask of its owner. Defaults are no-ops (tests, previews). */
data class LlmSettingsCallbacks(
    val onBack: () -> Unit = {},
    val onOpenKeyDialog: (Provider) -> Unit = {},
    val onDismissKeyDialog: () -> Unit = {},
    /** The raw key leaves the composable only through this call. */
    val onSaveKey: (Provider, String) -> Unit = { _, _ -> },
    val onRequestDeleteKey: (Provider) -> Unit = {},
    val onConfirmDeleteKey: () -> Unit = {},
    val onDismissDeleteKey: () -> Unit = {},
    val onTestConnection: (Provider) -> Unit = {},
    val onLoadModels: (Provider) -> Unit = {},
    val onModelChange: (Provider, String) -> Unit = { _, _ -> },
    val onModelPicked: (Provider, String) -> Unit = { _, _ -> },
    val onSaveModel: (Provider) -> Unit = {},
    val onUseProvider: (Provider) -> Unit = {},
)

/** Stateless LLM settings UI (the key text lives only in a non-saveable local state of the key dialog). */
@Composable
fun LlmSettingsContent(state: LlmSettingsState, callbacks: LlmSettingsCallbacks, modifier: Modifier = Modifier) {
    SettingsScaffold(stringResource(R.string.llm_title), callbacks.onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            state.cards.forEach { ProviderCard(it, callbacks) }
        }
    }
    state.keyDialog?.let { p ->
        KeyDialog(p, state.keyDialogError, state.savingKey, callbacks.onSaveKey, callbacks.onDismissKeyDialog)
    }
    state.confirmDeleteKey?.let { p ->
        AlertDialog(
            onDismissRequest = callbacks.onDismissDeleteKey,
            title = { Text(stringResource(R.string.llm_key_delete_title)) },
            text = { Text(stringResource(R.string.llm_key_delete_body, providerLabel(p))) },
            confirmButton = { TextButton(onClick = callbacks.onConfirmDeleteKey) { Text(stringResource(R.string.common_delete)) } },
            dismissButton = { TextButton(onClick = callbacks.onDismissDeleteKey) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
private fun ProviderCard(card: LlmCardState, cb: LlmSettingsCallbacks) {
    val p = card.provider
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(providerLabel(p), style = MaterialTheme.typography.titleMedium)
                Row(
                    Modifier.heightIn(min = 48.dp).selectable(selected = card.selected, enabled = card.hasKey, role = Role.RadioButton, onClick = { cb.onUseProvider(p) }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = card.selected, onClick = null, enabled = card.hasKey)
                    Text(stringResource(if (card.selected) R.string.llm_in_use else R.string.llm_use), modifier = Modifier.padding(start = 8.dp))
                }
            }
            if (card.toolsDisabledNote) {
                Text(stringResource(R.string.llm_sakana_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                stringResource(R.string.llm_key_label) + ": " + (card.maskedKey ?: stringResource(R.string.llm_key_unset)),
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { cb.onOpenKeyDialog(p) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(if (card.hasKey) R.string.llm_key_change else R.string.llm_key_set))
                }
                if (card.hasKey) {
                    OutlinedButton(onClick = { cb.onRequestDeleteKey(p) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(R.string.llm_key_delete))
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { cb.onTestConnection(p) },
                    enabled = card.hasKey && card.test != TestState.Running,
                    modifier = Modifier.sizeIn(minHeight = 48.dp),
                ) { Text(stringResource(R.string.llm_test)) }
                val result = testText(card.test)
                if (result != null) {
                    Text(result, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
                }
            }
            ModelSection(card, cb)
        }
    }
}

@Composable
private fun testText(t: TestState): String? = when (t) {
    TestState.Idle -> null
    TestState.Running -> stringResource(R.string.llm_test_running)
    TestState.NoKey -> stringResource(R.string.llm_test_nokey)
    is TestState.Success -> stringResource(R.string.llm_test_ok, t.modelCount)
    is TestState.Failure -> stringResource(
        when (t.kind) {
            LlmErrorKind.INVALID_KEY -> R.string.llm_fail_invalid_key
            LlmErrorKind.NETWORK -> R.string.llm_fail_network
            LlmErrorKind.RATE_LIMIT -> R.string.llm_fail_rate_limit
            LlmErrorKind.OTHER -> R.string.llm_fail_other
        },
    )
}

@Composable
private fun ModelSection(card: LlmCardState, cb: LlmSettingsCallbacks) {
    val p = card.provider
    Text(stringResource(R.string.llm_model_label), style = MaterialTheme.typography.labelLarge)
    if (card.models.isNotEmpty()) {
        var open by remember { mutableStateOf(false) }
        androidx.compose.foundation.layout.Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) {
                Text(card.model.ifEmpty { stringResource(R.string.llm_model_pick) } + " ▾")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                card.models.forEach { m ->
                    DropdownMenuItem(text = { Text(m) }, onClick = { open = false; cb.onModelPicked(p, m) })
                }
            }
        }
    } else {
        OutlinedTextField(
            value = card.model,
            onValueChange = { cb.onModelChange(p, it) },
            label = { Text(stringResource(R.string.llm_model_input_hint)) },
            singleLine = true,
            isError = card.needModel || card.modelInvalid,
            modifier = Modifier.fillMaxWidth().testTag(SettingsTags.modelInput(p)),
        )
        if (card.modelsUnavailable) {
            Text(stringResource(R.string.llm_models_unavailable), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (card.needModel) {
        Text(stringResource(R.string.llm_need_model), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (card.modelInvalid) {
        Text(stringResource(R.string.llm_model_invalid), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(SettingsTags.modelInvalid(p)))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { cb.onLoadModels(p) }, enabled = card.hasKey && !card.modelsLoading, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
            Text(stringResource(if (card.modelsLoading) R.string.llm_models_loading else R.string.llm_models_fetch))
        }
        if (card.modelDirty) {
            Button(onClick = { cb.onSaveModel(p) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.llm_model_save)) }
        }
    }
}

/** The key is typed into non-saveable local state: it is not restored after rotation and never reaches a state object. */
@Composable
private fun KeyDialog(
    provider: Provider,
    error: KeyError?,
    saving: Boolean,
    onSave: (Provider, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val live = ApiKeyValidator.validate(text)
    val liveError = (live as? ApiKeyValidator.Result.Invalid)?.reason?.takeIf { text.isNotEmpty() }
    val message = liveError?.let { stringResource(it.messageRes()) }
        ?: error?.let { stringResource(it.messageRes()) }
    val showDesc = stringResource(R.string.llm_key_show_desc)
    val hideDesc = stringResource(R.string.llm_key_hide_desc)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.llm_key_dialog_title, providerLabel(provider))) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.llm_key_input_hint)) },
                    singleLine = true,
                    isError = message != null,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth().testTag(SettingsTags.KEY_INPUT),
                )
                TextButton(
                    onClick = { visible = !visible },
                    modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = if (visible) hideDesc else showDesc },
                ) { Text(stringResource(if (visible) R.string.llm_key_hide else R.string.llm_key_show)) }
                if (message != null) {
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(provider, text) }, enabled = live is ApiKeyValidator.Result.Valid && !saving) {
                Text(stringResource(R.string.llm_key_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

private fun ApiKeyValidator.Reason.messageRes() = when (this) {
    ApiKeyValidator.Reason.EMPTY -> R.string.llm_key_err_empty
    ApiKeyValidator.Reason.TOO_LONG -> R.string.llm_key_err_long
    ApiKeyValidator.Reason.ILLEGAL_CHARACTER -> R.string.llm_key_err_illegal
}

private fun KeyError.messageRes() = when (this) {
    KeyError.EMPTY -> R.string.llm_key_err_empty
    KeyError.TOO_LONG -> R.string.llm_key_err_long
    KeyError.ILLEGAL_CHARACTER -> R.string.llm_key_err_illegal
    KeyError.STORE_FAILED -> R.string.llm_key_err_store
}

object SettingsTags {
    const val KEY_INPUT = "settings.keyInput"
    fun modelInput(p: Provider) = "settings.modelInput.${p.name}"
    fun modelInvalid(p: Provider) = "settings.modelInvalid.${p.name}"
}
