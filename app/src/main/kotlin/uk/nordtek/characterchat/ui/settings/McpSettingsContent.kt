package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.mcp.McpAuth

/** Everything the MCP settings screens can ask of their owner. Defaults are no-ops (tests, previews). */
data class McpSettingsCallbacks(
    val onBack: () -> Unit = {},
    // list
    val onAdd: () -> Unit = {},
    val onEdit: (String) -> Unit = {},
    val onSetEnabled: (String, Boolean) -> Unit = { _, _ -> },
    val onViewTools: (String) -> Unit = {},
    val onLogin: (String) -> Unit = {},
    val onRequestLogout: (String) -> Unit = {},
    val onConfirmLogout: () -> Unit = {},
    val onDismissLogout: () -> Unit = {},
    val onRequestDelete: (String) -> Unit = {},
    val onConfirmDelete: () -> Unit = {},
    val onDismissDelete: () -> Unit = {},
    val onDismissCredentialsCleared: () -> Unit = {},
    // form
    val onCloseForm: () -> Unit = {},
    val onNameChange: (String) -> Unit = {},
    val onUrlChange: (String) -> Unit = {},
    val onAuthChange: (McpAuth) -> Unit = {},
    val onFormEnabledChange: (Boolean) -> Unit = {},
    val onTokenEdited: () -> Unit = {},
    /** The raw token leaves the composable only through this call. */
    val onSave: (token: String, warningAccepted: Boolean) -> Unit = { _, _ -> },
    val onDismissNotionWarning: () -> Unit = {},
    // tools
    val onCloseTools: () -> Unit = {},
    val onToolToggle: (String, Boolean) -> Unit = { _, _ -> },
)

object McpTags {
    const val NAME = "mcp_name"
    const val URL = "mcp_url"
    const val TOKEN = "mcp_token"
    const val FAB = "mcp_fab"
    fun rowSwitch(id: String) = "mcp_switch_$id"
    fun toolSwitch(name: String) = "mcp_tool_switch_$name"
}

/** Stateless MCP settings UI: the server list, or the open add/edit form, or the open tool list. */
@Composable
fun McpSettingsContent(state: McpSettingsState, cb: McpSettingsCallbacks, modifier: Modifier = Modifier) {
    val form = state.form
    val tools = state.tools
    when {
        form != null -> McpFormContent(form, cb, modifier)
        tools != null -> McpToolsContent(tools, cb, modifier)
        else -> McpListContent(state, cb, modifier)
    }
    state.confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = cb.onDismissDelete,
            title = { Text(stringResource(R.string.mcp_delete_title, p.name)) },
            text = { Text(stringResource(R.string.mcp_delete_body)) },
            confirmButton = { TextButton(onClick = cb.onConfirmDelete, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.mcp_action_delete)) } },
            dismissButton = { TextButton(onClick = cb.onDismissDelete, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    state.confirmLogout?.let { p ->
        AlertDialog(
            onDismissRequest = cb.onDismissLogout,
            title = { Text(stringResource(R.string.mcp_logout_title, p.name)) },
            text = { Text(stringResource(R.string.mcp_logout_body)) },
            confirmButton = { TextButton(onClick = cb.onConfirmLogout, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.mcp_action_logout)) } },
            dismissButton = { TextButton(onClick = cb.onDismissLogout, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (state.credentialsClearedDialog) {
        AlertDialog(
            onDismissRequest = cb.onDismissCredentialsCleared,
            title = { Text(stringResource(R.string.mcp_credentials_cleared_title)) },
            text = { Text(stringResource(R.string.mcp_credentials_cleared)) },
            confirmButton = { TextButton(onClick = cb.onDismissCredentialsCleared, modifier = Modifier.sizeIn(minHeight = 48.dp)) { Text(stringResource(R.string.mcp_ok)) } },
        )
    }
}

@Composable
private fun McpListContent(state: McpSettingsState, cb: McpSettingsCallbacks, modifier: Modifier) {
    SettingsScaffold(
        title = stringResource(R.string.mcp_title),
        onBack = cb.onBack,
        modifier = modifier,
        fab = {
            ExtendedFloatingActionButton(onClick = cb.onAdd, modifier = Modifier.testTag(McpTags.FAB)) {
                Text(stringResource(R.string.mcp_add))
            }
        },
    ) {
        if (state.loaded && state.rows.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.mcp_empty), style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.rows, key = { it.id }) { row -> McpServerCard(row, cb) }
            }
        }
    }
}

@Composable
private fun McpServerCard(row: McpServerRow, cb: McpSettingsCallbacks) {
    val enableDesc = stringResource(R.string.mcp_enable_desc, row.name)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 12.dp, end = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 2)
                Switch(
                    checked = row.enabled,
                    onCheckedChange = { cb.onSetEnabled(row.id, it) },
                    modifier = Modifier.testTag(McpTags.rowSwitch(row.id)).semantics { contentDescription = enableDesc },
                )
                RowMenu(row, cb)
            }
            Text("${row.host} · ${authLabel(row.auth)}", style = MaterialTheme.typography.bodyMedium, maxLines = 2)
            val login = loginLabel(row.login)
            if (login != null) Text(login, style = MaterialTheme.typography.bodySmall)
            if (row.excludedFromLlm || row.isNotion) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (row.isNotion) Badge(stringResource(R.string.mcp_badge_notion), MaterialTheme.colorScheme.secondaryContainer)
                    if (row.excludedFromLlm) Badge(stringResource(R.string.mcp_badge_excluded), MaterialTheme.colorScheme.errorContainer)
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: androidx.compose.ui.graphics.Color) {
    Surface(color = color, shape = MaterialTheme.shapes.small) {
        Text(text, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

@Composable
private fun RowMenu(row: McpServerRow, cb: McpSettingsCallbacks) {
    var open by remember { mutableStateOf(false) }
    val desc = stringResource(R.string.mcp_menu_desc, row.name)
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = desc }) { Text("⋮") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.mcp_action_edit)) }, onClick = { open = false; cb.onEdit(row.id) })
            DropdownMenuItem(text = { Text(stringResource(R.string.mcp_action_tools)) }, onClick = { open = false; cb.onViewTools(row.id) })
            if (row.auth == McpAuth.OAUTH) {
                if (row.login == McpLoginState.LOGGED_IN) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.mcp_action_logout)) }, onClick = { open = false; cb.onRequestLogout(row.id) })
                } else {
                    DropdownMenuItem(text = { Text(stringResource(R.string.mcp_action_login)) }, onClick = { open = false; cb.onLogin(row.id) })
                }
            }
            DropdownMenuItem(text = { Text(stringResource(R.string.mcp_action_delete)) }, onClick = { open = false; cb.onRequestDelete(row.id) })
        }
    }
}

@Composable
internal fun authLabel(auth: McpAuth): String = stringResource(
    when (auth) {
        McpAuth.NONE -> R.string.mcp_auth_none
        McpAuth.BEARER -> R.string.mcp_auth_bearer
        McpAuth.OAUTH -> R.string.mcp_auth_oauth
    },
)

@Composable
private fun loginLabel(login: McpLoginState): String? = when (login) {
    McpLoginState.NOT_NEEDED -> null
    McpLoginState.LOGGED_IN -> stringResource(R.string.mcp_login_logged_in)
    McpLoginState.LOGGED_OUT -> stringResource(R.string.mcp_login_logged_out)
    McpLoginState.TOKEN_SET -> stringResource(R.string.mcp_login_token_set)
    McpLoginState.TOKEN_UNSET -> stringResource(R.string.mcp_login_token_unset)
}
