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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import uk.nordtek.characterchat.mcp.McpAuth

@Composable
internal fun McpFormContent(form: McpFormState, cb: McpSettingsCallbacks, modifier: Modifier = Modifier) {
    // The bearer token lives only here: plain `remember` (not saveable, so never written to saved instance state),
    // handed out once through onSave, never part of McpFormState.
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    val title = stringResource(if (form.editingId == null) R.string.mcp_form_add_title else R.string.mcp_form_edit_title)
    SettingsScaffold(title, cb.onCloseForm, modifier) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = form.name,
                onValueChange = cb.onNameChange,
                label = { Text(stringResource(R.string.mcp_name_label)) },
                singleLine = true,
                isError = form.nameError != null,
                supportingText = form.nameError?.let { e -> { ErrorText(stringResource(e.messageRes())) } },
                modifier = Modifier.fillMaxWidth().testTag(McpTags.NAME),
            )
            Text(
                stringResource(R.string.mcp_id_label, form.id) +
                    if (form.editingId != null) stringResource(R.string.mcp_id_note) else "",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = form.url,
                onValueChange = cb.onUrlChange,
                label = { Text(stringResource(R.string.mcp_url_label)) },
                singleLine = true,
                isError = form.urlError != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                supportingText = form.urlError?.let { e -> { ErrorText(stringResource(e.messageRes())) } },
                modifier = Modifier.fillMaxWidth().testTag(McpTags.URL),
            )
            if (form.urlSecretWarning) {
                Text(stringResource(R.string.mcp_url_secret_warning), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            if (form.excludedFromLlm) {
                Text(stringResource(R.string.mcp_excluded_warning), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Text(stringResource(R.string.mcp_auth_label), style = MaterialTheme.typography.titleSmall)
            McpAuth.entries.forEach { a ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = form.auth == a, role = Role.RadioButton, onClick = { cb.onAuthChange(a) }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = form.auth == a, onClick = null)
                    Text(authLabel(a), modifier = Modifier.padding(start = 8.dp))
                }
            }
            if (form.auth == McpAuth.BEARER) {
                val showDesc = stringResource(R.string.mcp_token_show_desc)
                val hideDesc = stringResource(R.string.mcp_token_hide_desc)
                val tokenMessage = form.tokenError?.let { stringResource(it.messageRes()) }
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it; cb.onTokenEdited() },
                    label = { Text(stringResource(R.string.mcp_token_label)) },
                    singleLine = true,
                    isError = tokenMessage != null,
                    visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    supportingText = tokenMessage?.let { m -> { ErrorText(m) } },
                    modifier = Modifier.fillMaxWidth().testTag(McpTags.TOKEN),
                )
                TextButton(
                    onClick = { tokenVisible = !tokenVisible },
                    modifier = Modifier.sizeIn(minHeight = 48.dp).semantics { contentDescription = if (tokenVisible) hideDesc else showDesc },
                ) { Text(stringResource(if (tokenVisible) R.string.mcp_token_hide else R.string.mcp_token_show)) }
                if (form.editingId != null) {
                    when {
                        form.tokenReset -> Text(stringResource(R.string.mcp_token_reset), style = MaterialTheme.typography.bodySmall)
                        !form.tokenRequired -> Text(stringResource(R.string.mcp_token_keep), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mcp_enabled_label), modifier = Modifier.weight(1f))
                Switch(checked = form.enabled, onCheckedChange = cb.onFormEnabledChange)
            }
            if (form.saveFailed) {
                ErrorText(stringResource(R.string.mcp_save_failed))
            }
            Button(
                onClick = { cb.onSave(token, false) },
                enabled = !form.saving,
                modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp),
            ) { Text(stringResource(R.string.mcp_save)) }
        }
    }
    if (form.showNotionWarning) {
        AlertDialog(
            onDismissRequest = cb.onDismissNotionWarning,
            title = { Text(stringResource(R.string.mcp_excluded_dialog_title)) },
            text = { Text(stringResource(R.string.mcp_excluded_warning)) },
            confirmButton = {
                TextButton(onClick = { cb.onSave(token, true) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.mcp_excluded_dialog_save))
                }
            },
            dismissButton = { TextButton(onClick = cb.onDismissNotionWarning, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
private fun ErrorText(text: String) =
    Text(text, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

private fun McpFormValidator.NameError.messageRes() = when (this) {
    McpFormValidator.NameError.EMPTY -> R.string.mcp_name_err_empty
    McpFormValidator.NameError.TOO_LONG -> R.string.mcp_name_err_long
    McpFormValidator.NameError.INVALID_CHARACTER -> R.string.mcp_name_err_char
}

private fun McpFormValidator.UrlError.messageRes() = when (this) {
    McpFormValidator.UrlError.EMPTY -> R.string.mcp_url_err_empty
    McpFormValidator.UrlError.INVALID -> R.string.mcp_url_err_invalid
    McpFormValidator.UrlError.HAS_CREDENTIALS -> R.string.mcp_url_err_credentials
    McpFormValidator.UrlError.NOTION_DUPLICATE -> R.string.mcp_url_err_notion_dup
}

private fun McpFormValidator.TokenError.messageRes() = when (this) {
    McpFormValidator.TokenError.REQUIRED -> R.string.mcp_token_err_required
    McpFormValidator.TokenError.ILLEGAL_CHARACTER -> R.string.mcp_token_err_illegal
    McpFormValidator.TokenError.TOO_LONG -> R.string.mcp_token_err_long
}
