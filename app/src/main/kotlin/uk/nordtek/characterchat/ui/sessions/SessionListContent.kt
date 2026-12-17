package uk.nordtek.characterchat.ui.sessions

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R

class SessionListCallbacks(
    val onBack: () -> Unit = {},
    val onNew: () -> Unit = {},
    val onSelectGroup: (GroupKey) -> Unit = {},
    val onResume: (Long) -> Unit = {},
    val onRequestDelete: (Long) -> Unit = {},
    val onConfirmDelete: () -> Unit = {},
    val onDismissDelete: () -> Unit = {},
)

/** The past-conversation list. Stateless; [snackbarHost] shows the screen's one-shot messages. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionListContent(
    state: SessionListState,
    cb: SessionListCallbacks,
    modifier: Modifier = Modifier,
    snackbarHost: SnackbarHostState = remember { SnackbarHostState() },
) {
    val back = stringResource(R.string.nav_back)
    val deletedName = stringResource(R.string.sessions_character_deleted)
    val openedGroup = state.groups.firstOrNull { it.key == state.selected }
    val title = if (state.selected == null) stringResource(R.string.sessions_title) else (openedGroup?.name ?: deletedName)
    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHost) },
        topBar = {
            TopAppBar(
                title = { Text(title, Modifier.semantics { heading() }) },
                navigationIcon = {
                    IconButton(onClick = cb.onBack, modifier = Modifier.semantics { contentDescription = back }) { Text("←") }
                },
                actions = { TextButton(onClick = cb.onNew) { Text(stringResource(R.string.sessions_new)) } },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                !state.loaded -> Unit
                state.groups.isEmpty() -> Text(
                    stringResource(R.string.sessions_empty),
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    style = MaterialTheme.typography.bodyLarge,
                )
                state.selected == null -> LazyColumn(Modifier.fillMaxSize()) {
                    items(state.groups, key = { it.key.characterId ?: -1L }) { group ->
                        GroupRow(group, deletedName, onClick = { cb.onSelectGroup(group.key) })
                        HorizontalDivider()
                    }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(state.visibleItems, key = { it.id }) { item ->
                        SessionRow(item, onResume = { cb.onResume(item.id) }, onDelete = { cb.onRequestDelete(item.id) })
                        HorizontalDivider()
                    }
                }
            }
        }
    }
    if (state.confirmDeleteId != null) {
        AlertDialog(
            onDismissRequest = cb.onDismissDelete,
            text = { Text(stringResource(R.string.sessions_delete_confirm)) },
            confirmButton = { TextButton(onClick = cb.onConfirmDelete) { Text(stringResource(R.string.sessions_delete)) } },
            dismissButton = { TextButton(onClick = cb.onDismissDelete) { Text(stringResource(R.string.sessions_cancel)) } },
        )
    }
}

/** One character of the first level: name, number of sessions, latest activity. */
@Composable
private fun GroupRow(group: CharacterGroup, deletedName: String, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        Text(group.name ?: deletedName, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(stringResource(R.string.sessions_group_count, group.count), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.sessions_group_last, group.lastActivityText), style = MaterialTheme.typography.bodySmall)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionRow(item: SessionItem, onResume: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val deleteLabel = stringResource(R.string.sessions_delete)
    val untitled = stringResource(R.string.sessions_untitled)
    val title = item.title.ifBlank { untitled }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp)
            .combinedClickable(role = Role.Button, onClick = { if (item.canResume) onResume() }, onLongClick = onDelete)
            .semantics(mergeDescendants = true) {
                if (!item.canResume) disabled()
                customActions = listOf(CustomAccessibilityAction(deleteLabel) { onDelete(); true })
            }
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (item.isBranch) Text(stringResource(R.string.sessions_branch_mark), style = MaterialTheme.typography.labelMedium)
            }
            Text(item.characterName ?: stringResource(R.string.sessions_character_deleted), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.sessions_dates, item.startedAtText, item.lastActivityText),
                style = MaterialTheme.typography.bodySmall,
            )
            if (item.isCurrent) Text(stringResource(R.string.sessions_current), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (item.hasNotion) Text(stringResource(R.string.sessions_notion_recorded), style = MaterialTheme.typography.labelSmall)
            if (!item.canResume) Text(stringResource(R.string.sessions_cannot_resume), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Box {
            val menuLabel = stringResource(R.string.sessions_menu, title)
            IconButton(onClick = { menu = true }, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = menuLabel }) {
                Text("⋮")
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(deleteLabel) }, onClick = { menu = false; onDelete() })
            }
        }
    }
}
