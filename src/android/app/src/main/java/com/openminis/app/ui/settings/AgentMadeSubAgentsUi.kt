package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.AgentMadeSubAgents
import com.openminis.app.tools.SubAgentDefineTool

// [T-coding-m13-subagent-define] The Settings > Sub Agents pieces for sub agents
// the agent defined itself. Kept in this file so SubAgentsScreen.kt only gains
// call sites. Strings are hardcoded English, as in the fork's other own files.

/** The "Agent-made" chip next to a roster row's name; same metrics as the "Built-in" chip. */
@Composable
internal fun AgentMadeBadge() {
    Spacer(Modifier.width(6.dp))
    Text(
        "Agent-made",
        fontSize = 10.sp,
        lineHeight = 11.sp,
        style = LocalTextStyle.current.copy(
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        ),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .background(
                MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                RoundedCornerShape(50),
            )
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** The switch that lets the agent define sub agents, shown under the roster. */
@Composable
internal fun AgentMadeSubAgentsSwitchSection() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(AgentMadeSubAgents.isEnabled(context)) }
    SettingsSection(
        header = "Agent-made sub agents",
        footer = "When on, the assistant can add up to ${AgentMadeSubAgents.MAX_DEFINITIONS} sub agents of its own to this list " +
            "(tool: ${SubAgentDefineTool.NAME}). They are marked Agent-made, and you can edit or delete them like your own. " +
            "When off, it cannot create or change any, and the ones it already made are not offered to it.",
    ) {
        SettingsSwitchRow(
            title = "Let the assistant create sub agents",
            checked = enabled,
            onCheckedChange = {
                enabled = it
                AgentMadeSubAgents.setEnabled(context, it)
            },
            showDivider = false,
        )
    }
}

/**
 * The extra section of an agent-made definition's editor: what it is, and its
 * tool allowlist. Renders nothing for a definition the user created.
 */
@Composable
internal fun AgentMadeSubAgentDetailSection(agentId: String) {
    val context = LocalContext.current
    val entry = remember(agentId) { AgentMadeSubAgents.entries(context).firstOrNull { it.id == agentId } } ?: return
    val grantable = remember { SubAgentDefineTool.grantableTools() }
    var tools by remember(agentId) { mutableStateOf(entry.tools) }

    fun save(next: List<String>?) {
        tools = next
        AgentMadeSubAgents.setTools(context, agentId, next)
    }

    SettingsSection(
        header = "Agent-made",
        footer = "The assistant created this sub agent. With the limit on, runs of it get only the tools switched on below; " +
            "any other tool is removed and refused. If the terminal (shell_execute) is allowed it can still do most of what the other tools do. " +
            "The sentence about tools in the instructions above is not rewritten when you change this.",
    ) {
        val current = tools
        SettingsSwitchRow(
            title = "Limit its tools",
            checked = current != null,
            onCheckedChange = { on -> save(if (on) grantable else null) },
            showDivider = current != null,
        )
        if (current != null) {
            // Names stored but unknown to this build stay visible so they can be switched off.
            val names = grantable + current.filter { it !in grantable }
            names.forEachIndexed { i, name ->
                SettingsSwitchRow(
                    title = name,
                    checked = name in current,
                    onCheckedChange = { on ->
                        save(if (on) names.filter { it == name || it in current } else current.filter { it != name })
                    },
                    showDivider = i < names.lastIndex,
                )
            }
        }
    }
}
