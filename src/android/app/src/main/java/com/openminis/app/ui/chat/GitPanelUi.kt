package com.openminis.app.ui.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.GitPanel
import com.openminis.app.agent.GitPullRequest
import com.openminis.app.agent.UnifiedDiff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val GitAccent = Color(0xFFF05033)
private val GitAdded = Color(0xFF34C759)
private val GitRemoved = Color(0xFFFF453A)
private val GitHunk = Color(0xFF8E7CF0)

/** What the last action printed, kept on screen until the next one or until dismissed. */
private class GitResult(val title: String, val text: String, val ok: Boolean)

/** A file's diff as the screen holds it: still loading, loaded (maybe empty), or failed. */
private class GitDiffSlot(val loading: Boolean, val diff: UnifiedDiff.FileDiff?, val failed: Boolean)

private const val MODE_FILES = ""
private const val MODE_BRANCH = "branch"
private const val MODE_PR = "pr"

/**
 * [T-coding-m4-git] The project's own repository: branch, changed files, diff,
 * and the things worth doing from a phone — stage files, commit, switch or
 * create a branch, pull, push, and open a pull request. Every action is a tap;
 * nothing here runs on its own.
 *
 * [T-coding-m10-git] Now a full screen: a branch chip with ahead/behind, the
 * files grouped into Staged / Changes / Untracked with a checkbox per row, a
 * file's diff inline when its row is tapped, and the result of every action
 * kept on screen. [hasProject] is false when the conversation has no project
 * directory: the sheet still opens (on /root) so /git and show_panel always
 * land somewhere, but it offers nothing that changes anything there.
 */
@Composable
internal fun GitPanelDialog(sessionId: String, dir: String, onDismiss: () -> Unit, hasProject: Boolean = true) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    // The label of the action that is running ("Pushing…"), or null.
    var busy by remember { mutableStateOf<String?>(null) }
    // Staging one file is not announced in the result card: the row moving is the feedback.
    var busyQuiet by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<GitPanel.Status?>(null) }
    var whole by remember { mutableStateOf<UnifiedDiff.Parsed?>(null) }
    var reload by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<GitResult?>(null) }
    var resultOpen by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(MODE_FILES) }
    var newBranch by remember { mutableStateOf("") }
    var prTitle by remember { mutableStateOf("") }
    var prBody by remember { mutableStateOf("") }
    var prBase by remember { mutableStateOf("") }
    var prLink by remember { mutableStateOf<String?>(null) }
    var wrap by remember { mutableStateOf(false) }
    var confirmInit by remember { mutableStateOf(false) }

    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val slots = remember { mutableStateMapOf<String, GitDiffSlot>() }
    val scrolls = remember { HashMap<String, ScrollState>() }

    fun fetchDiff(entry: GitPanel.Entry) {
        val key = entry.key
        if (slots[key]?.loading == true) return
        slots[key] = GitDiffSlot(loading = true, diff = null, failed = false)
        scope.launch {
            val patch = withContext(Dispatchers.IO) { GitPanel.fileDiff(sessionId, dir, entry.path, entry.group) }
            val parsed = if (patch == null) null else withContext(Dispatchers.Default) {
                UnifiedDiff.parse(patch.first, patch.second).files.firstOrNull()
            }
            slots[key] = GitDiffSlot(loading = false, diff = parsed, failed = patch == null)
        }
    }

    LaunchedEffect(sessionId, dir, reload) {
        loading = true
        val loaded = withContext(Dispatchers.IO) {
            val s = GitPanel.status(sessionId, dir)
            Pair(s, if (s == null || !s.isRepo) null else UnifiedDiff.parse(s.diff, s.diffTruncated))
        }
        status = loaded.first
        whole = loaded.second
        // Every diff on screen is stale now; reload the ones still open.
        slots.clear()
        val fresh = loaded.first
        if (fresh != null && fresh.isRepo) {
            val groups = GitPanel.groups(fresh.files)
            val all = groups.staged + groups.changes + groups.untracked
            val keys = HashSet<String>()
            for (e in all) keys.add(e.key)
            for (k in expanded.keys.toList()) if (k !in keys) expanded.remove(k)
            val stagedPaths = HashSet<String>()
            for (e in groups.staged) stagedPaths.add(e.path)
            for (e in all) {
                if (expanded[e.key] != true) continue
                val inBoth = e.group != GitPanel.Group.UNTRACKED && e.path in stagedPaths &&
                    groups.changes.any { it.path == e.path }
                if (prefilled(loaded.second, e, inBoth) == null) fetchDiff(e)
            }
        }
        loading = false
    }

    fun act(label: String, title: String, clearMessage: Boolean = false, block: suspend () -> GitPanel.Outcome) {
        if (busy != null) return
        busyQuiet = false
        busy = label
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { block() }
            result = GitResult(title, outcome.output.ifBlank { if (outcome.ok) "Done." else "Failed." }.takeLast(4_000), outcome.ok)
            resultOpen = !outcome.ok
            if (outcome.ok && clearMessage) message = ""
            busy = null
            reload += 1
        }
    }

    /** Staging one file is quiet when it works: the row moving groups is the feedback. */
    fun setStaged(entry: GitPanel.Entry, staged: Boolean) {
        if (busy != null) return
        busyQuiet = true
        busy = if (staged) "Staging…" else "Unstaging…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { GitPanel.setStaged(sessionId, dir, entry.path, staged) }
            if (!outcome.ok) {
                result = GitResult(if (staged) "Stage" else "Unstage", outcome.output.ifBlank { "Failed." }.takeLast(4_000), false)
                resultOpen = true
            }
            busy = null
            reload += 1
        }
    }

    val current = status
    val isRepo = current != null && current.isRepo
    val palette = rememberDiffPalette()
    val cell = rememberDiffCellWidth()
    val onSurface = MaterialTheme.colorScheme.onSurface
    val ready = busy == null && !loading
    val groups = remember(current) { GitPanel.groups(if (current != null && current.isRepo) current.files else emptyList()) }
    val inBothGroups = remember(groups) {
        val staged = HashSet<String>()
        for (e in groups.staged) staged.add(e.path)
        val out = HashSet<String>()
        for (e in groups.changes) if (e.path in staged) out.add(e.path)
        out
    }

    fun diffFor(entry: GitPanel.Entry): UnifiedDiff.FileDiff? =
        slots[entry.key]?.diff ?: prefilled(whole, entry, entry.path in inBothGroups)

    fun toggle(entry: GitPanel.Entry) {
        val open = expanded[entry.key] != true
        expanded[entry.key] = open
        if (open && slots[entry.key] == null && prefilled(whole, entry, entry.path in inBothGroups) == null) fetchDiff(entry)
    }

    CodingPanelFrame(
        title = when (mode) {
            MODE_BRANCH -> "Branches"
            MODE_PR -> "Pull request"
            else -> "Git"
        },
        subtitle = dir,
        working = loading || busy != null,
        onRefresh = if (mode == MODE_FILES) ({ reload += 1 }) else null,
        onBack = if (mode == MODE_FILES) null else ({ mode = MODE_FILES }),
        onClose = onDismiss,
    ) {
        when {
            current == null && loading -> PanelMessage("Reading the repository…", "", Modifier.weight(1f), loading = true)
            current == null -> PanelMessage(
                title = "Could not run git",
                body = "git did not answer in $dir.",
                modifier = Modifier.weight(1f),
                action = { PanelButton("Try again", onSurface.copy(alpha = 0.8f), enabled = ready) { reload += 1 } },
            )
            !current.isRepo && !hasProject -> PanelMessage(
                title = "No project yet",
                body = "This conversation has no project directory, and $dir is not a git repository. " +
                    "Once the agent works in a project folder, its repository shows up here.",
                modifier = Modifier.weight(1f),
            )
            !current.isRepo -> PanelMessage(
                title = "Not a git repository",
                body = "$dir has no repository yet.",
                modifier = Modifier.weight(1f),
                action = { PanelButton("Initialize repository (git init)", GitAccent, enabled = ready) { confirmInit = true } },
            )
            mode == MODE_BRANCH -> {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (current.branches.isEmpty()) {
                        item(key = "none") { PanelNotice("No branches yet — the first commit creates one.", palette.muted) }
                    }
                    items(current.branches, key = { "b:$it" }) { name ->
                        val here = name == current.branch
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = ready && !here) {
                                    act("Switching…", "Switch to $name") { GitPanel.switchTo(sessionId, dir, name, create = false) }
                                    mode = MODE_FILES
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (here) "●" else "○",
                                modifier = Modifier.width(24.dp),
                                color = if (here) GitAccent else palette.muted,
                                fontSize = 13.sp,
                            )
                            Text(
                                text = name,
                                modifier = Modifier.weight(1f),
                                color = if (here) GitAccent else palette.text,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                fontWeight = if (here) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.StartEllipsis,
                            )
                            if (here) Text("current", color = palette.muted, fontSize = 12.sp)
                        }
                    }
                }
                HorizontalDivider(color = palette.divider)
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    val name = newBranch.trim()
                    val problem = if (name.isEmpty()) null else GitPanel.branchNameError(name)
                    OutlinedTextField(
                        value = newBranch,
                        onValueChange = { newBranch = it.take(GitPanel.BRANCH_MAX_CHARS) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("New branch name", fontSize = 14.sp) },
                        singleLine = true,
                        isError = problem != null,
                        supportingText = if (problem != null) ({ Text(problem) }) else null,
                        enabled = busy == null,
                    )
                    Row(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PanelButton(
                            "Create and switch",
                            GitAdded,
                            enabled = ready && GitPanel.branchNameError(name) == null,
                        ) {
                            act("Creating branch…", "Create $name") { GitPanel.switchTo(sessionId, dir, name, create = true) }
                            newBranch = ""
                            mode = MODE_FILES
                        }
                    }
                }
            }
            mode == MODE_PR -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = "From ${current.branch} · push the branch first",
                        color = palette.muted,
                        fontSize = 12.sp,
                    )
                    OutlinedTextField(
                        value = prTitle,
                        onValueChange = { prTitle = it.take(GitPullRequest.TITLE_MAX_CHARS) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        label = { Text("Title") },
                        singleLine = true,
                        enabled = busy == null,
                    )
                    OutlinedTextField(
                        value = prBase,
                        onValueChange = { prBase = it.take(GitPanel.BRANCH_MAX_CHARS) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        label = { Text("Merge into (branch)") },
                        singleLine = true,
                        enabled = busy == null,
                    )
                    OutlinedTextField(
                        value = prBody,
                        onValueChange = { prBody = it.take(GitPullRequest.BODY_MAX_CHARS) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp).padding(top = 8.dp),
                        label = { Text("Description (optional)") },
                        enabled = busy == null,
                    )
                    val problem = GitPullRequest.inputError(prTitle, current.branch, prBase)
                    if (problem != null && prTitle.isNotBlank()) {
                        Text(problem, modifier = Modifier.padding(top = 6.dp), color = GitRemoved, fontSize = 12.sp)
                    }
                    val shown = result
                    if (shown != null && !shown.ok) {
                        Text(
                            text = shown.text,
                            modifier = Modifier.padding(top = 8.dp),
                            color = GitRemoved,
                            fontSize = 12.sp,
                        )
                    }
                    PanelButton(
                        "Create pull request",
                        GitAdded,
                        enabled = ready && problem == null,
                        modifier = Modifier.padding(top = 12.dp),
                    ) {
                        if (busy == null) {
                            busyQuiet = false
                            busy = "Creating pull request…"
                            val remote = current.remote
                            val head = current.branch
                            scope.launch {
                                // The token is read inside GitPullRequest and never comes back here.
                                val created = withContext(Dispatchers.IO) {
                                    GitPullRequest.create(context, remote, prTitle, prBody, head, prBase)
                                }
                                result = GitResult("Pull request", created.message, created.ok)
                                resultOpen = true
                                prLink = created.url
                                if (created.ok) {
                                    prTitle = ""
                                    prBody = ""
                                    mode = MODE_FILES
                                }
                                busy = null
                            }
                        }
                    }
                }
            }
            else -> {
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    item(key = "head", contentType = "head") {
                        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                BranchChip(current, enabled = ready) { mode = MODE_BRANCH }
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = when {
                                        current.upstream.isNotEmpty() -> "tracks " + current.upstream
                                        current.remote.isEmpty() -> "no remote"
                                        else -> "not pushed yet"
                                    },
                                    modifier = Modifier.weight(1f),
                                    color = palette.muted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PanelButton("Pull", GitHunk, enabled = ready) {
                                    act("Pulling…", "Pull") { GitPanel.pull(sessionId, dir) }
                                }
                                PanelButton("Push", GitAccent, enabled = ready) {
                                    act("Pushing…", "Push") { GitPanel.push(sessionId, dir) }
                                }
                                val repo = GitPullRequest.parseRemote(current.remote)
                                val inApp = repo != null && GitPullRequest.providerFor(repo.host) != null
                                val prUrl = GitPanel.newPullRequestUrl(current.remote, current.branch)
                                if (inApp && current.branch.isNotEmpty()) {
                                    PanelButton("Pull request", onSurface.copy(alpha = 0.8f), enabled = ready) {
                                        if (prBase.isBlank()) prBase = current.base
                                        prLink = null
                                        mode = MODE_PR
                                    }
                                }
                                if (prUrl != null) {
                                    PanelButton("PR in browser", onSurface.copy(alpha = 0.8f), enabled = ready) {
                                        try {
                                            uriHandler.openUri(prUrl)
                                        } catch (_: Exception) {
                                            result = GitResult("Pull request link", prUrl, true)
                                            resultOpen = true
                                        }
                                    }
                                }
                                PanelButton(if (wrap) "Wrap: on" else "Wrap: off", GitHunk) { wrap = !wrap }
                            }
                        }
                    }
                    val running = if (busyQuiet) null else busy
                    val shown = result
                    if (running != null || shown != null) {
                        item(key = "result", contentType = "result") {
                            ResultCard(
                                running = running,
                                result = shown,
                                open = resultOpen,
                                link = prLink,
                                palette = palette,
                                onToggle = { resultOpen = !resultOpen },
                                onDismiss = {
                                    result = null
                                    prLink = null
                                },
                                onOpenLink = { link ->
                                    try {
                                        uriHandler.openUri(link)
                                    } catch (_: Exception) {
                                    }
                                },
                            )
                        }
                    }
                    if (groups.total == 0) {
                        item(key = "clean", contentType = "notice") {
                            PanelMessage("Working tree clean", "Nothing to commit.")
                        }
                    }
                    fileGroup(
                        title = "Staged",
                        entries = groups.staged,
                        actionLabel = "Unstage all",
                        actionEnabled = ready,
                        onAction = { act("Unstaging…", "Unstage all") { GitPanel.unstageAll(sessionId, dir) } },
                        palette = palette,
                        cell = cell,
                        wrap = wrap,
                        enabled = ready,
                        expanded = { expanded[it.key] == true },
                        slot = { slots[it.key] },
                        diff = { diffFor(it) },
                        scroll = { scrolls.getOrPut(it.key) { ScrollState(0) } },
                        onToggle = { toggle(it) },
                        onStage = { entry, staged -> setStaged(entry, staged) },
                        onRetry = { fetchDiff(it) },
                    )
                    fileGroup(
                        title = "Changes",
                        entries = groups.changes,
                        actionLabel = "Stage all",
                        actionEnabled = ready,
                        onAction = { act("Staging…", "Stage all") { GitPanel.stageAll(sessionId, dir) } },
                        palette = palette,
                        cell = cell,
                        wrap = wrap,
                        enabled = ready,
                        expanded = { expanded[it.key] == true },
                        slot = { slots[it.key] },
                        diff = { diffFor(it) },
                        scroll = { scrolls.getOrPut(it.key) { ScrollState(0) } },
                        onToggle = { toggle(it) },
                        onStage = { entry, staged -> setStaged(entry, staged) },
                        onRetry = { fetchDiff(it) },
                    )
                    fileGroup(
                        title = "Untracked",
                        entries = groups.untracked,
                        // "Stage all" lives on the Changes header unless there are only new files.
                        actionLabel = if (groups.changes.isEmpty()) "Stage all" else null,
                        actionEnabled = ready,
                        onAction = { act("Staging…", "Stage all") { GitPanel.stageAll(sessionId, dir) } },
                        palette = palette,
                        cell = cell,
                        wrap = wrap,
                        enabled = ready,
                        expanded = { expanded[it.key] == true },
                        slot = { slots[it.key] },
                        diff = { diffFor(it) },
                        scroll = { scrolls.getOrPut(it.key) { ScrollState(0) } },
                        onToggle = { toggle(it) },
                        onStage = { entry, staged -> setStaged(entry, staged) },
                        onRetry = { fetchDiff(it) },
                    )
                }

                // The commit box stays above the keyboard; the list above it shrinks.
                HorizontalDivider(color = palette.divider)
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    OutlinedTextField(
                        value = message,
                        onValueChange = { message = it.take(GitPanel.MESSAGE_MAX_CHARS) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Commit message", fontSize = 14.sp) },
                        minLines = 1,
                        maxLines = 5,
                        enabled = busy == null,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val typed = message.isNotBlank()
                        PanelButton(
                            text = "Commit staged (${groups.staged.size})",
                            accent = GitAdded,
                            enabled = ready && typed && groups.staged.isNotEmpty(),
                        ) {
                            act("Committing…", "Commit staged", clearMessage = true) {
                                GitPanel.commit(sessionId, dir, message, all = false)
                            }
                        }
                        PanelButton(
                            text = "Commit all (${current.files.size})",
                            accent = GitAdded,
                            enabled = ready && typed && current.files.isNotEmpty(),
                        ) {
                            act("Committing…", "Commit all", clearMessage = true) {
                                GitPanel.commit(sessionId, dir, message, all = true)
                            }
                        }
                    }
                    val hint = when {
                        current.files.isEmpty() -> "Nothing to commit."
                        message.isBlank() -> "Write a message to commit."
                        else -> null
                    }
                    if (hint != null) {
                        Text(hint, modifier = Modifier.padding(top = 6.dp), color = palette.muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    // A repository is only ever created from this dialog's button.
    if (confirmInit) {
        AlertDialog(
            onDismissRequest = { confirmInit = false },
            title = { Text("Create a repository here?") },
            text = { Text("Runs git init in $dir. No file is changed; a .git folder is added.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmInit = false
                    act("Initializing…", "git init") { GitPanel.init(sessionId, dir) }
                }) { Text("Initialize") }
            },
            dismissButton = { TextButton(onClick = { confirmInit = false }) { Text("Cancel") } },
        )
    }
}

/**
 * The diff the status call already carried for [entry], when it is the right
 * one: a tracked file listed in one group only (its diff against HEAD is then
 * exactly that group's diff) and not the file the byte cap cut.
 */
private fun prefilled(whole: UnifiedDiff.Parsed?, entry: GitPanel.Entry, inBothGroups: Boolean): UnifiedDiff.FileDiff? {
    if (whole == null || inBothGroups || entry.group == GitPanel.Group.UNTRACKED) return null
    val file = whole.file(entry.path) ?: return null
    return if (file.incomplete) null else file
}

@Composable
private fun BranchChip(status: GitPanel.Status, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    val track = GitPanel.aheadBehindLabel(status)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(GitAccent.copy(alpha = 0.08f))
            .border(0.8.dp, GitAccent.copy(alpha = 0.4f), shape)
            .clickable(enabled = enabled, onClickLabel = "Switch or create a branch", onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = status.branch.ifEmpty { "detached HEAD" },
            modifier = Modifier.weight(1f, fill = false),
            color = GitAccent,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        if (track.isNotEmpty()) {
            Text(
                text = track,
                modifier = Modifier.padding(start = 8.dp),
                color = GitAccent,
                fontSize = 12.sp,
                maxLines = 1,
            )
        }
        Text(text = "▾", modifier = Modifier.padding(start = 6.dp), color = GitAccent, fontSize = 12.sp)
    }
}

/** What is running, or what the last action printed. Tap to see all of it. */
@Composable
private fun ResultCard(
    running: String?,
    result: GitResult?,
    open: Boolean,
    link: String?,
    palette: DiffPalette,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val tint = if (running != null) GitHunk else if (result != null && result.ok) palette.addFg else GitRemoved
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(shape)
            .background(tint.copy(alpha = 0.07f))
            .border(0.8.dp, tint.copy(alpha = 0.35f), shape)
            .clickable(enabled = running == null && result != null, onClick = onToggle)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = when {
                    running != null -> running
                    result == null -> ""
                    result.ok -> result.title + " · done"
                    else -> result.title + " · failed"
                },
                modifier = Modifier.weight(1f),
                color = tint,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (running == null) {
                TextButton(onClick = onDismiss) { Text("Dismiss", fontSize = 12.sp, color = palette.muted) }
            }
        }
        if (running == null && result != null) {
            Text(
                text = result.text,
                modifier = Modifier.padding(end = 8.dp),
                color = palette.text,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = if (open) 200 else 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (link != null) {
                PanelButton("Open pull request", GitAdded, modifier = Modifier.padding(top = 8.dp)) { onOpenLink(link) }
            }
        }
    }
}

/** One group of the file list: a header with its count and bulk action, then a row (and diff) per file. */
private fun LazyListScope.fileGroup(
    title: String,
    entries: List<GitPanel.Entry>,
    actionLabel: String?,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    palette: DiffPalette,
    cell: androidx.compose.ui.unit.Dp,
    wrap: Boolean,
    enabled: Boolean,
    expanded: (GitPanel.Entry) -> Boolean,
    slot: (GitPanel.Entry) -> GitDiffSlot?,
    diff: (GitPanel.Entry) -> UnifiedDiff.FileDiff?,
    scroll: (GitPanel.Entry) -> ScrollState,
    onToggle: (GitPanel.Entry) -> Unit,
    onStage: (GitPanel.Entry, Boolean) -> Unit,
    onRetry: (GitPanel.Entry) -> Unit,
) {
    if (entries.isEmpty()) return
    item(key = "group:$title", contentType = "group") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.divider.copy(alpha = 0.06f))
                .padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 2.dp)
                .heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$title (${entries.size})",
                modifier = Modifier.weight(1f),
                color = palette.text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (actionLabel != null) {
                TextButton(onClick = onAction, enabled = actionEnabled) { Text(actionLabel, fontSize = 12.sp) }
            }
        }
    }
    for (entry in entries) {
        val open = expanded(entry)
        val fileDiff = diff(entry)
        val staged = entry.group == GitPanel.Group.STAGED
        item(key = "entry:" + entry.key, contentType = "entry") {
            DiffFileHeader(
                path = entry.path,
                badge = entry.letter.toString(),
                badgeDescription = when (entry.letter) {
                    'A' -> "added"
                    'D' -> "deleted"
                    'R' -> "renamed"
                    'C' -> "copied"
                    'U' -> "conflict"
                    '?' -> "untracked"
                    else -> "modified"
                },
                added = fileDiff?.added ?: 0,
                removed = fileDiff?.removed ?: 0,
                expanded = open,
                palette = palette,
                onToggle = { onToggle(entry) },
                leading = {
                    // Checked = in the index. The checkbox is the stage / unstage control.
                    Checkbox(
                        checked = staged,
                        onCheckedChange = { onStage(entry, it) },
                        enabled = enabled,
                    )
                },
            )
        }
        if (!open) continue
        val state = slot(entry)
        when {
            fileDiff != null -> diffRows("line:" + entry.key, fileDiff, wrap, palette, cell, scroll(entry))
            state == null || state.loading -> item(key = "wait:" + entry.key, contentType = "notice") {
                PanelNotice("Loading diff…", palette.muted)
            }
            state.failed -> item(key = "fail:" + entry.key, contentType = "notice") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PanelNotice("Could not load this file's diff.", GitRemoved, Modifier.weight(1f))
                    TextButton(onClick = { onRetry(entry) }) { Text("Retry", fontSize = 12.sp) }
                }
            }
            else -> item(key = "none:" + entry.key, contentType = "notice") {
                PanelNotice(
                    if (entry.path.endsWith("/")) "A new folder — stage it to see its files." else "No text diff for this file.",
                    palette.muted,
                )
            }
        }
    }
}
