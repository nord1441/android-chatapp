package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R

data class BackupSettingsCallbacks(
    val onBack: () -> Unit = {},
    val onRequestEnable: () -> Unit = {},
    val onConfirmEnable: (includePast: Boolean) -> Unit = {},
    val onDismissEnable: () -> Unit = {},
    val onDisable: () -> Unit = {},
    val onSubmitDatabase: (String) -> Unit = {},
    val onDatabaseInputChanged: () -> Unit = {},
    val onRecheckDatabase: () -> Unit = {},
    val onRetryFailed: () -> Unit = {},
    val onOpenRestore: () -> Unit = {},
    val onPullEnabledChange: (Boolean) -> Unit = {},
)

/** Stateless backup settings UI. */
@Composable
fun BackupSettingsContent(
    state: BackupSettingsState,
    callbacks: BackupSettingsCallbacks,
    modifier: Modifier = Modifier,
    loginRequired: Boolean = false,
) {
    SettingsScaffold(stringResource(R.string.backup_title), callbacks.onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SwitchCard(state, callbacks)
            PullCard(state, callbacks)
            DatabaseCard(state, callbacks)
            RecordsCard(state, callbacks, loginRequired)
            RestoreCard(state, callbacks)
        }
    }
    if (state.confirmEnable) EnableDialog(callbacks)
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })

@Composable
private fun SwitchCard(state: BackupSettingsState, cb: BackupSettingsCallbacks) {
    val canEnable = state.enabled || (state.databaseId != null && state.status != BackupDbStatus.CHECKING)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(
                        value = state.enabled, enabled = canEnable, role = Role.Switch,
                        onValueChange = { on -> if (on) cb.onRequestEnable() else cb.onDisable() },
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.backup_switch_title), Modifier.weight(1f))
                Switch(checked = state.enabled, onCheckedChange = null, enabled = canEnable)
            }
            if (!canEnable) Text(stringResource(R.string.backup_switch_off_hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private val CHECKED_TIME: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun PullCard(state: BackupSettingsState, cb: BackupSettingsCallbacks) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(value = state.pullEnabled, enabled = state.enabled, role = Role.Switch, onValueChange = cb.onPullEnabledChange),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.backup_pull_title), Modifier.weight(1f))
                Switch(checked = state.pullEnabled, onCheckedChange = null, enabled = state.enabled)
            }
            Text(stringResource(R.string.backup_pull_info), style = MaterialTheme.typography.bodySmall)
            if (!state.enabled) {
                Text(stringResource(R.string.backup_pull_off_hint), style = MaterialTheme.typography.bodySmall)
            } else if (state.pullEnabled) {
                val at = state.lastCheckedAt
                Text(
                    if (at == null) stringResource(R.string.backup_pull_never)
                    else stringResource(R.string.backup_pull_last, CHECKED_TIME.format(at.atZone(java.time.ZoneId.systemDefault()))),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (state.pullFailed) Text(stringResource(R.string.backup_pull_failed), style = MaterialTheme.typography.bodyMedium)
                if (state.importableCount > 0) {
                    Text(stringResource(R.string.backup_pull_importable, state.importableCount), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun EnableDialog(cb: BackupSettingsCallbacks) {
    var includePast by rememberSaveable { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = cb.onDismissEnable,
        title = { Text(stringResource(R.string.backup_enable_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.backup_enable_body))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = includePast, role = Role.Checkbox, onValueChange = { includePast = it }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = includePast, onCheckedChange = null)
                    Text(stringResource(R.string.backup_enable_past), Modifier.padding(start = 8.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = { cb.onConfirmEnable(includePast) }) { Text(stringResource(R.string.backup_enable_confirm)) } },
        dismissButton = { TextButton(onClick = cb.onDismissEnable) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun DatabaseCard(state: BackupSettingsState, cb: BackupSettingsCallbacks) {
    var input by rememberSaveable { mutableStateOf("") } // a database URL/id is not a secret
    val inputError = state.dbInputError || state.sameAsMemoryDb
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(stringResource(R.string.backup_db_title))
            Text(stringResource(R.string.backup_db_info), style = MaterialTheme.typography.bodyMedium)
            StatusBanner(state.status)
            val id = state.databaseId
            Text(
                if (id == null) stringResource(R.string.backup_db_none) else stringResource(R.string.backup_db_current, id),
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = input,
                onValueChange = { input = it; cb.onDatabaseInputChanged() },
                label = { Text(stringResource(R.string.backup_db_input_label)) },
                isError = inputError,
                supportingText = if (inputError) {
                    {
                        Text(
                            stringResource(if (state.sameAsMemoryDb) R.string.backup_db_same_as_memory else R.string.backup_db_input_error),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                } else null,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { cb.onSubmitDatabase(input) },
                enabled = state.status != BackupDbStatus.CHECKING,
                modifier = Modifier.sizeIn(minHeight = 48.dp),
            ) { Text(stringResource(R.string.backup_db_save)) }
            if (id != null) {
                OutlinedButton(onClick = cb.onRecheckDatabase, enabled = state.status != BackupDbStatus.CHECKING, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.backup_db_recheck))
                }
            }
        }
    }
}

@Composable
private fun StatusBanner(status: BackupDbStatus) {
    val (text, isError) = when (status) {
        BackupDbStatus.NONE -> return
        BackupDbStatus.CHECKING -> R.string.backup_status_checking to false
        BackupDbStatus.READY -> R.string.backup_status_ready to false
        BackupDbStatus.TRANSIENT -> R.string.backup_status_transient to true
        BackupDbStatus.PERMANENT -> R.string.backup_status_permanent to true
    }
    val colors = if (isError) {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
    } else CardDefaults.cardColors()
    Card(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, colors = colors) {
        Text(stringResource(text), Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RecordsCard(state: BackupSettingsState, cb: BackupSettingsCallbacks, loginRequired: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(stringResource(R.string.backup_records_title))
            if (loginRequired) NotionLoginRequired()
            Text(stringResource(R.string.backup_records_pending, state.pending))
            Text(stringResource(R.string.backup_records_failed, state.failed))
            OutlinedButton(onClick = cb.onRetryFailed, enabled = state.failed > 0, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.backup_retry_failed))
            }
            state.retriedCount?.let {
                Text(stringResource(R.string.backup_retry_done, it), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
}

@Composable
private fun RestoreCard(state: BackupSettingsState, cb: BackupSettingsCallbacks) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            OutlinedButton(
                onClick = cb.onOpenRestore,
                enabled = state.status == BackupDbStatus.READY && state.databaseId != null,
                modifier = Modifier.sizeIn(minHeight = 48.dp),
            ) { Text(stringResource(R.string.backup_restore_open)) }
        }
    }
}
