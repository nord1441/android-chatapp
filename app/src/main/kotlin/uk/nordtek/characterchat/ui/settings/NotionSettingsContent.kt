package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R

data class NotionSettingsCallbacks(
    val onBack: () -> Unit = {},
    val onConnect: () -> Unit = {},
    val onRequestLogout: () -> Unit = {},
    val onConfirmLogout: () -> Unit = {},
    val onDismissLogout: () -> Unit = {},
    val onSubmitDatabase: (String) -> Unit = {},
    val onDatabaseInputChanged: () -> Unit = {},
    val onRecheckDatabase: () -> Unit = {},
    val onRequestClearDatabase: () -> Unit = {},
    val onConfirmClearDatabase: () -> Unit = {},
    val onDismissClearDatabase: () -> Unit = {},
    val onRetryFailed: () -> Unit = {},
)

/** Stateless Notion settings UI. */
@Composable
fun NotionSettingsContent(
    state: NotionSettingsState,
    callbacks: NotionSettingsCallbacks,
    modifier: Modifier = Modifier,
    loginRequired: Boolean = false,
) {
    SettingsScaffold(stringResource(R.string.notion_title), callbacks.onBack, modifier) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ConnectionCard(state, callbacks)
            DatabaseCard(state, callbacks)
            RecordsCard(state, callbacks, loginRequired)
        }
    }
    if (state.confirmLogout) {
        AlertDialog(
            onDismissRequest = callbacks.onDismissLogout,
            title = { Text(stringResource(R.string.notion_logout_title)) },
            text = { Text(stringResource(R.string.notion_logout_body)) },
            confirmButton = { TextButton(onClick = callbacks.onConfirmLogout) { Text(stringResource(R.string.notion_logout)) } },
            dismissButton = { TextButton(onClick = callbacks.onDismissLogout) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (state.confirmClearDatabase) {
        AlertDialog(
            onDismissRequest = callbacks.onDismissClearDatabase,
            title = { Text(stringResource(R.string.notion_db_clear_title)) },
            text = { Text(stringResource(R.string.notion_db_clear_body)) },
            confirmButton = { TextButton(onClick = callbacks.onConfirmClearDatabase) { Text(stringResource(R.string.notion_db_clear)) } },
            dismissButton = { TextButton(onClick = callbacks.onDismissClearDatabase) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })

@Composable
private fun ConnectionCard(state: NotionSettingsState, cb: NotionSettingsCallbacks) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(stringResource(R.string.notion_connection_title))
            when (state.connection) {
                NotionConnection.LOGGED_IN -> {
                    Text(stringResource(R.string.notion_connected), style = MaterialTheme.typography.bodyLarge)
                    OutlinedButton(onClick = cb.onRequestLogout, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                        Text(stringResource(R.string.notion_logout))
                    }
                }
                else -> {
                    Text(stringResource(R.string.notion_not_connected), style = MaterialTheme.typography.bodyLarge)
                    Button(
                        onClick = cb.onConnect,
                        enabled = !state.connecting && state.connection != NotionConnection.LOADING,
                        modifier = Modifier.sizeIn(minHeight = 48.dp),
                    ) { Text(stringResource(R.string.notion_connect)) }
                }
            }
            if (state.notice == NotionNotice.CONNECT_FAILED) {
                Text(stringResource(R.string.notion_connect_failed), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
}

@Composable
private fun DatabaseCard(state: NotionSettingsState, cb: NotionSettingsCallbacks) {
    var input by rememberSaveable { mutableStateOf("") } // a database URL/id is not a secret
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(stringResource(R.string.notion_db_title))
            Text(stringResource(R.string.notion_permissions), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.notion_protected_columns), style = MaterialTheme.typography.bodyMedium)
            StatusBanner(state.dbStatus)
            val id = state.databaseId
            Text(
                if (id == null) stringResource(R.string.notion_db_none) else stringResource(R.string.notion_db_current, id),
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = input,
                onValueChange = { input = it; cb.onDatabaseInputChanged() },
                label = { Text(stringResource(R.string.notion_db_input_label)) },
                isError = state.dbInputError || state.sameAsBackupDb,
                supportingText = if (state.dbInputError || state.sameAsBackupDb) {
                    { Text(stringResource(if (state.sameAsBackupDb) R.string.notion_db_same_as_backup else R.string.notion_db_input_error), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                } else null,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { cb.onSubmitDatabase(input) },
                enabled = state.dbStatus != DbStatus.CHECKING,
                modifier = Modifier.sizeIn(minHeight = 48.dp),
            ) { Text(stringResource(R.string.notion_db_save)) }
            if (id != null) {
                OutlinedButton(onClick = cb.onRecheckDatabase, enabled = state.dbStatus != DbStatus.CHECKING, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.notion_db_recheck))
                }
                OutlinedButton(onClick = cb.onRequestClearDatabase, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.notion_db_clear))
                }
            }
        }
    }
}

@Composable
private fun StatusBanner(status: DbStatus) {
    val (text, hint, isError) = when (status) {
        DbStatus.NONE -> return
        DbStatus.CHECKING -> Triple(R.string.notion_status_checking, null, false)
        DbStatus.READY -> Triple(R.string.notion_status_ready, null, false)
        DbStatus.UNREADABLE -> Triple(R.string.notion_status_unreadable, R.string.notion_status_unreadable_hint, true)
        DbStatus.TRANSIENT -> Triple(R.string.notion_status_transient, null, true)
        DbStatus.PERMANENT -> Triple(R.string.notion_status_permanent, null, true)
    }
    val colors = if (isError) {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
    } else CardDefaults.cardColors()
    Card(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, colors = colors) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
            if (hint != null) Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RecordsCard(state: NotionSettingsState, cb: NotionSettingsCallbacks, loginRequired: Boolean) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle(stringResource(R.string.notion_records_title))
            if (loginRequired) NotionLoginRequired()
            Text(stringResource(R.string.notion_records_pending, state.pending))
            Text(stringResource(R.string.notion_records_failed, state.failed))
            OutlinedButton(onClick = cb.onRetryFailed, enabled = state.failed > 0, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                Text(stringResource(R.string.notion_retry_failed))
            }
            state.retriedCount?.let {
                Text(stringResource(R.string.notion_retry_done, it), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
}
