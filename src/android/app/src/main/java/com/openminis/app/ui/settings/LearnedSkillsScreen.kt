package com.openminis.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.LearnedSkillRules
import com.openminis.app.agent.LearnedSkillStore
import com.openminis.app.agent.SelfLearning
import com.openminis.app.data.repository.SkillRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [T-coding-m13-learn] Settings › Tools › Self-learning.
 *
 * The two switches, and the skills the agent wrote (or changed with the user's
 * approval): when each was updated and last used, its text, and the actions
 * that keep the user in charge — edit, switch off, bring back the previous
 * version, delete. Strings are literals, like the other screens of this fork.
 */
@Composable
fun LearnedSkillsScreen(
    skillRepository: SkillRepository?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SelfLearning.store(context) }
    var enabled by remember { mutableStateOf(SelfLearning.isEnabled(context)) }
    var nudge by remember { mutableStateOf(SelfLearning.isNudgeEnabled(context)) }
    var entries by remember { mutableStateOf<List<LearnedSkillStore.Entry>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var selectedText by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val emptySkills = remember { MutableStateFlow<List<SkillRepository.Skill>>(emptyList()) }
    val registered by (skillRepository?.skills ?: emptySkills).collectAsState()

    LaunchedEffect(refresh) {
        val list = withContext(Dispatchers.IO) {
            try {
                store.pruneOrphans()
                store.tracked()
            } catch (_: Exception) {
                emptyList()
            }
        }
        entries = list.sortedByDescending { it.meta?.updatedAt ?: 0L }
        loaded = true
        val id = selectedId
        if (id != null) {
            val text = withContext(Dispatchers.IO) { store.read(id) }
            if (text == null) selectedId = null else selectedText = text
        }
    }

    fun isOn(id: String): Boolean = registered.firstOrNull { it.id == id }?.isEnabled ?: true

    val current = selectedId?.let { id -> entries.firstOrNull { it.id == id } }

    if (current == null) {
        SettingsScaffold(title = "Self-learning", onBack = onBack) {
            SettingsSection(
                footer = "When on, the agent has the skill_manage tool: after a task that took real effort it can save " +
                    "the procedure as a skill, and when it follows a skill and finds a step wrong it fixes it. " +
                    "It never changes a skill you wrote or installed without asking you first. " +
                    "Facts about you go to memory, not to skills.",
            ) {
                SettingsSwitchRow(
                    title = "Let the agent learn skills",
                    checked = enabled,
                    onCheckedChange = {
                        enabled = it
                        SelfLearning.setEnabled(context, it)
                    },
                    showDivider = true,
                )
                SettingsSwitchRow(
                    title = "Remind it after long tasks",
                    subtitle = "Adds one line to a conversation after several tool-heavy turns.",
                    checked = nudge,
                    onCheckedChange = {
                        nudge = it
                        SelfLearning.setNudgeEnabled(context, it)
                    },
                    enabled = enabled,
                    showDivider = false,
                )
            }
            SettingsSection(
                header = "Learned skills",
                footer = if (entries.isEmpty()) null else "Tap a skill to read it, edit it, switch it off, restore its previous version or delete it.",
            ) {
                if (entries.isEmpty()) {
                    SettingsRow(
                        title = if (loaded) "Nothing learned yet" else "Loading…",
                        subtitle = if (loaded) "Skills the agent saves appear here. You can also type /study followed by a link, a file, a repository or a topic." else null,
                        showDivider = false,
                    )
                }
                entries.forEachIndexed { index, entry ->
                    SettingsRow(
                        title = entry.id,
                        subtitle = rowSubtitle(entry, isOn(entry.id)),
                        onClick = {
                            selectedId = entry.id
                            selectedText = ""
                            refresh++
                        },
                        showDivider = index < entries.size - 1,
                    )
                }
            }
        }
    } else {
        val id = current.id
        val on = isOn(id)
        BackHandler { selectedId = null }
        SettingsScaffold(title = id, onBack = { selectedId = null }) {
            SettingsSection(footer = detailFooter(current)) {
                SettingsSwitchRow(
                    title = "Enabled",
                    subtitle = if (on) "Listed to the agent in new conversations." else "Kept on disk but not offered to the agent.",
                    checked = on,
                    onCheckedChange = { value ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                try {
                                    skillRepository?.setEnabled(id, value)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    },
                    enabled = skillRepository != null && registered.any { it.id == id },
                    showDivider = true,
                )
                SettingsRow(
                    title = "Edit",
                    onClick = { editing = true },
                    showDivider = true,
                )
                SettingsRow(
                    title = "Restore previous version",
                    subtitle = if (current.historyCount > 0) {
                        "Swaps this text with the version before the last change. Do it again to come back."
                    } else {
                        "No earlier version is kept yet."
                    },
                    onClick = if (current.historyCount > 0) {
                        {
                            scope.launch {
                                val out = withContext(Dispatchers.IO) {
                                    val result = store.restorePrevious(id)
                                    if (result.ok) syncRegistry(skillRepository, id)
                                    result
                                }
                                notice = out.message
                                refresh++
                            }
                        }
                    } else {
                        null
                    },
                    showChevron = false,
                    showDivider = true,
                )
                SettingsRow(
                    title = "Delete",
                    titleColor = MaterialTheme.colorScheme.error,
                    onClick = { confirmDelete = true },
                    showChevron = false,
                    showDivider = false,
                )
            }
            SettingsSection(header = "SKILL.md") {
                SelectionContainer {
                    Text(
                        text = if (selectedText.isEmpty()) "…" else selectedText,
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }

        if (editing) {
            var draft by remember(id, selectedText) { mutableStateOf(selectedText) }
            var error by remember { mutableStateOf<String?>(null) }
            AlertDialog(
                onDismissRequest = { editing = false },
                title = { Text("Edit $id") },
                text = {
                    Column {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = {
                                draft = it
                                error = null
                            },
                            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp, max = 360.dp),
                        )
                        val message = error
                        if (message != null) {
                            Text(
                                message,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val text = draft
                        scope.launch {
                            val out = withContext(Dispatchers.IO) {
                                val result = store.saveUserEdit(id, text)
                                if (result.ok) syncRegistry(skillRepository, id)
                                result
                            }
                            if (out.ok) {
                                editing = false
                                refresh++
                            } else {
                                error = out.message
                            }
                        }
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { editing = false }) { Text("Cancel") }
                },
            )
        }

        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("Delete $id?") },
                text = { Text("The skill, its files and its earlier versions are removed. This cannot be undone.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                try {
                                    // The repository removes the directory and its own
                                    // row; the store then drops the record and history.
                                    if (skillRepository != null && skillRepository.skills.value.any { it.id == id }) {
                                        skillRepository.delete(id)
                                        store.forget(id)
                                    } else {
                                        store.delete(id)
                                        skillRepository?.reloadFromDisk()
                                    }
                                } catch (_: Exception) {
                                }
                            }
                            selectedId = null
                            refresh++
                        }
                    }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
                },
            )
        }
    }

    val message = notice
    if (message != null) {
        AlertDialog(
            onDismissRequest = { notice = null },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { notice = null }) { Text("OK") } },
        )
    }
}

/** After this screen rewrote a SKILL.md: let the app's skill list pick it up. */
private fun syncRegistry(skillRepository: SkillRepository?, id: String) {
    try {
        if (skillRepository != null && skillRepository.rescanFromDisk(id) == null) skillRepository.reloadFromDisk()
    } catch (_: Exception) {
    }
}

/** One line under a skill's name in the list. Pure. */
internal fun rowSubtitle(entry: LearnedSkillStore.Entry, enabled: Boolean): String {
    val parts = ArrayList<String>()
    val meta = entry.meta
    parts.add(
        when {
            meta == null -> "Not tracked"
            meta.origin == LearnedSkillRules.ORIGIN_AGENT && entry.changedElsewhere -> "Learned, changed outside"
            meta.origin == LearnedSkillRules.ORIGIN_AGENT -> "Learned"
            else -> "Yours, edited by the agent"
        },
    )
    if (!enabled) parts.add("off")
    if (meta != null) {
        parts.add("updated " + LearnedSkillStore.day(meta.updatedAt))
        parts.add(if (meta.lastUsedAt > 0L) "used " + meta.useCount + "×, last " + LearnedSkillStore.day(meta.lastUsedAt) else "never used")
    }
    val head = parts.joinToString(" · ")
    val description = entry.description.trim()
    return if (description.isEmpty()) head else head + "\n" + description
}

/** The facts shown under the actions of one skill. Pure. */
internal fun detailFooter(entry: LearnedSkillStore.Entry): String {
    val meta = entry.meta ?: return "/var/minis/skills/" + entry.id + "/SKILL.md"
    val sb = StringBuilder()
    sb.append(
        if (meta.origin == LearnedSkillRules.ORIGIN_AGENT) "Written by the agent on " else "Your skill, first changed by the agent on ",
    )
    sb.append(LearnedSkillStore.day(meta.createdAt))
    sb.append(". Last change ").append(LearnedSkillStore.day(meta.updatedAt))
    sb.append(", ").append(meta.revisions).append(if (meta.revisions == 1) " revision" else " revisions")
    sb.append(", ").append(entry.historyCount).append(" earlier version(s) kept. ")
    sb.append(if (meta.lastUsedAt > 0L) "Used " + meta.useCount + " time(s), last on " + LearnedSkillStore.day(meta.lastUsedAt) + "." else "Never used so far.")
    if (entry.changedElsewhere) {
        sb.append(" It was changed outside this screen since the agent last wrote it, so the agent must ask before patching it again.")
    }
    if (meta.source.isNotBlank()) sb.append(" Source: ").append(meta.source)
    return sb.toString()
}
