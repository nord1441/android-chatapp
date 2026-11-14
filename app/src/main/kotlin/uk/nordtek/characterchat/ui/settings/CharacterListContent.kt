package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.character.Character

data class CharacterListCallbacks(
    val onBack: () -> Unit = {},
    val onNew: () -> Unit = {},
    val onEdit: (Long) -> Unit = {},
    val onSelect: (Long) -> Unit = {},
    val onRequestDelete: (Long) -> Unit = {},
    val onConfirmDelete: () -> Unit = {},
    val onDismissDelete: () -> Unit = {},
    val onImportCard: () -> Unit = {},
)

/** Stateless character list: cards with select / edit / delete, a FAB for a new character, an empty state. */
@Composable
fun CharacterListContent(state: CharacterListState, cb: CharacterListCallbacks, modifier: Modifier = Modifier) {
    SettingsScaffold(
        title = stringResource(R.string.character_title),
        onBack = cb.onBack,
        modifier = modifier,
        fab = { ExtendedFloatingActionButton(onClick = cb.onNew) { Text(stringResource(R.string.character_new)) } },
        actions = { TextButton(onClick = cb.onImportCard, enabled = !state.importing) { Text(stringResource(R.string.character_import_card)) } },
    ) {
        Column(Modifier.fillMaxSize()) {
            if (state.importing) {
                Text(stringResource(R.string.character_import_busy), modifier = Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite })
            }
            state.importProblem?.let {
                Text(
                    cardProblemText(it),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    !state.loaded -> Unit
                    state.characters.isEmpty() -> Text(
                        stringResource(R.string.character_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(24.dp),
                    )
                    else -> LazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp), // clear of the FAB
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(state.characters, key = { it.id }) { c -> CharacterCard(c, c.id == state.selectedId, cb) }
                    }
                }
            }
            if (state.actionFailed) {
                Text(
                    stringResource(R.string.character_action_failed),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
    state.confirmDelete?.let { (_, name) ->
        AlertDialog(
            onDismissRequest = cb.onDismissDelete,
            title = { Text(stringResource(R.string.character_delete_title, name)) },
            text = { Text(stringResource(R.string.character_delete_body)) },
            confirmButton = { TextButton(onClick = cb.onConfirmDelete) { Text(stringResource(R.string.common_delete)) } },
            dismissButton = { TextButton(onClick = cb.onDismissDelete) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CharacterCard(c: Character, selected: Boolean, cb: CharacterListCallbacks) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(c.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (selected) Text(stringResource(R.string.character_in_use), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Text(
                stringResource(if (c.modelPmx != null) R.string.character_model_loaded else R.string.character_model_missing),
                style = MaterialTheme.typography.labelMedium,
                color = if (c.modelPmx != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
            Text(
                c.persona.ifBlank { stringResource(R.string.character_persona_none) },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { cb.onSelect(c.id) }, enabled = !selected, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.character_action_select))
                }
                OutlinedButton(onClick = { cb.onEdit(c.id) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.character_action_edit))
                }
                OutlinedButton(onClick = { cb.onRequestDelete(c.id) }, modifier = Modifier.sizeIn(minHeight = 48.dp)) {
                    Text(stringResource(R.string.character_action_delete))
                }
            }
        }
    }
}
