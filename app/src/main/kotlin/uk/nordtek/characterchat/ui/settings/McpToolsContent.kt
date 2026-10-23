package uk.nordtek.characterchat.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import uk.nordtek.characterchat.R

/**
 * Tool list of one server. Names and descriptions come from an untrusted server and are shown as plain [Text]
 * (already sanitized and truncated by the view model); nothing here interprets markup or links.
 */
@Composable
internal fun McpToolsContent(tools: McpToolsState, cb: McpSettingsCallbacks, modifier: Modifier = Modifier) {
    SettingsScaffold(stringResource(R.string.mcp_tools_title, tools.serverName), cb.onCloseTools, modifier) {
        when (tools.status) {
            McpToolsStatus.LOADING -> Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                CircularProgressIndicator()
                Text(stringResource(R.string.mcp_tools_loading), modifier = Modifier.padding(top = 12.dp))
            }
            McpToolsStatus.UNAUTHORIZED -> Message(R.string.mcp_tools_unauthorized)
            McpToolsStatus.TIMEOUT -> Message(R.string.mcp_tools_timeout)
            McpToolsStatus.ERROR -> Message(R.string.mcp_tools_error)
            McpToolsStatus.EMPTY -> Message(R.string.mcp_tools_empty)
            McpToolsStatus.LOADED, McpToolsStatus.FIXED -> {
                val fixed = tools.status == McpToolsStatus.FIXED
                LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fixed) item { Text(stringResource(R.string.mcp_tools_notion_fixed), style = MaterialTheme.typography.bodyMedium) }
                    items(tools.tools, key = { it.name }) { tool ->
                        val desc = stringResource(R.string.mcp_enable_desc, tool.displayName)
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(tool.displayName, style = MaterialTheme.typography.titleSmall)
                                if (tool.description.isNotEmpty()) Text(tool.description, style = MaterialTheme.typography.bodySmall)
                            }
                            if (!fixed) {
                                Switch(
                                    checked = tool.enabled,
                                    onCheckedChange = { cb.onToolToggle(tool.name, it) },
                                    modifier = Modifier.testTag(McpTags.toolSwitch(tool.name)).semantics { contentDescription = desc },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Message(res: Int) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text(stringResource(res), style = MaterialTheme.typography.bodyLarge)
    }
}
