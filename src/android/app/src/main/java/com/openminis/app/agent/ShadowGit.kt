package com.openminis.app.agent

import android.content.Context
import com.openminis.app.sandbox.ExecutionCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/**
 * [T-coding-m3-shadow] A hidden git repository that remembers what the project
 * looked like before the agent's turn touched it.
 *
 * It is NOT the user's repository: `GIT_DIR` lives under [ROOT] in the sandbox,
 * `GIT_WORK_TREE` is the conversation's project directory, and nothing is ever
 * written into the project's own `.git`. The project's `.gitignore` is honoured,
 * so build output and dependencies are neither snapshotted nor reverted.
 *
 * The snapshot is taken lazily: once per user turn, immediately before the
 * first tool call that can change files. A turn that only reads costs nothing.
 * Unlike [com.openminis.app.tools.FileJournal] it also sees changes made by
 * shell commands.
 *
 * Every git call is best-effort with a short timeout: a project where the
 * snapshot fails or is slow simply has no "changes" card for that turn.
 */
object ShadowGit {
    const val ROOT = "/root/.cache/minis-shadow"
    const val REF = "refs/minis/turn"
    const val PREFS = "shell_approval"
    const val KEY_ENABLED = "shadow.git.enabled"

    const val SNAPSHOT_TIMEOUT_MS = 25_000L
    const val DIFF_TIMEOUT_MS = 25_000L
    const val PATCH_MAX_BYTES = 60_000

    const val MARK_SNAPSHOT = "MINIS_SNAPSHOT"
    const val MARK_NONE = "MINIS_NO_SNAPSHOT"
    const val MARK_NUMSTAT = "MINIS_NUMSTAT"
    const val MARK_PATCH = "MINIS_PATCH"
    const val MARK_REVERTED = "MINIS_REVERTED"

    // [T-coding-m10-diff] One file at a time: its diff, and putting it back.
    const val MARK_FILE_REVERTED = "MINIS_FILE_PUT_BACK"
    const val MARK_FILE_UNCHANGED = "MINIS_FILE_UNCHANGED"

    /**
     * [T-coding-m10-diff] Options every diff against the snapshot shares.
     * `--no-renames`: a moved file is listed as one deleted and one added path,
     * so every path in the list is a real path that can be diffed or put back
     * on its own (and "Revert all" removes the new name of a moved file, which
     * rename detection used to hide from `--diff-filter=A`). The prefixes are
     * pinned so a user's `diff.noprefix` / `diff.mnemonicPrefix` cannot change
     * what [UnifiedDiff] has to read.
     */
    const val DIFF_OPTS = "--no-renames --src-prefix=a/ --dst-prefix=b/"

    private val MUTATING_TOOLS = setOf("file_write", "file_edit", "apply_patch", "file_undo")

    /** One conversation's turn: whether a snapshot is still owed, and where the last one was taken.
     *  [userMessageId] is the user message that started the turn, once known
     *  ([noteTurnMessage]); it keys the [MessageRewind] checkpoint. */
    data class Turn(val pending: Boolean, val dir: String? = null, val userMessageId: String? = null)

    data class FileChange(val path: String, val added: Int, val removed: Int, val binary: Boolean)

    data class Changes(val files: List<FileChange>, val patch: String, val truncated: Boolean) {
        val added: Int get() = files.sumOf { it.added }
        val removed: Int get() = files.sumOf { it.removed }
    }

    /** [T-coding-m10-diff] A changed file with its parsed diff, null when the capped patch did not reach it. */
    data class ReviewFile(
        val path: String,
        val added: Int,
        val removed: Int,
        val binary: Boolean,
        val diff: UnifiedDiff.FileDiff?,
    )

    /** [T-coding-m10-diff] Why the review screen has nothing to show, or [READY]. */
    enum class SnapshotState { NOT_YET, UNAVAILABLE, READY }

    /** [T-coding-m10-diff] What putting one file back did. */
    enum class FileRevert { REVERTED, UNCHANGED, NO_SNAPSHOT, FAILED }

    private val _turns = MutableStateFlow<Map<String, Turn>>(emptyMap())
    val turns: StateFlow<Map<String, Turn>> = _turns.asStateFlow()

    // ------------------------------------------------------------------ pure

    fun gitDir(sessionId: String): String =
        ROOT + "/" + sessionId.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    /** Environment and `cd` shared by every script. POSIX sh only (the sandbox shell is BusyBox ash). */
    fun preamble(sessionId: String, dir: String): String =
        "export GIT_DIR=" + SessionProject.shellQuote(gitDir(sessionId)) +
            " GIT_WORK_TREE=" + SessionProject.shellQuote(dir) + "\n" +
            "export GIT_AUTHOR_NAME=minis GIT_AUTHOR_EMAIL=minis@localhost " +
            "GIT_COMMITTER_NAME=minis GIT_COMMITTER_EMAIL=minis@localhost\n" +
            "export GIT_CONFIG_COUNT=2 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*' " +
            "GIT_CONFIG_KEY_1=core.quotepath GIT_CONFIG_VALUE_1=false\n" +
            "cd " + SessionProject.shellQuote(dir) + " || exit 97\n"

    fun snapshotScript(sessionId: String, dir: String, checkpointRef: String? = null): String =
        preamble(sessionId, dir) +
            "if [ ! -d \"\$GIT_DIR\" ]; then mkdir -p \"\$GIT_DIR\" && git init -q || exit 96; fi\n" +
            // [audit-p0b] A failed stage is a failed snapshot, not a
            // snapshot of whatever happened to be in the index.
            "git add -A . >/dev/null 2>&1 || exit 95\n" +
            "t=\$(git write-tree) || exit 95\n" +
            "c=\$(git commit-tree \"\$t\" -m snapshot) || exit 95\n" +
            "git update-ref $REF \"\$c\" || exit 95\n" +
            // [batch4-rewind] Pin the same snapshot as this turn's checkpoint,
            // so a later rewind to the turn's message can restore it even
            // after later turns moved REF on.
            (if (checkpointRef == null) "" else
                "git update-ref " + SessionProject.shellQuote(checkpointRef) + " \"\$c\" || exit 95\n") +
            "echo \"$MARK_SNAPSHOT \$c\"\n"

    fun diffScript(sessionId: String, dir: String): String =
        preamble(sessionId, dir) +
            "git rev-parse -q --verify $REF >/dev/null 2>&1 || { echo $MARK_NONE; exit 0; }\n" +
            "git add -A . >/dev/null 2>&1 || exit 95\n" +
            "echo $MARK_NUMSTAT\n" +
            "git diff --cached --numstat --no-renames $REF\n" +
            "echo $MARK_PATCH\n" +
            "git diff --cached --no-color $DIFF_OPTS $REF | head -c ${PATCH_MAX_BYTES + 1}\n"

    /**
     * [T-coding-m10-diff] Whether [path] (as the numstat list printed it,
     * relative to the project) may be put into a script: no NUL or line break,
     * not absolute, no `..` step out of the project.
     */
    fun pathOk(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/")) return false
        if (path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0 || path.indexOf('\u0000') >= 0) return false
        return path.split('/').none { it == ".." }
    }

    /** [T-coding-m10-diff] The diff of one file against the snapshot, for a file the capped patch cut off. */
    fun fileDiffScript(sessionId: String, dir: String, path: String): String? {
        if (!pathOk(path)) return null
        return preamble(sessionId, dir) +
            "git rev-parse -q --verify $REF >/dev/null 2>&1 || { echo $MARK_NONE; exit 0; }\n" +
            "git add -A . >/dev/null 2>&1 || exit 95\n" +
            "echo $MARK_PATCH\n" +
            "git --literal-pathspecs diff --cached --no-color $DIFF_OPTS $REF -- " +
            SessionProject.shellQuote(path) + " | head -c ${PATCH_MAX_BYTES + 1}\n"
    }

    /**
     * [T-coding-m10-diff] Put ONE file back as the snapshot had it. A file the
     * snapshot holds is rewritten from it (also when it was deleted since); a
     * file created during the turn is removed. Anything else — an ignored
     * file, a path the turn did not touch — is left alone and reported as
     * unchanged. The path is one quoted word after `--`, read literally (no
     * glob or pathspec magic). Null when the path cannot be passed safely.
     */
    fun revertFileScript(sessionId: String, dir: String, path: String): String? {
        if (!pathOk(path)) return null
        return preamble(sessionId, dir) +
            "git rev-parse -q --verify $REF >/dev/null 2>&1 || { echo $MARK_NONE; exit 0; }\n" +
            "p=" + SessionProject.shellQuote(path) + "\n" +
            "git add -A . >/dev/null 2>&1 || exit 95\n" +
            "if git cat-file -e \"$REF:\$p\" 2>/dev/null; then\n" +
            "  git --literal-pathspecs checkout -q $REF -- \"\$p\" || exit 95\n" +
            "  echo $MARK_FILE_REVERTED\n" +
            "elif [ -n \"\$(git --literal-pathspecs diff --cached --no-renames --name-only --diff-filter=A $REF -- \"\$p\")\" ]; then\n" +
            "  rm -f -- \"\$p\" || exit 95\n" +
            "  git --literal-pathspecs rm -q --cached --ignore-unmatch -- \"\$p\" >/dev/null 2>&1\n" +
            "  echo $MARK_FILE_REVERTED\n" +
            "else\n" +
            "  echo $MARK_FILE_UNCHANGED\n" +
            "fi\n"
    }

    /**
     * Put the project back as the snapshot had it: files created since are
     * removed, everything else is rewritten from the snapshot. Ignored files
     * are never touched.
     */
    fun revertScript(sessionId: String, dir: String): String =
        preamble(sessionId, dir) +
            "git rev-parse -q --verify $REF >/dev/null 2>&1 || { echo $MARK_NONE; exit 0; }\n" +
            // [audit-p0b] Same discipline as the rewind restore: no
            // swallowed stage/removal failure, and success only after
            // the tree is verified against the snapshot.
            "git add -A . >/dev/null 2>&1 || exit 95\n" +
            "added=\"\$GIT_DIR/minis-revert-added0\"\n" +
            "git diff --cached --no-renames --name-only --diff-filter=A -z $REF > \"\$added\" 2>/dev/null || exit 95\n" +
            "if [ -s \"\$added\" ]; then xargs -0 rm -f -- < \"\$added\" >/dev/null 2>&1 || exit 95; fi\n" +
            "rm -f \"\$added\"\n" +
            "git read-tree $REF >/dev/null 2>&1 || exit 95\n" +
            "git checkout-index -a -f >/dev/null 2>&1 || exit 95\n" +
            "git add -A . >/dev/null 2>&1 || exit 95\n" +
            "git diff --cached --quiet $REF 2>/dev/null || exit 95\n" +
            "echo $MARK_REVERTED\n"

    /** Parses `git diff --numstat` lines: "added<TAB>removed<TAB>path", "-" for binary. */
    fun parseNumstat(text: String): List<FileChange> {
        val out = ArrayList<FileChange>()
        for (line in text.lines()) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) continue
            val binary = parts[0] == "-" || parts[1] == "-"
            val added = parts[0].toIntOrNull() ?: 0
            val removed = parts[1].toIntOrNull() ?: 0
            if (!binary && parts[0].toIntOrNull() == null) continue
            // [T-coding-m10-diff] git quotes a name with a quote, tab or backslash in it.
            out.add(FileChange(GitPanel.unquotePath(parts[2]), added, removed, binary))
        }
        return out
    }

    /** Null when the output says there is no snapshot (or is not ours at all). */
    fun parseDiff(output: String): Changes? {
        val numAt = output.indexOf(MARK_NUMSTAT)
        val patchAt = output.indexOf(MARK_PATCH)
        if (numAt < 0 || patchAt < numAt) return null
        val numstat = output.substring(numAt + MARK_NUMSTAT.length, patchAt)
        var patch = output.substring(patchAt + MARK_PATCH.length).trimStart('\n', '\r')
        val truncated = patch.length > PATCH_MAX_BYTES
        if (truncated) patch = patch.take(PATCH_MAX_BYTES)
        return Changes(parseNumstat(numstat), patch, truncated)
    }

    /** [T-coding-m10-diff] The patch part of a [fileDiffScript] run, cut at the cap; null without a snapshot. */
    fun parseFileDiff(output: String): Pair<String, Boolean>? {
        val at = output.indexOf(MARK_PATCH)
        if (at < 0) return null
        var patch = output.substring(at + MARK_PATCH.length).trimStart('\n', '\r')
        val truncated = patch.length > PATCH_MAX_BYTES
        if (truncated) patch = patch.take(PATCH_MAX_BYTES)
        return Pair(patch, truncated)
    }

    /**
     * [T-coding-m10-diff] The numstat list joined with the parsed patch. The
     * list is complete even when the patch was cut, so a file past the cut has
     * a null diff and the screen loads it on demand.
     */
    fun reviewFiles(changes: Changes): List<ReviewFile> {
        val parsed = UnifiedDiff.parse(changes.patch, changes.truncated)
        val byPath = HashMap<String, UnifiedDiff.FileDiff>()
        for (f in parsed.files) if (!byPath.containsKey(f.path)) byPath[f.path] = f
        val out = ArrayList<ReviewFile>()
        val seen = HashSet<String>()
        for (f in changes.files) {
            if (!seen.add(f.path)) continue
            out.add(ReviewFile(f.path, f.added, f.removed, f.binary, byPath[f.path]))
        }
        // A patch with no numstat line (should not happen) still shows up.
        for (f in parsed.files) {
            if (seen.add(f.path)) out.add(ReviewFile(f.path, f.added, f.removed, f.binary, f))
        }
        return out
    }

    /** [T-coding-m10-diff] Whether this conversation's turn has a snapshot to compare against. */
    fun snapshotState(turn: Turn?): SnapshotState = when {
        turn == null || turn.pending -> SnapshotState.NOT_YET
        turn.dir == null -> SnapshotState.UNAVAILABLE
        else -> SnapshotState.READY
    }

    /** One line for a card or a tool result: "3 files changed, +12 −4". */
    fun summary(changes: Changes): String {
        val n = changes.files.size
        if (n == 0) return "No changes since the turn started."
        return "$n file" + (if (n == 1) "" else "s") + " changed, +" + changes.added + " -" + changes.removed
    }

    /**
     * Can this tool call change files? Read-only shell commands cannot.
     *
     * [audit-p0b] Delegation counts: a sub agent's only mutation may be
     * a worktree merge landing in the parent tree, which no file tool
     * of the parent turn ever announces — snapshotting at dispatch is
     * what gives that turn a checkpoint. A background shell job and a
     * build run count the same way their foreground forms do.
     */
    fun isMutating(toolName: String, argsJson: String): Boolean {
        if (toolName in MUTATING_TOOLS) return true
        if (toolName == "delegate_task" || toolName == "build_test") return true
        if (toolName == "subagent_task") {
            val action = try {
                JSONObject(argsJson).optString("action", "").trim().lowercase()
            } catch (_: Exception) {
                ""
            }
            // status/cancel/extend change no files; delegate/resume
            // (and a missing action, which delegates) can.
            return action !in setOf("status", "cancel", "extend")
        }
        if (toolName != "shell_execute" && toolName != "shell_job") return false
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return false
        }
        if (toolName == "shell_job" &&
            args.optString("action", "").trim().lowercase() != "start"
        ) return false
        val command = args.optString("command", "")
        if (command.isBlank()) return false
        return CommandRisk.classify(command).level != CommandRisk.Level.READ_ONLY
    }

    /** The directory this call will work in: an explicit `cwd`, else the stored project. */
    fun targetDir(toolName: String, argsJson: String, storedProject: String?): String? {
        if (toolName == "shell_execute" || toolName == "shell_job") {
            val cwd = try {
                val args = JSONObject(argsJson)
                if (args.has("cwd") && !args.isNull("cwd")) args.optString("cwd", "") else ""
            } catch (_: Exception) {
                ""
            }
            val requested = SessionProject.normalize(cwd)
            if (requested != null) {
                if (requested == SessionProject.DEFAULT_DIR) return null
                if (SessionProject.validationError(requested) != null) return null
                return requested
            }
        }
        return storedProject
    }

    // ----------------------------------------------------------------- state

    fun isEnabled(context: Context): Boolean = try {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    } catch (_: Exception) {
        true
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, enabled).apply()
        } catch (_: Exception) {
        }
    }

    /** Clear chat: drop the turn record so the changes chip resets with the conversation. */
    fun forget(sessionId: String) {
        if (sessionId.isEmpty()) return
        _turns.update { it - sessionId }
    }

    /** The user sent a message: the next change in this conversation gets a fresh snapshot. */
    fun onUserTurn(sessionId: String) {
        if (sessionId.isEmpty()) return
        _turns.update { it + (sessionId to Turn(pending = true)) }
    }

    /**
     * [batch4-rewind] The user message that started the pending turn, noted
     * at tool dispatch (the id does not exist yet when [onUserTurn] runs).
     * A sub agent mutating on the parent's behalf still lands on the
     * parent's checkpoint, because the delegation itself was dispatched
     * from the parent turn that noted it.
     */
    fun noteTurnMessage(sessionId: String, userMessageId: String?) {
        if (sessionId.isEmpty() || userMessageId.isNullOrEmpty()) return
        _turns.update { turns ->
            val turn = turns[sessionId]
            when {
                turn == null -> turns + (sessionId to Turn(pending = true, userMessageId = userMessageId))
                turn.pending && turn.userMessageId != userMessageId ->
                    turns + (sessionId to turn.copy(userMessageId = userMessageId))
                else -> turns
            }
        }
    }

    /** The directory of this conversation's current snapshot, or null when it has none. */
    fun snapshotDir(sessionId: String): String? {
        val turn = _turns.value[sessionId] ?: return null
        return if (turn.pending) null else turn.dir
    }

    /**
     * Called before every tool call. Takes the turn's snapshot if one is owed
     * and this call can change files. Never throws, never blocks the tool for
     * longer than [SNAPSHOT_TIMEOUT_MS].
     *
     * [shellSessionId] keys the shell process; [fsSessionId] is the conversation
     * whose project and files are in play (a sub agent's parent).
     *
     * [audit-p0b] When a mutation is about to land without a checkpoint
     * — snapshots off, no project directory, the snapshot failed — that
     * is recorded as a [MessageRewind.Gap] for the turn's message, so a
     * later rewind answers Unknown instead of inferring "that turn
     * changed nothing" from the missing checkpoint.
     */
    suspend fun beforeTool(
        context: Context,
        shellSessionId: String,
        fsSessionId: String,
        toolName: String,
        argsJson: String,
    ) {
        try {
            if (fsSessionId.isEmpty()) return
            val turn = _turns.value[fsSessionId]
            // Coverage starts at the first turn tracking actually saw.
            MessageRewind.recordCoverage(context, fsSessionId, turn?.userMessageId)
            if (!isMutating(toolName, argsJson)) return
            if (turn != null && !turn.pending) {
                // This turn's snapshot is settled. A mutation aimed
                // outside the snapshotted directory is not covered by
                // its checkpoint; say so instead of letting rewind
                // claim the whole tree.
                val dir = targetDir(toolName, argsJson, SessionProject.get(context, fsSessionId))
                val covered = turn.dir != null && dir != null &&
                    (dir == turn.dir || dir.startsWith(turn.dir + "/"))
                if (turn.dir != null && !covered) {
                    MessageRewind.recordGap(
                        context, fsSessionId, turn.userMessageId,
                        "a turn changed files outside its checkpoint directory (${turn.dir})",
                    )
                }
                return
            }
            if (!isEnabled(context)) {
                settleWithoutSnapshot(fsSessionId, turn?.userMessageId)
                MessageRewind.recordGap(
                    context, fsSessionId, turn?.userMessageId,
                    "file snapshots were off during a turn that changed files",
                )
                return
            }
            val dir = targetDir(toolName, argsJson, SessionProject.get(context, fsSessionId))
            if (dir == null) {
                settleWithoutSnapshot(fsSessionId, turn?.userMessageId)
                MessageRewind.recordGap(
                    context, fsSessionId, turn?.userMessageId,
                    "a turn changed files with no project directory to checkpoint",
                )
                return
            }
            attemptSnapshot(context, shellSessionId, fsSessionId, dir, turn?.userMessageId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun settleWithoutSnapshot(fsSessionId: String, userMessageId: String?) {
        _turns.update {
            it + (fsSessionId to Turn(pending = false, dir = null, userMessageId = userMessageId))
        }
    }

    /**
     * Take the pending turn's snapshot now and pin it as [userMessageId]'s
     * checkpoint. True when a checkpoint was recorded. A failure settles
     * the turn without one and records the gap.
     */
    private suspend fun attemptSnapshot(
        context: Context,
        shellSessionId: String,
        fsSessionId: String,
        dir: String,
        userMessageId: String?,
    ): Boolean {
        val checkpointRef = userMessageId?.let { MessageRewind.checkpointRef(it) }
        // Settle the turn before running git, so a slow or failing
        // snapshot is attempted once per turn, not once per tool call.
        settleWithoutSnapshot(fsSessionId, userMessageId)
        val result = try {
            ExecutionCoordinator.execute(
                sessionId = shellSessionId,
                command = snapshotScript(fsSessionId, dir, checkpointRef),
                timeout = SNAPSHOT_TIMEOUT_MS,
                fsSessionId = fsSessionId,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (result == null || result.exitCode != 0 || !result.output.contains(MARK_SNAPSHOT)) {
            MessageRewind.recordGap(
                context, fsSessionId, userMessageId,
                "a turn's file snapshot failed, so its start state is unknown",
            )
            return false
        }
        _turns.update {
            it + (fsSessionId to Turn(pending = false, dir = dir, userMessageId = userMessageId))
        }
        if (userMessageId != null && checkpointRef != null) {
            val commit = result.output.lineSequence()
                .firstOrNull { it.trim().startsWith("$MARK_SNAPSHOT ") }
                ?.trim()?.removePrefix("$MARK_SNAPSHOT ")?.trim().orEmpty()
            MessageRewind.record(
                context, fsSessionId,
                MessageRewind.Checkpoint(
                    userMessageId = userMessageId, dir = dir, commit = commit,
                    ref = checkpointRef, atMs = System.currentTimeMillis(),
                ),
            )
            return true
        }
        // Snapshot taken but no message to pin it to: the turn can be
        // reviewed/reverted, but no rewind checkpoint exists for it.
        MessageRewind.recordGap(
            context, fsSessionId, userMessageId,
            "a turn changed files before its message was known, so no checkpoint was pinned",
        )
        return false
    }

    /**
     * [audit-p0b] Make sure the current turn has a checkpoint before a
     * mutation that no tool call announces lands — a worktree merge.
     * True when this turn's checkpoint exists (already taken, or taken
     * now, keyed to [userMessageId]); false when it cannot be taken, in
     * which case the caller records the gap if the merge lands.
     */
    suspend fun ensureSnapshot(
        context: Context,
        shellSessionId: String,
        fsSessionId: String,
        dir: String,
        userMessageId: String?,
    ): Boolean {
        try {
            if (fsSessionId.isEmpty()) return false
            noteTurnMessage(fsSessionId, userMessageId)
            val turn = _turns.value[fsSessionId]
            MessageRewind.recordCoverage(context, fsSessionId, turn?.userMessageId ?: userMessageId)
            if (turn != null && !turn.pending) {
                // Settled: a checkpoint exists only if the snapshot
                // landed and was pinned to a message.
                return turn.dir != null && turn.userMessageId != null
            }
            if (!isEnabled(context)) {
                settleWithoutSnapshot(fsSessionId, turn?.userMessageId ?: userMessageId)
                MessageRewind.recordGap(
                    context, fsSessionId, turn?.userMessageId ?: userMessageId,
                    "file snapshots were off when a worktree merge landed",
                )
                return false
            }
            return attemptSnapshot(
                context, shellSessionId, fsSessionId, dir,
                turn?.userMessageId ?: userMessageId,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
    }

    /** What changed since the turn's snapshot; null when there is no snapshot or git failed. */
    suspend fun changes(sessionId: String): Changes? {
        val dir = snapshotDir(sessionId) ?: return null
        return try {
            val result = ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = diffScript(sessionId, dir),
                timeout = DIFF_TIMEOUT_MS,
                fsSessionId = sessionId,
            )
            if (result.exitCode != 0) null else parseDiff(result.output)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Put the project back as it was when the turn started. True on success. */
    suspend fun revert(sessionId: String): Boolean {
        val dir = snapshotDir(sessionId) ?: return false
        return try {
            val result = ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = revertScript(sessionId, dir),
                timeout = DIFF_TIMEOUT_MS,
                fsSessionId = sessionId,
            )
            result.exitCode == 0 && result.output.contains(MARK_REVERTED)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /** [T-coding-m10-diff] One file's diff against the snapshot (patch, cut?); null when it could not be read. */
    suspend fun fileDiff(sessionId: String, path: String): Pair<String, Boolean>? {
        val dir = snapshotDir(sessionId) ?: return null
        val script = fileDiffScript(sessionId, dir, path) ?: return null
        return try {
            val result = ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = script,
                timeout = DIFF_TIMEOUT_MS,
                fsSessionId = sessionId,
            )
            if (result.exitCode != 0) null else parseFileDiff(result.output)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** [T-coding-m10-diff] Put one file back as it was when the turn started. */
    suspend fun revertFile(sessionId: String, path: String): FileRevert {
        val dir = snapshotDir(sessionId) ?: return FileRevert.NO_SNAPSHOT
        val script = revertFileScript(sessionId, dir, path) ?: return FileRevert.FAILED
        return try {
            val result = ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = script,
                timeout = DIFF_TIMEOUT_MS,
                fsSessionId = sessionId,
            )
            when {
                result.exitCode != 0 -> FileRevert.FAILED
                result.output.contains(MARK_FILE_REVERTED) -> FileRevert.REVERTED
                result.output.contains(MARK_FILE_UNCHANGED) -> FileRevert.UNCHANGED
                result.output.contains(MARK_NONE) -> FileRevert.NO_SNAPSHOT
                else -> FileRevert.FAILED
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            FileRevert.FAILED
        }
    }
}
