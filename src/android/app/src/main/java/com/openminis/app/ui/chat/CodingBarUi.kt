package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.CodingPanels
import com.openminis.app.agent.PermissionRules
import com.openminis.app.agent.PlanMode
import com.openminis.app.agent.SessionProject
import com.openminis.app.agent.ShadowGit
import com.openminis.app.agent.BuildTest
import com.openminis.app.agent.GoalLoop
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.luminance
import com.openminis.app.ui.theme.DesignD

internal val PlanAccent = Color(0xFF8E7CF0)
internal val ChangesAccent = Color(0xFF34C759)
internal val PresetAccent = Color(0xFF8E8E93)
internal val FullAccessAccent = Color(0xFFFF9F0A) // orange: the most dangerous preset must not read as safe/running green

/**
 * [T-coding-m3] The coding rows above the composer: the plan-mode chip and the
 * turn's "changes" card. Each draws nothing when it has nothing to say, so a
 * conversation that is not coding sees no difference.
 *
 * [T-coding-m10-panels] The two sheets can now also be asked for from outside
 * (the show_panel tool, /changes and /git) through [CodingPanels]. So the bar
 * no longer returns early when it has no chip to draw: the request handling
 * and the sheets below work for any conversation, and once a conversation has
 * asked for a panel its chips stay, so the user can find it again.
 *
 * [sessionId] is a lambda for the same reason as in [SessionTodoCard].
 */
@Composable
internal fun SessionCodingBar(
    sessionId: () -> String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val planVersion by PlanMode.version.collectAsState()
    val turns by ShadowGit.turns.collectAsState()
    val id = sessionId()

    val planOn = remember(id, planVersion) { PlanMode.isOn(context, id) }
    val turn = turns[id]
    val hasSnapshot = turn != null && !turn.pending && turn.dir != null
    // [T-coding-m4-git] The git sheet is offered once the conversation has a project.
    val projectVersion by SessionProject.version.collectAsState()
    val projectDir = remember(id, projectVersion) {
        if (id.isEmpty()) null else SessionProject.get(context, id)
    }
    val touchedSessions by CodingPanels.touched.collectAsState()
    val touched = id.isNotEmpty() && id in touchedSessions
    // [T-coding-m15-ssh] Where this conversation's tools run. The chip shows
    // once an SSH host exists; before that the bar is exactly as it was.
    val sshEnv = rememberSshEnvState(id)
    // [T-chat-permission-chip] Quick preset switcher next to the composer.
    // Reads the same StateFlow the Settings screen uses, so a change made
    // here (or there) is reflected on both immediately.
    val permissionVersion by PermissionRules.version.collectAsState()
    val preset = remember(permissionVersion) { PermissionRules.currentPreset(context) }
    var confirmFullAccess by remember(id) { mutableStateOf(false) }

    var showChanges by remember(id) { mutableStateOf(false) }
    var showGit by remember(id) { mutableStateOf(false) }
    var showBuild by remember(id) { mutableStateOf(false) }

    // A request is for one conversation and one panel; the todo panel is not ours.
    // Consumed as soon as it is shown, so a recomposition does not reopen a sheet
    // the user has closed.
    val request by CodingPanels.request.collectAsState()
    LaunchedEffect(request, id) {
        val asked = request
        if (asked != null && id.isNotEmpty() && asked.sessionId == id) {
            when (asked.panel) {
                CodingPanels.CHANGES -> {
                    showChanges = true
                    CodingPanels.consume(asked.seq)
                }
                CodingPanels.GIT -> {
                    showGit = true
                    CodingPanels.consume(asked.seq)
                }
                CodingPanels.BUILD -> {
                    showBuild = true
                    CodingPanels.consume(asked.seq)
                }
            }
        }
    }

    // [batch2-goal] Active goal for this conversation, if any.
    val goalStates by GoalLoop.states.collectAsState()
    val goal = remember(id, goalStates) {
        if (id.isEmpty()) null else goalStates[id] ?: GoalLoop.get(context, id)
    }
    val goalActive = goal?.isActive == true
    // [batch2-build] Last dashboard result, for the chip label.
    val buildResults by BuildTest.results.collectAsState()
    val buildResult = buildResults[id]
    val showBuildChip = (projectDir != null && !sshEnv.isRemote) || touched
    val showChangesChip = hasSnapshot || touched
    // [T-coding-m15-ssh] The Git sheet works on the local sandbox, so a local
    // project alone does not offer it while the conversation runs on a host.
    val showGitChip = (projectDir != null && !sshEnv.isRemote) || touched
    // The permission chip is always available, so this row is always drawn;
    // every other chip keeps its own condition.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PermissionPresetChip(
            preset = preset,
            onSelect = { candidate ->
                if (candidate == PermissionRules.Preset.FULL_ACCESS) {
                    // Same guard as Settings: full access is never a one-tap
                    // accident, even from a chip in the middle of a chat.
                    confirmFullAccess = true
                } else {
                    PermissionRules.applyPreset(context, candidate)
                }
            },
        )
        if (sshEnv.showChip) {
            SshEnvChip(sessionId = id, state = sshEnv)
        }
        if (planOn) {
            CodingChip(
                text = "Plan mode · read-only · tap to exit",
                accent = PlanAccent,
                onClick = { PlanMode.set(context, id, false) },
            )
        }
        if (showChangesChip) {
            CodingChip(
                text = "Review changes",
                accent = ChangesAccent,
                onClick = { showChanges = true },
            )
        }
        if (showGitChip) {
            CodingChip(
                text = "Git",
                accent = GitAccent,
                onClick = { showGit = true },
            )
        }
        if (showBuildChip) {
            CodingChip(
                text = when {
                    buildResult == null -> stringResource(R.string.build_test_chip)
                    buildResult.passed -> stringResource(R.string.build_test_chip_passed)
                    else -> stringResource(R.string.build_test_chip_failed)
                },
                accent = BuildAccent,
                onClick = { showBuild = true },
            )
        }
        if (goalActive && goal != null) {
            CodingChip(
                text = stringResource(
                    R.string.goal_chip,
                    goal.turnsUsed,
                    goal.spec.maxTurns,
                ),
                accent = GoalAccent,
                onClick = { GoalLoop.requestCancel(context, id) },
            )
        }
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

    // The sheets do not depend on a chip having been visible. Without a project
    // the git sheet opens on the sandbox home and says so; without a snapshot the
    // review sheet explains why it is empty.
    if (showGit && id.isNotEmpty()) {
        GitPanelDialog(
            sessionId = id,
            dir = projectDir ?: SessionProject.DEFAULT_DIR,
            onDismiss = { showGit = false },
            hasProject = projectDir != null,
        )
    }

    if (showChanges && id.isNotEmpty()) {
        TurnChangesDialog(sessionId = id, onDismiss = { showChanges = false })
    }

    if (showBuild && id.isNotEmpty()) {
        BuildTestDialog(sessionId = id, onDismiss = { showBuild = false })
    }
}

@Composable
private fun CodingChip(text: String, accent: Color, onClick: () -> Unit) {
    // [T-android-design-d] Tonal pill chip: filled container, no outline.
    // Light theme: accent text on its own 22% tint was 1.86-2.69:1, so
    // darken the text toward black there; dark theme keeps the accent.
    val shape = DesignD.PillShape
    val textColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) accent
        else androidx.compose.ui.graphics.lerp(accent, Color.Black, 0.45f)
    Text(
        text = text,
        modifier = Modifier
            .clip(shape)
            .background(accent.copy(alpha = 0.22f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        color = textColor,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun presetLabelRes(preset: PermissionRules.Preset): Int = when (preset) {
    PermissionRules.Preset.STRICT -> R.string.perm_preset_strict
    PermissionRules.Preset.BALANCED -> R.string.perm_preset_balanced
    PermissionRules.Preset.TRUSTED -> R.string.perm_preset_trusted
    PermissionRules.Preset.FULL_ACCESS -> R.string.perm_preset_full_access
    PermissionRules.Preset.CUSTOM -> R.string.perm_preset_custom
}

/** A chip showing the live preset; tap opens the four selectable presets. */
@Composable
private fun PermissionPresetChip(
    preset: PermissionRules.Preset,
    onSelect: (PermissionRules.Preset) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        CodingChip(
            text = stringResource(R.string.perm_preset_chip, stringResource(presetLabelRes(preset))),
            accent = if (preset == PermissionRules.Preset.FULL_ACCESS) FullAccessAccent else PresetAccent,
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (candidate in listOf(
                PermissionRules.Preset.STRICT,
                PermissionRules.Preset.BALANCED,
                PermissionRules.Preset.TRUSTED,
                PermissionRules.Preset.FULL_ACCESS,
            )) {
                val label = stringResource(presetLabelRes(candidate))
                DropdownMenuItem(
                    text = { Text(if (candidate == preset) "✓ $label" else label) },
                    onClick = {
                        expanded = false
                        onSelect(candidate)
                    },
                )
            }
        }
    }
}
