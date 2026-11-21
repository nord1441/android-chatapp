package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.memory.backup.RestoreCandidate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class BackupRestoreCallbacks(
    val onBack: () -> Unit = {},
    val onSelect: (RestoreCandidate) -> Unit = {},
    val onLoadMore: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onPick: (Long) -> Unit = {},
    val onCancelPick: () -> Unit = {},
)

private val WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** Stateless restore UI. Only the listing's title / character / date / count and fixed texts are ever shown. */
@Composable
fun BackupRestoreContent(
    state: BackupRestoreState, callbacks: BackupRestoreCallbacks, modifier: Modifier = Modifier, zone: ZoneId = ZoneId.systemDefault(),
) {
    SettingsScaffold(stringResource(R.string.restore_title), callbacks.onBack, modifier) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.message?.let { m ->
                item("message") {
                    Text(
                        stringResource(messageRes(m)), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            state.listError?.let { e ->
                item("error") {
                    Card(
                        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(if (e == RestoreListError.PERMANENT) R.string.restore_list_permanent else R.string.restore_list_transient))
                            OutlinedButton(onClick = callbacks.onRetry, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.restore_retry)) }
                        }
                    }
                }
            }
            if (state.items.isEmpty() && !state.loading && state.listError == null) {
                item("empty") { Text(stringResource(R.string.restore_empty)) }
            }
            items(state.items, key = { it.summary.pageId }) { c -> Entry(c, state.importing, zone, callbacks.onSelect) }
            if (state.loading) item("loading") { Text(stringResource(R.string.restore_loading), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            if (state.nextCursor != null && !state.loading) {
                item("more") {
                    OutlinedButton(onClick = callbacks.onLoadMore, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.restore_load_more)) }
                }
            }
        }
    }
    state.pickFor?.let { Picker(state, callbacks) }
}

@Composable
private fun Entry(c: RestoreCandidate, busy: Boolean, zone: ZoneId, onSelect: (RestoreCandidate) -> Unit) {
    val s = c.summary
    val modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).let { if (!c.alreadyImported && !busy) it.clickable { onSelect(c) } else it }
    Card(modifier) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(s.title.ifBlank { s.characterName }, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(s.characterName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.restore_entry_meta, WHEN.format(s.lastUpdated.atZone(zone)), s.messageCount),
                style = MaterialTheme.typography.bodySmall,
            )
            if (c.alreadyImported) Text(stringResource(R.string.restore_already_imported), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun Picker(state: BackupRestoreState, cb: BackupRestoreCallbacks) {
    AlertDialog(
        onDismissRequest = cb.onCancelPick,
        title = { Text(stringResource(R.string.restore_pick_title)) },
        text = {
            if (state.characters.isEmpty()) {
                Text(stringResource(R.string.restore_pick_none))
            } else {
                Column {
                    Text(stringResource(R.string.restore_pick_body))
                    state.characters.forEach { ch ->
                        TextButton(onClick = { cb.onPick(ch.id) }, modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)) { Text(ch.displayName) }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = cb.onCancelPick) { Text(stringResource(R.string.common_cancel)) } },
    )
}

private fun messageRes(m: RestoreMessage): Int = when (m) {
    RestoreMessage.IMPORTED -> R.string.restore_done
    RestoreMessage.ALREADY_IMPORTED -> R.string.restore_msg_already
    RestoreMessage.REJECTED_VERSION -> R.string.restore_msg_version
    RestoreMessage.REJECTED_CORRUPT -> R.string.restore_msg_corrupt
    RestoreMessage.REJECTED_TOO_LARGE -> R.string.restore_msg_too_large
    RestoreMessage.FAILED -> R.string.restore_msg_failed
}
