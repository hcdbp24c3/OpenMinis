package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import com.openminis.app.agent.ShellPolicy

/**
 * Settings › Agent Tools: the prefixes remembered for one chat, with
 * revoke. Per-project "always allow" grants are listed (and revoked) in
 * [HarnessSettingsSections]. Shown only when there are any.
 */
@Composable
internal fun SessionGrantsSection() {
    val sessionGrants by ShellPolicy.sessionGrants.collectAsState()
    val sessionRows = sessionGrants.entries
        .filter { it.value.isNotEmpty() }
        .flatMap { (sid, prefixes) -> prefixes.map { sid to it } }
    if (sessionRows.isEmpty()) return
    SettingsSection(
        header = stringResource(R.string.perm_session_title),
        footer = stringResource(R.string.perm_session_footer),
    ) {
        sessionRows.forEachIndexed { index, (sid, prefix) ->
            // The key is session + scope (project/host); show both so a
            // remember's reach is visible before revoke.
            val scope = sid.substringAfter('\u0000', "")
            SettingsValueRow(
                title = prefix,
                value = stringResource(R.string.perm_rule_remove),
                subtitle = stringResource(R.string.perm_session_chat, sid.take(8)) +
                    if (scope.isEmpty()) "" else " \u00b7 $scope",
                onClick = { ShellPolicy.removeSessionGrant(sid, prefix) },
                showDivider = index < sessionRows.size - 1,
            )
        }
    }
}
