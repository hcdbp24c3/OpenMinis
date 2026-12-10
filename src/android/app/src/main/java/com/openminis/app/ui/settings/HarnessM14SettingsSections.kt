package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.openminis.app.agent.HookConfig
import com.openminis.app.agent.HookEngine
import com.openminis.app.agent.ShellJobs
import com.openminis.app.agent.VerificationReminder

/**
 * [T-coding-m14-harness] Settings › Agent Tools: the verification reminder,
 * background shell jobs and hooks. In its own file so the screen's section
 * list gains one line. Strings are literals, like the sections beside them.
 */
@Composable
internal fun HarnessM14SettingsSections() {
    val context = LocalContext.current
    var verify by remember { mutableStateOf(VerificationReminder.isEnabled(context)) }
    var jobs by remember { mutableStateOf(ShellJobs.isEnabled(context)) }
    var hooks by remember { mutableStateOf(HookEngine.isEnabled(context)) }
    val hooksVersion by HookEngine.version.collectAsState()
    val userSources = remember(hooksVersion) { HookEngine.userSources(context) }
    val approved = remember(hooksVersion) { HookEngine.approvedProjects(context).keys.sorted() }

    SettingsSection(
        footer = "When the agent changed files and is about to finish without running or re-reading anything since, " +
            "it is asked once to check its work or to say plainly that it did not. Costs at most one extra model " +
            "request per turn.",
    ) {
        SettingsSwitchRow(
            title = "Remind the agent to verify changes",
            checked = verify,
            onCheckedChange = {
                verify = it
                VerificationReminder.setEnabled(context, it)
            },
            showDivider = false,
        )
    }
    SettingsSection(
        footer = "Lets the agent start a long-running command (a dev server, a watcher, a long build) and keep " +
            "working. Starting one follows the same approval rules as any shell command. Running jobs show above " +
            "the message box with a stop button; they end when you leave the conversation, at their time limit, or " +
            "when Android stops the app. Applies from the next message.",
    ) {
        SettingsSwitchRow(
            title = "Background shell jobs",
            checked = jobs,
            onCheckedChange = {
                jobs = it
                ShellJobs.setEnabled(context, it)
            },
            showDivider = false,
        )
    }
    SettingsSection(
        header = "Hooks",
        footer = "A hook is a shell command written by you (or by a plugin you installed) that the app runs by " +
            "itself in the sandbox, without asking, around the agent's work: before a tool call (a failing hook " +
            "blocks the call), after one, when you send a message, and when a turn ends. Only add hooks you have " +
            "read. Hook files live in the app's hooks.d folder; a project can bring its own in .minis/hooks.json, " +
            "which stays off until you review and approve its exact content in that conversation. Hooks never run " +
            "for sub agents or in plan mode.",
    ) {
        SettingsSwitchRow(
            title = "Run hooks",
            checked = hooks,
            onCheckedChange = {
                hooks = it
                HookEngine.setEnabled(context, it)
            },
            showDivider = userSources.isNotEmpty() || approved.isNotEmpty(),
        )
        userSources.forEachIndexed { index, source ->
            val commands = source.specs.joinToString("\n") { HookConfig.describe(it) }
            SettingsSwitchRow(
                title = if (source.label.isEmpty()) source.key else source.label + " (" + source.key + ")",
                subtitle = if (source.specs.isEmpty()) "No valid hooks in this file" else commands,
                checked = source.active,
                onCheckedChange = { HookEngine.setUserFileEnabled(context, source.key, it) },
                enabled = hooks && source.specs.isNotEmpty(),
                showDivider = index < userSources.size - 1 || approved.isNotEmpty(),
            )
        }
        approved.forEachIndexed { index, dir ->
            SettingsValueRow(
                title = "Project hooks approved",
                value = "Revoke",
                subtitle = dir,
                onClick = { HookEngine.revokeProject(context, dir) },
                showDivider = index < approved.size - 1,
            )
        }
    }
}
