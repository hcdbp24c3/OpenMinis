package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.openminis.app.mcp.McpToolPrefs

/**
 * [T-coding-m15-mcp-tokens] The per-tool switch shown on each row of the MCP
 * Test sheet's tool list. Off = the agent never sees the tool (it is left out
 * of `minis-mcp-cli tools` / `schema`) and cannot call it, so it costs no
 * tokens. Takes effect on the agent's next command; no restart needed.
 */
internal const val MCP_TOOL_SWITCH_HINT =
    "Switch a tool off to hide it from the agent: it is no longer listed and cannot be called. " +
        "\"Try tool\" here still works."

@Composable
internal fun McpToolSwitch(serverId: String, toolName: String) {
    val context = LocalContext.current
    val prefs = remember(context) { McpToolPrefs.forContext(context) }
    var enabled by remember(serverId, toolName) { mutableStateOf(prefs.isEnabled(serverId, toolName)) }
    SettingsSwitch(
        checked = enabled,
        onCheckedChange = { on ->
            enabled = on
            prefs.setEnabled(serverId, toolName, on)
        },
    )
}
