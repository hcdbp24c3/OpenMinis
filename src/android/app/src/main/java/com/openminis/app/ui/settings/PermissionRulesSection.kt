package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.agent.PermissionRules
import com.openminis.app.agent.ShellGrants

/**
 * [batch2-permissions] Settings › Agent Tools: permission presets, the safe
 * categories each project allows, a rule editor for remembered prefixes, and
 * session remembers with revoke. The three ordinary presets keep asking before
 * risky, network and vault-env commands; FULL_ACCESS is an explicit, confirmed
 * opt-out that skips shell approvals.
 */
@Composable
internal fun PermissionRulesSection() {
    val context = LocalContext.current
    val version by PermissionRules.version.collectAsState()
    val grantsVersion by ShellGrants.version.collectAsState()
    val sessionGrants by PermissionRules.sessionGrants.collectAsState()
    val preset = remember(version) { PermissionRules.currentPreset(context) }
    val categoryChoices = remember(version) { PermissionRules.categoryChoices(context) }
    val grantProjects = remember(grantsVersion) { ShellGrants.all(context) }
    // Projects the editor knows about: any with grants or a category choice.
    val projects = remember(grantProjects, categoryChoices) {
        (grantProjects.map { it.first } + categoryChoices.keys).distinct().sorted()
    }
    var addRuleFor by remember { mutableStateOf<String?>(null) }
    var confirmFullAccess by remember { mutableStateOf(false) }

    SettingsSection(
        header = stringResource(R.string.perm_preset_title),
        footer = stringResource(R.string.perm_preset_footer),
    ) {
        val rows = listOf(
            PermissionRules.Preset.STRICT to R.string.perm_preset_strict,
            PermissionRules.Preset.BALANCED to R.string.perm_preset_balanced,
            PermissionRules.Preset.TRUSTED to R.string.perm_preset_trusted,
            PermissionRules.Preset.FULL_ACCESS to R.string.perm_preset_full_access,
        )
        rows.forEachIndexed { index, (value, labelRes) ->
            SettingsChoiceRow(
                title = stringResource(labelRes),
                subtitle = stringResource(
                    when (value) {
                        PermissionRules.Preset.STRICT -> R.string.perm_preset_strict_sub
                        PermissionRules.Preset.BALANCED -> R.string.perm_preset_balanced_sub
                        PermissionRules.Preset.FULL_ACCESS -> R.string.perm_preset_full_access_sub
                        else -> R.string.perm_preset_trusted_sub
                    },
                ),
                selected = preset == value,
                onSelect = {
                    if (value == PermissionRules.Preset.FULL_ACCESS) {
                        confirmFullAccess = true
                    } else {
                        PermissionRules.applyPreset(context, value)
                    }
                },
                showDivider = index < rows.size - 1 || preset == PermissionRules.Preset.CUSTOM,
            )
        }
        if (preset == PermissionRules.Preset.CUSTOM) {
            SettingsRow(
                title = stringResource(R.string.perm_preset_custom),
                subtitle = stringResource(R.string.perm_preset_custom_sub),
                showChevron = false,
                showDivider = false,
            )
        }
        if (confirmFullAccess) {
            AlertDialog(
                onDismissRequest = { confirmFullAccess = false },
                title = { Text(stringResource(R.string.perm_preset_full_access_confirm_title)) },
                text = { Text(stringResource(R.string.perm_preset_full_access_confirm_body)) },
                confirmButton = {
                    TextButton(onClick = {
                        PermissionRules.applyPreset(context, PermissionRules.Preset.FULL_ACCESS)
                        confirmFullAccess = false
                    }) { Text(stringResource(R.string.perm_preset_full_access_confirm_ok)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmFullAccess = false }) {
                        Text(stringResource(R.string.perm_cancel))
                    }
                },
            )
        }
    }

    if (projects.isNotEmpty()) {
        SettingsSection(
            header = stringResource(R.string.perm_rules_title),
            footer = stringResource(R.string.perm_rules_footer),
        ) {
            projects.forEachIndexed { projectIndex, dir ->
                val grants = grantProjects.firstOrNull { it.first == dir }?.second.orEmpty()
                val effective = PermissionRules.categoriesFor(context, dir)
                val hasChoice = categoryChoices.containsKey(dir)
                SettingsRow(
                    title = dir,
                    subtitle = if (hasChoice) {
                        stringResource(R.string.perm_categories_custom)
                    } else {
                        stringResource(R.string.perm_categories_preset)
                    },
                    showChevron = false,
                    showDivider = true,
                )
                for (category in PermissionRules.Category.values()) {
                    SettingsSwitchRow(
                        title = stringResource(
                            when (category) {
                                PermissionRules.Category.BUILD -> R.string.perm_category_build
                                PermissionRules.Category.TEST -> R.string.perm_category_test
                                PermissionRules.Category.LINT -> R.string.perm_category_lint
                                PermissionRules.Category.GIT_LOCAL -> R.string.perm_category_git
                            },
                        ),
                        checked = category in effective,
                        onCheckedChange = { on ->
                            val next = if (on) effective + category else effective - category
                            PermissionRules.setCategoryChoice(context, dir, next)
                        },
                        showDivider = true,
                    )
                }
                if (hasChoice) {
                    SettingsValueRow(
                        title = stringResource(R.string.perm_categories_follow_preset),
                        value = "",
                        onClick = { PermissionRules.clearCategoryChoice(context, dir) },
                        showDivider = true,
                    )
                }
                grants.forEach { grant ->
                    SettingsValueRow(
                        title = grant,
                        value = stringResource(R.string.perm_rule_remove),
                        subtitle = stringResource(R.string.perm_rule_prefix),
                        onClick = { ShellGrants.remove(context, dir, grant) },
                        showDivider = true,
                    )
                }
                SettingsValueRow(
                    title = stringResource(R.string.perm_rule_add),
                    value = "",
                    onClick = { addRuleFor = dir },
                    showDivider = projectIndex < projects.size - 1,
                )
            }
        }
    }

    val sessionRows = sessionGrants.entries
        .filter { it.value.isNotEmpty() }
        .flatMap { (sid, prefixes) -> prefixes.map { sid to it } }
    if (sessionRows.isNotEmpty()) {
        SettingsSection(
            header = stringResource(R.string.perm_session_title),
            footer = stringResource(R.string.perm_session_footer),
        ) {
            sessionRows.forEachIndexed { index, (sid, prefix) ->
                // [audit-p0a] The key is session + scope (project/host);
                // show both so a remember's reach is visible before revoke.
                val scope = sid.substringAfter('\u0000', "")
                SettingsValueRow(
                    title = prefix,
                    value = stringResource(R.string.perm_rule_remove),
                    subtitle = stringResource(R.string.perm_session_chat, sid.take(8)) +
                        if (scope.isEmpty()) "" else " \u00b7 $scope",
                    onClick = { PermissionRules.removeSessionGrant(sid, prefix) },
                    showDivider = index < sessionRows.size - 1,
                )
            }
        }
    }

    addRuleFor?.let { dir ->
        AddRuleDialog(
            dir = dir,
            onDismiss = { addRuleFor = null },
            onAdd = { prefix ->
                ShellGrants.add(context, dir, prefix)
                addRuleFor = null
            },
        )
    }
}

@Composable
private fun AddRuleDialog(dir: String, onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val valid = ShellGrants.isGrantable(text.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.perm_rule_add_title)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.perm_rule_add_body, dir),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text("./gradlew test") },
                    singleLine = true,
                    isError = text.isNotBlank() && !valid,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                )
                if (text.isNotBlank() && !valid) {
                    Text(
                        stringResource(R.string.perm_rule_add_invalid),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Row(modifier = Modifier.padding(top = 6.dp)) {
                    Text(
                        stringResource(R.string.perm_rule_add_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onAdd(text.trim()) }) {
                Text(stringResource(R.string.perm_rule_add_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.perm_cancel)) }
        },
    )
}
