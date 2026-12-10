package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.openminis.app.agent.SecretRedactor
import com.openminis.app.agent.ShellGrants

/**
 * [T-coding-m13-grants] [T-coding-m13-redact] Two sections for Settings ›
 * Agent Tools, kept in their own file so the screen itself gains one line:
 *  - the command prefixes the user chose to always allow, per project, each
 *    removable with a tap (shown only when there are any);
 *  - the switch for masking secrets in command output.
 * Strings are literals, like the "Shell approval" section beside them.
 */
@Composable
internal fun HarnessSettingsSections() {
    val context = LocalContext.current
    val grantsVersion by ShellGrants.version.collectAsState()
    val projects = remember(grantsVersion) { ShellGrants.all(context) }
    var redact by remember { mutableStateOf(SecretRedactor.isEnabled(context)) }

    if (projects.isNotEmpty()) {
        val rows = projects.flatMap { (dir, grants) -> grants.map { dir to it } }
        SettingsSection(
            header = "Remembered shell approvals",
            footer = "Commands starting with these words run without asking in that project, when " +
                "\"Ask before any command that changes things\" is on. Risky commands still ask every time. " +
                "Tap one to remove it.",
        ) {
            rows.forEachIndexed { index, (dir, grant) ->
                SettingsValueRow(
                    title = grant,
                    value = "Remove",
                    subtitle = dir,
                    onClick = { ShellGrants.remove(context, dir, grant) },
                    showDivider = index < rows.size - 1,
                )
            }
        }
    }
    SettingsSection(
        footer = "Replaces API keys, tokens, passwords and private keys in what shell commands print with " +
            "${SecretRedactor.MASK} before the model sees it. Files the agent reads with file_read are not changed.",
    ) {
        SettingsSwitchRow(
            title = "Hide secrets in command output",
            checked = redact,
            onCheckedChange = {
                redact = it
                SecretRedactor.setEnabled(context, it)
            },
            showDivider = false,
        )
    }
    // [T-coding-m14-harness] Verification reminder, background jobs, hooks.
    HarnessM14SettingsSections()
}
