package com.openminis.app.ui.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import com.openminis.app.agent.ChangesWalkthrough
import com.openminis.app.agent.ShadowGit
import com.openminis.app.agent.UnifiedDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val RevertAccent = androidx.compose.ui.graphics.Color(0xFFFF453A)

/**
 * [T-coding-m10-diff] What the turn changed, as a diff you can read on a
 * phone: a summary, then one collapsible section per file with numbered,
 * tinted lines. A file can be put back on its own, or everything at once;
 * both ask first.
 *
 * It opens without a snapshot too (the /changes command and the show_panel
 * tool can ask for it at any time) and then says why there is nothing to show.
 */
@Suppress("DEPRECATION") // LocalClipboardManager: the suspend replacement needs no less code and no more safety here.
@Composable
internal fun TurnChangesDialog(sessionId: String, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val turns by ShadowGit.turns.collectAsState()
    val turn = turns[sessionId]
    val snapshot = ShadowGit.snapshotState(turn)
    val dir = turn?.dir.orEmpty()

    var loading by remember { mutableStateOf(true) }
    var changes by remember { mutableStateOf<ShadowGit.Changes?>(null) }
    var files by remember { mutableStateOf<List<ShadowGit.ReviewFile>>(emptyList()) }
    var reload by remember { mutableStateOf(0) }
    var working by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var noteOk by remember { mutableStateOf(true) }
    var wrap by remember { mutableStateOf(false) }
    var confirmRevertAll by remember { mutableStateOf(false) }
    // [batch1-walkthrough] One-file-at-a-time review state; null = list mode.
    var walk by remember { mutableStateOf<ChangesWalkthrough?>(null) }
    var confirmRevertPath by remember { mutableStateOf<String?>(null) }

    // Open/closed as the user left it; a file not in here follows the default.
    val expandedChoice = remember { mutableStateMapOf<String, Boolean>() }
    // Diffs fetched one file at a time, for files the capped patch cut off.
    val fetched = remember { mutableStateMapOf<String, UnifiedDiff.FileDiff>() }
    val fetching = remember { mutableStateMapOf<String, Boolean>() }
    val fetchFailed = remember { mutableStateMapOf<String, Boolean>() }
    val scrolls = remember { HashMap<String, ScrollState>() }

    LaunchedEffect(sessionId, reload, snapshot) {
        if (snapshot != ShadowGit.SnapshotState.READY) {
            changes = null
            files = emptyList()
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val result = withContext(Dispatchers.IO) {
            val c = ShadowGit.changes(sessionId)
            Pair(c, if (c == null) emptyList() else ShadowGit.reviewFiles(c))
        }
        fetched.clear()
        fetching.clear()
        fetchFailed.clear()
        changes = result.first
        files = result.second
        loading = false
    }

    fun diffOf(file: ShadowGit.ReviewFile): UnifiedDiff.FileDiff? = fetched[file.path] ?: file.diff

    fun isExpanded(file: ShadowGit.ReviewFile): Boolean {
        val chosen = expandedChoice[file.path]
        if (chosen != null) return chosen
        val diff = file.diff ?: return false
        return diff.rows.size <= UnifiedDiff.AUTO_COLLAPSE_ROWS
    }

    fun fetch(path: String) {
        if (fetching[path] == true) return
        fetching[path] = true
        fetchFailed.remove(path)
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                val patch = ShadowGit.fileDiff(sessionId, path)
                if (patch == null) null else UnifiedDiff.parse(patch.first, patch.second).files.firstOrNull()
            }
            if (parsed != null) fetched[path] = parsed else fetchFailed[path] = true
            fetching.remove(path)
        }
    }

    fun toggle(file: ShadowGit.ReviewFile) {
        val open = !isExpanded(file)
        expandedChoice[file.path] = open
        if (open && file.diff == null && fetched[file.path] == null) fetch(file.path)
    }

    val current = changes
    val palette = rememberDiffPalette()
    val cell = rememberDiffCellWidth()
    val onSurface = MaterialTheme.colorScheme.onSurface

    CodingPanelFrame(
        title = "Review changes",
        subtitle = dir,
        working = working || (loading && current != null),
        onRefresh = { reload += 1 },
        onBack = null,
        onClose = onDismiss,
    ) {
        when {
            snapshot == ShadowGit.SnapshotState.NOT_YET -> PanelMessage(
                title = "No snapshot for this turn yet",
                body = "Changes are recorded once the agent edits files in the project.",
                modifier = Modifier.weight(1f),
            )
            snapshot == ShadowGit.SnapshotState.UNAVAILABLE -> PanelMessage(
                title = "Snapshot not available",
                body = "The snapshot for this turn could not be taken (git failed or took too long in the project), " +
                    "so there is nothing to compare against. The next message starts a new one.",
                modifier = Modifier.weight(1f),
            )
            loading && current == null -> PanelMessage(
                title = "Reading changes…",
                body = "",
                modifier = Modifier.weight(1f),
                loading = true,
            )
            current == null -> PanelMessage(
                title = "Could not read the changes",
                body = "git did not answer for this turn's snapshot. Nothing was changed.",
                modifier = Modifier.weight(1f),
                action = { PanelButton("Try again", onSurface.copy(alpha = 0.8f)) { reload += 1 } },
            )
            files.isEmpty() && walk == null -> PanelMessage(
                title = "No changes in this turn",
                body = "The project is as it was when the turn started.",
                modifier = Modifier.weight(1f),
            )
            else -> {
                val anyOpen = files.any { isExpanded(it) }
                Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = files.size.toString() + (if (files.size == 1) " file changed" else " files changed"),
                            modifier = Modifier.padding(end = 10.dp),
                            color = onSurface,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        DiffCounts(current.added, current.removed, palette)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PanelButton(if (wrap) "Wrap: on" else "Wrap: off", PlanAccent) { wrap = !wrap }
                        PanelButton(
                            if (walk == null) stringResource(R.string.walkthrough_title)
                            else stringResource(R.string.walkthrough_list),
                            PlanAccent,
                        ) {
                            walk = if (walk == null) ChangesWalkthrough.start(files.map { it.path }) else null
                        }
                        PanelButton(if (anyOpen) "Collapse all" else "Expand all", onSurface.copy(alpha = 0.8f)) {
                            val open = !anyOpen
                            for (f in files) {
                                expandedChoice[f.path] = open
                                if (open && f.diff == null && fetched[f.path] == null) fetch(f.path)
                            }
                        }
                        PanelButton("Copy patch", onSurface.copy(alpha = 0.8f), enabled = current.patch.isNotBlank()) {
                            clipboard.setText(AnnotatedString(current.patch))
                            note = if (current.truncated) "Patch copied (cut at ${ShadowGit.PATCH_MAX_BYTES / 1000} KB)." else "Patch copied."
                            noteOk = true
                        }
                    }
                }
                HorizontalDivider(color = palette.divider)
                val walkState = walk
                if (walkState != null) {
                    WalkthroughBody(
                        walk = walkState,
                        files = files,
                        diffOf = { diffOf(it) },
                        fetching = fetching,
                        fetchFailed = fetchFailed,
                        onFetch = { fetch(it) },
                        wrap = wrap,
                        palette = palette,
                        cell = cell,
                        scrolls = scrolls,
                        working = working || loading,
                        onWalk = { walk = it },
                        onRevert = { confirmRevertPath = it },
                        modifier = Modifier.weight(1f),
                    )
                } else LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (current.truncated) {
                        item(key = "notice:truncated", contentType = "notice") {
                            PanelNotice(
                                "Diff truncated at ${ShadowGit.PATCH_MAX_BYTES / 1000} KB. The file list is complete; " +
                                    "a file past the cut loads its own diff when you open it.",
                                GitAccent,
                            )
                        }
                    }
                    for (file in files) {
                        val diff = diffOf(file)
                        val open = isExpanded(file)
                        val badge = if (diff != null) UnifiedDiff.badge(diff) else if (file.binary) "B" else "M"
                        item(key = "file:" + file.path, contentType = "file") {
                            Column {
                                HorizontalDivider(color = palette.divider)
                                DiffFileHeader(
                                    path = file.path,
                                    badge = badge,
                                    badgeDescription = if (diff != null) UnifiedDiff.statusWord(diff) else "changed",
                                    added = file.added,
                                    removed = file.removed,
                                    expanded = open,
                                    palette = palette,
                                    onToggle = { toggle(file) },
                                    trailing = {
                                        TextButton(
                                            onClick = { confirmRevertPath = file.path },
                                            enabled = !working && !loading,
                                        ) {
                                            Text("Revert", color = if (working || loading) RevertAccent.copy(alpha = 0.4f) else RevertAccent, fontSize = 12.sp)
                                        }
                                    },
                                )
                            }
                        }
                        if (!open) continue
                        if (diff != null) {
                            val scroll = scrolls.getOrPut(file.path) { ScrollState(0) }
                            diffRows("line:" + file.path, diff, wrap, palette, cell, scroll)
                        }
                        val cut = diff == null || (diff.incomplete && fetched[file.path] == null)
                        if (cut) {
                            item(key = "more:" + file.path, contentType = "notice") {
                                when {
                                    fetching[file.path] == true -> PanelNotice("Loading this file's diff…", palette.muted)
                                    fetchFailed[file.path] == true -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        PanelNotice("Could not load this file's diff.", RevertAccent, Modifier.weight(1f))
                                        TextButton(onClick = { fetch(file.path) }) { Text("Retry", fontSize = 12.sp) }
                                    }
                                    else -> Row(
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        PanelButton("Load this file's full diff", PlanAccent) { fetch(file.path) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom bar: what the last action did, and "Revert all".
        val message = note
        val canRevert = !loading && !working && current != null && files.isNotEmpty()
        if (message != null || canRevert) {
            HorizontalDivider(color = palette.divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = message.orEmpty(),
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    color = if (noteOk) palette.addFg else RevertAccent,
                    fontSize = 12.sp,
                    maxLines = 3,
                )
                if (canRevert) PanelButton("Revert all", RevertAccent) { confirmRevertAll = true }
            }
        }
    }

    // Nothing is put back without a second, explicit tap in a dialog.
    if (confirmRevertAll) {
        AlertDialog(
            onDismissRequest = { confirmRevertAll = false },
            title = { Text("Revert everything?") },
            text = {
                Text(
                    "All ${files.size} changed file" + (if (files.size == 1) "" else "s") +
                        " go back to how they were before this turn's first change. Files created during the turn are deleted. " +
                        "Ignored files are not touched. This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevertAll = false
                    if (!working) {
                        working = true
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { ShadowGit.revert(sessionId) }
                            note = if (ok) "Reverted to the start of the turn." else "Revert failed; nothing was confirmed changed."
                            noteOk = ok
                            working = false
                            reload += 1
                        }
                    }
                }) { Text("Revert all", color = RevertAccent) }
            },
            dismissButton = { TextButton(onClick = { confirmRevertAll = false }) { Text("Cancel") } },
        )
    }

    val pendingRevertPath = confirmRevertPath
    if (pendingRevertPath != null) {
        val target = files.firstOrNull { it.path == pendingRevertPath }
        val created = target != null && diffOf(target)?.status == UnifiedDiff.Status.ADDED
        AlertDialog(
            onDismissRequest = { confirmRevertPath = null },
            title = { Text("Revert this file?") },
            text = {
                Text(
                    pendingRevertPath + "\n\n" +
                        (if (created) "This file was created during the turn and will be deleted."
                        else "It goes back to how it was before this turn's first change.") +
                        " Other files keep their changes. This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevertPath = null
                    if (!working) {
                        working = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { ShadowGit.revertFile(sessionId, pendingRevertPath) }
                            note = when (result) {
                                ShadowGit.FileRevert.REVERTED -> "Reverted $pendingRevertPath."
                                ShadowGit.FileRevert.UNCHANGED -> "Nothing to revert for $pendingRevertPath."
                                ShadowGit.FileRevert.NO_SNAPSHOT -> "There is no snapshot to revert to."
                                ShadowGit.FileRevert.FAILED -> "Could not revert $pendingRevertPath; nothing was confirmed changed."
                            }
                            noteOk = result == ShadowGit.FileRevert.REVERTED
                            if (result == ShadowGit.FileRevert.REVERTED) {
                                walk?.let { if (it.current == pendingRevertPath) walk = it.markCurrentReverted() }
                            }
                            working = false
                            reload += 1
                        }
                    }
                }) { Text("Revert file", color = RevertAccent) }
            },
            dismissButton = { TextButton(onClick = { confirmRevertPath = null }) { Text("Cancel") } },
        )
    }
}

/**
 * [batch1-walkthrough] One changed file at a time: progress, its diff,
 * Previous/Next, Accept (mark reviewed, file untouched) and Revert (the
 * caller's existing shadow-git per-file revert, with its confirmation).
 * A reverted file leaves the live diff list; its slot here stays, marked,
 * so the numbering never shifts mid-review.
 */
@Composable
private fun WalkthroughBody(
    walk: ChangesWalkthrough,
    files: List<ShadowGit.ReviewFile>,
    diffOf: (ShadowGit.ReviewFile) -> UnifiedDiff.FileDiff?,
    fetching: Map<String, Boolean>,
    fetchFailed: Map<String, Boolean>,
    onFetch: (String) -> Unit,
    wrap: Boolean,
    palette: DiffPalette,
    cell: androidx.compose.ui.unit.Dp,
    scrolls: HashMap<String, ScrollState>,
    working: Boolean,
    onWalk: (ChangesWalkthrough) -> Unit,
    onRevert: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentPath = walk.current
    val file = files.firstOrNull { it.path == currentPath }
    val diff = file?.let { diffOf(it) }
    // A file past the capped patch loads its own diff when stepped to.
    LaunchedEffect(currentPath, file?.path) {
        if (file != null && file.diff == null && diffOf(file) == null) onFetch(file.path)
    }
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = if (walk.isDone) {
                stringResource(R.string.walkthrough_done, walk.accepted.size, walk.reverted.size)
            } else {
                stringResource(
                    R.string.walkthrough_progress,
                    walk.index + 1, walk.paths.size, walk.accepted.size, walk.reverted.size,
                )
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (currentPath == null) {
            PanelNotice(stringResource(R.string.walkthrough_done, 0, 0), palette.muted)
        } else if (file == null) {
            // Reverted (or otherwise gone from the diff): keep the slot.
            PanelNotice(
                currentPath + " — " + stringResource(
                    if (currentPath in walk.reverted) R.string.walkthrough_reverted
                    else R.string.walkthrough_accepted,
                ),
                palette.muted,
            )
            Spacer(modifier = Modifier.weight(1f))
        } else {
            DiffFileHeader(
                path = file.path,
                badge = if (diff != null) UnifiedDiff.badge(diff) else if (file.binary) "B" else "M",
                badgeDescription = if (diff != null) UnifiedDiff.statusWord(diff) else "changed",
                added = file.added,
                removed = file.removed,
                expanded = true,
                palette = palette,
                onToggle = {},
                trailing = {
                    val mark = when (file.path) {
                        in walk.accepted -> stringResource(R.string.walkthrough_accepted)
                        in walk.reverted -> stringResource(R.string.walkthrough_reverted)
                        else -> null
                    }
                    if (mark != null) Text(mark, color = palette.addFg, fontSize = 12.sp)
                },
            )
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (diff != null) {
                    val scroll = scrolls.getOrPut(file.path) { ScrollState(0) }
                    diffRows("walk:" + file.path, diff, wrap, palette, cell, scroll)
                }
                if (diff == null || (diff.incomplete && fetching[file.path] != true)) {
                    item(key = "walk-more:" + file.path, contentType = "notice") {
                        when {
                            fetching[file.path] == true ->
                                PanelNotice("Loading this file's diff…", palette.muted)
                            fetchFailed[file.path] == true -> Row(verticalAlignment = Alignment.CenterVertically) {
                                PanelNotice("Could not load this file's diff.", RevertAccent, Modifier.weight(1f))
                                TextButton(onClick = { onFetch(file.path) }) { Text("Retry", fontSize = 12.sp) }
                            }
                            diff == null -> Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            ) {
                                PanelButton("Load this file's full diff", PlanAccent) { onFetch(file.path) }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = palette.divider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PanelButton(
                stringResource(R.string.walkthrough_previous),
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                enabled = walk.canPrevious && !working,
            ) { onWalk(walk.previous()) }
            PanelButton(
                stringResource(R.string.walkthrough_accept),
                palette.addFg,
                enabled = currentPath != null && currentPath !in walk.reverted && !working,
            ) { onWalk(walk.acceptCurrent()) }
            PanelButton(
                "Revert",
                RevertAccent,
                enabled = file != null && !working,
            ) { currentPath?.let(onRevert) }
            PanelButton(
                stringResource(R.string.walkthrough_next),
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                enabled = walk.canNext && !working,
            ) { onWalk(walk.next()) }
        }
        Text(
            text = stringResource(R.string.walkthrough_accept_note),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            color = palette.muted,
            fontSize = 11.sp,
        )
    }
}
