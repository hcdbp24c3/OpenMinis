package com.openminis.app.agent

import android.content.Context
import com.openminis.app.sandbox.ExecutionCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * [batch4-worktree] Worktree-isolated sub agents.
 *
 * A delegation with `isolation="worktree"` runs in its own `git worktree`
 * of the conversation's project, on its own branch, instead of sharing the
 * parent's working tree. Parallel children can then edit the same files
 * without seeing each other's half-finished state.
 *
 * The lifecycle is deliberately conservative:
 *  - Create: `git worktree add -b minis/<slug>-<id> <dir> HEAD`, then the
 *    parent's uncommitted state is carried over (tracked diff against HEAD
 *    plus untracked, non-ignored files) and committed inside the worktree
 *    as a baseline. The child's changes are therefore exactly the diff
 *    against that baseline, and the parent's dirty files are neither lost
 *    nor re-applied. Ignored files (build output, dependencies) are NOT
 *    carried — the child is told so.
 *  - Merge (only when the child finished cleanly): the child's diff
 *    (working tree and any commits it made, via `git add -A` +
 *    `git diff --cached <baseline>`) is checked against the parent's
 *    CURRENT tree with `git apply --check`. Clean → applied to the parent
 *    working tree (never committed) and the worktree + branch are removed.
 *    Conflict → nothing is applied; the worktree and branch are kept and
 *    reported, so the parent (or the user) can merge by hand.
 *  - A child that failed / timed out / was cancelled is never merged: its
 *    worktree is kept for inspection and reported.
 *
 * Isolation is a working-directory discipline, not a security boundary:
 * the child shares the sandbox filesystem, so tool arguments that name
 * the parent project are remapped into the worktree ([remapArgs]) and the
 * child's shell/search defaults point there, but a determined shell
 * command could still name the parent path. That matches how the rest of
 * the app treats the sandbox.
 *
 * State lives in memory (for status/UI) plus SharedPreferences keyed by
 * child session (so a resumed child reattaches to its worktree). No Room
 * schema change.
 */
object WorktreeAgents {
    const val ROOT = "/root/.cache/minis-worktrees"
    const val PREFS = "worktree_agents"
    const val TIMEOUT_MS = 60_000L
    const val MAX_FILES_REPORTED = 100

    const val MARK_READY = "MINIS_WT_READY"
    const val MARK_REL = "MINIS_WT_REL"
    const val MARK_NOT_REPO = "MINIS_WT_NOT_REPO"
    const val MARK_NO_HEAD = "MINIS_WT_NO_HEAD"
    const val MARK_EXISTS = "MINIS_WT_EXISTS"
    const val MARK_FAILED = "MINIS_WT_FAILED"
    const val MARK_MERGED = "MINIS_WT_MERGED"
    const val MARK_NO_CHANGES = "MINIS_WT_NO_CHANGES"
    const val MARK_CONFLICT = "MINIS_WT_CONFLICT"
    const val MARK_APPLY_FAILED = "MINIS_WT_APPLY_FAILED"
    const val MARK_GONE = "MINIS_WT_GONE"
    const val MARK_FILES = "MINIS_WT_FILES"
    const val MARK_DETAIL = "MINIS_WT_DETAIL"
    const val MARK_CLEANED = "MINIS_WT_CLEANED"
    const val MARK_CLEANUP_FAILED = "MINIS_WT_CLEANUP_FAILED"

    enum class Status { CREATING, RUNNING, MERGED, NO_CHANGES, CONFLICT, KEPT, FAILED }

    data class Info(
        val jobId: String,
        val childSessionId: String,
        val parentSessionId: String,
        /** The conversation's project directory (may be a repo subdirectory). */
        val projectDir: String,
        /** Repository root; filled by the create script, = projectDir until then. */
        val repoRoot: String,
        val worktreeRoot: String,
        /** Where the child works: worktreeRoot + the project's repo-relative part. */
        val childDir: String,
        val branch: String,
        val baseCommit: String = "",
        val status: Status = Status.CREATING,
        val files: List<String> = emptyList(),
        val detail: String = "",
        val updatedAtMs: Long = 0L,
    ) {
        /** One line for the parent model / callback. */
        fun reportLine(): String = when (status) {
            Status.CREATING -> "Worktree: creating $childDir (branch $branch)."
            Status.RUNNING -> "Worktree: running isolated in $childDir (branch $branch); " +
                "its changes merge back only if it finishes cleanly and applies without conflict."
            Status.MERGED -> "Worktree: merged ${files.size} changed file(s) into $projectDir " +
                "(${files.take(10).joinToString(", ")}${if (files.size > 10) ", …" else ""}); " +
                "worktree and branch $branch removed. Nothing was committed."
            Status.NO_CHANGES -> "Worktree: the sub agent changed no files; worktree and branch $branch removed."
            Status.CONFLICT -> "Worktree: CONFLICT — its changes do not apply cleanly to the current " +
                "$projectDir, so NOTHING was merged. The work is kept in $worktreeRoot on branch $branch " +
                "(${files.size} file(s): ${files.take(10).joinToString(", ")}). Merge it by hand " +
                "(e.g. git -C $repoRoot diff $baseCommit $branch) or discard it " +
                "(git -C $repoRoot worktree remove --force $worktreeRoot && git -C $repoRoot branch -D $branch)." +
                if (detail.isNotBlank()) " git apply said: ${detail.take(400)}" else ""
            Status.KEPT -> "Worktree: kept unmerged at $worktreeRoot (branch $branch) because the run " +
                "did not finish cleanly. Inspect it there; discard with " +
                "git -C $repoRoot worktree remove --force $worktreeRoot && git -C $repoRoot branch -D $branch."
            Status.FAILED -> "Worktree: failed — $detail"
        }

        fun toJson(): JSONObject = JSONObject()
            .put("job_id", jobId)
            .put("child_session_id", childSessionId)
            .put("parent_session_id", parentSessionId)
            .put("project_dir", projectDir)
            .put("repo_root", repoRoot)
            .put("worktree", worktreeRoot)
            .put("child_dir", childDir)
            .put("branch", branch)
            .put("base_commit", baseCommit)
            .put("status", status.name.lowercase())
            .put("files", JSONArray(files))
            .put("detail", detail)
            .put("updated_at_ms", updatedAtMs)

        companion object {
            fun fromJson(o: JSONObject): Info? {
                val jobId = o.optString("job_id", "")
                val child = o.optString("child_session_id", "")
                if (jobId.isEmpty() || child.isEmpty()) return null
                val filesArr = o.optJSONArray("files")
                val files = if (filesArr == null) emptyList() else
                    (0 until filesArr.length()).mapNotNull { filesArr.optString(it).ifEmpty { null } }
                return Info(
                    jobId = jobId,
                    childSessionId = child,
                    parentSessionId = o.optString("parent_session_id", ""),
                    projectDir = o.optString("project_dir", ""),
                    repoRoot = o.optString("repo_root", ""),
                    worktreeRoot = o.optString("worktree", ""),
                    childDir = o.optString("child_dir", ""),
                    branch = o.optString("branch", ""),
                    baseCommit = o.optString("base_commit", ""),
                    status = runCatching {
                        Status.valueOf(o.optString("status", "failed").uppercase())
                    }.getOrDefault(Status.FAILED),
                    files = files,
                    detail = o.optString("detail", ""),
                    updatedAtMs = o.optLong("updated_at_ms", 0L),
                )
            }
        }
    }

    private val _byJob = MutableStateFlow<Map<String, Info>>(emptyMap())
    val byJob: StateFlow<Map<String, Info>> = _byJob.asStateFlow()

    fun infoForJob(jobId: String): Info? = _byJob.value[jobId]
    fun infoForChild(childSessionId: String): Info? =
        _byJob.value.values.firstOrNull { it.childSessionId == childSessionId }

    // ------------------------------------------------------------------ pure

    /** Branch/dir-safe slug from a delegation title. */
    fun slug(title: String): String {
        val s = title.lowercase()
            .map { if (it.isLetterOrDigit()) it else '-' }
            .joinToString("")
            .replace(Regex("-+"), "-")
            .trim('-')
            .take(32)
            .trim('-')
        return s.ifEmpty { "agent" }
    }

    fun branchName(title: String, jobId: String): String =
        "minis/" + slug(title) + "-" + jobId.filter { it.isLetterOrDigit() }.take(8).lowercase()

    fun worktreeRoot(parentSessionId: String, jobId: String): String {
        fun clean(s: String) = s.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").take(48)
        return ROOT + "/" + clean(parentSessionId) + "/" + clean(jobId)
    }

    private fun q(s: String): String = SessionProject.shellQuote(s)

    private fun gitEnv(): String =
        "export GIT_AUTHOR_NAME=minis GIT_AUTHOR_EMAIL=minis@localhost " +
            "GIT_COMMITTER_NAME=minis GIT_COMMITTER_EMAIL=minis@localhost\n" +
            "export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*'\n"

    /**
     * Create the worktree and its baseline. Prints MARK_READY + base commit
     * and MARK_REL + the project's repo-relative path ("." at the root),
     * or one refusal marker. On any failure after `worktree add`, the
     * half-made worktree and branch are removed again.
     */
    fun createScript(projectDir: String, worktreeRoot: String, branch: String): String {
        val carry = worktreeRoot + ".carry.patch"
        return gitEnv() +
            "cd " + q(projectDir) + " || exit 97\n" +
            "git rev-parse --is-inside-work-tree >/dev/null 2>&1 || { echo $MARK_NOT_REPO; exit 0; }\n" +
            "git rev-parse -q --verify HEAD >/dev/null 2>&1 || { echo $MARK_NO_HEAD; exit 0; }\n" +
            "top=\$(git rev-parse --show-toplevel) || { echo $MARK_FAILED; exit 0; }\n" +
            "here=\$(pwd -P)\n" +
            "case \"\$here\" in \"\$top\") rel=. ;; \"\$top\"/*) rel=\${here#\"\$top\"/} ;; *) rel=. ;; esac\n" +
            "if [ -e " + q(worktreeRoot) + " ]; then echo $MARK_EXISTS; exit 0; fi\n" +
            "mkdir -p " + q(worktreeRoot.substringBeforeLast('/')) + " || { echo $MARK_FAILED; exit 0; }\n" +
            "cleanup() { git -C \"\$top\" worktree remove --force " + q(worktreeRoot) +
            " >/dev/null 2>&1; git -C \"\$top\" branch -D " + q(branch) + " >/dev/null 2>&1; rm -f " + q(carry) + "; }\n" +
            "if ! git -C \"\$top\" worktree add -q -b " + q(branch) + " " + q(worktreeRoot) +
            " HEAD 2>&1; then echo $MARK_FAILED; exit 0; fi\n" +
            // Carry the parent's uncommitted state: tracked diff, then untracked.
            "git -C \"\$top\" diff --binary HEAD > " + q(carry) + " 2>/dev/null\n" +
            "if [ -s " + q(carry) + " ]; then\n" +
            "  if ! git -C " + q(worktreeRoot) + " apply --binary " + q(carry) + " 2>&1; then\n" +
            "    cleanup; echo $MARK_FAILED; exit 0\n  fi\nfi\n" +
            "rm -f " + q(carry) + "\n" +
            "git -C \"\$top\" ls-files --others --exclude-standard | while IFS= read -r f; do\n" +
            "  d=\$(dirname \"\$f\"); mkdir -p " + q(worktreeRoot) + "/\"\$d\" 2>/dev/null\n" +
            "  cp -a \"\$top/\$f\" " + q(worktreeRoot) + "/\"\$f\" 2>/dev/null || true\n" +
            "done\n" +
            // Baseline commit: everything above is "where the child started".
            "git -C " + q(worktreeRoot) + " add -A . >/dev/null 2>&1\n" +
            "if ! git -C " + q(worktreeRoot) + " diff --cached --quiet; then\n" +
            "  git -C " + q(worktreeRoot) + " commit -q -m 'minis worktree baseline' >/dev/null 2>&1 || { cleanup; echo $MARK_FAILED; exit 0; }\n" +
            "fi\n" +
            "base=\$(git -C " + q(worktreeRoot) + " rev-parse HEAD) || { cleanup; echo $MARK_FAILED; exit 0; }\n" +
            "echo \"$MARK_REL \$rel\"\n" +
            "echo \"$MARK_READY \$base \$top\"\n"
    }

    data class CreateOutcome(val ok: Boolean, val baseCommit: String = "", val repoRoot: String = "",
                             val rel: String = ".", val refusal: String = "")

    fun parseCreate(output: String, projectDir: String): CreateOutcome {
        var rel = "."
        for (line in output.lines()) {
            val t = line.trim()
            when {
                t.startsWith("$MARK_REL ") -> rel = t.removePrefix("$MARK_REL ").trim().ifEmpty { "." }
                t.startsWith("$MARK_READY ") -> {
                    val rest = t.removePrefix("$MARK_READY ").trim()
                    val base = rest.substringBefore(' ')
                    val top = rest.substringAfter(' ', "").trim()
                    return CreateOutcome(true, base, top.ifEmpty { projectDir }, rel)
                }
                t == MARK_NOT_REPO -> return CreateOutcome(false, refusal =
                    "the project directory $projectDir is not inside a git repository, so no worktree can be made. " +
                        "Delegate without isolation, or init/clone a repo there first.")
                t == MARK_NO_HEAD -> return CreateOutcome(false, refusal =
                    "the repository at $projectDir has no commit yet (HEAD does not exist), so no worktree can be made. " +
                        "Make an initial commit first, or delegate without isolation.")
                t == MARK_EXISTS -> return CreateOutcome(false, refusal =
                    "the worktree directory already exists; a previous isolated run may still hold it.")
                t == MARK_FAILED -> return CreateOutcome(false, refusal =
                    "git worktree creation failed: " + output.lines()
                        .filter { !it.contains("MINIS_WT_") }.joinToString(" ").trim().take(300))
            }
        }
        return CreateOutcome(false, refusal = "git worktree creation produced no result.")
    }

    /**
     * Merge the child's diff into the parent tree, or report the conflict
     * and keep everything. Cleanup (worktree + branch removal) happens
     * only on merged / no-changes.
     */
    fun mergeScript(info: Info): String {
        val patch = info.worktreeRoot + ".merge.patch"
        val list = info.worktreeRoot + ".files"
        return gitEnv() +
            "if [ ! -d " + q(info.worktreeRoot) + " ]; then echo $MARK_GONE; exit 0; fi\n" +
            "git -C " + q(info.worktreeRoot) + " add -A . >/dev/null 2>&1\n" +
            "git -C " + q(info.worktreeRoot) + " diff --cached --name-only " + q(info.baseCommit) +
            " > " + q(list) + " 2>/dev/null\n" +
            "cleanup() { git -C " + q(info.repoRoot) + " worktree remove --force " + q(info.worktreeRoot) +
            " >/dev/null 2>&1 && git -C " + q(info.repoRoot) + " branch -D " + q(info.branch) +
            " >/dev/null 2>&1 && echo $MARK_CLEANED || echo $MARK_CLEANUP_FAILED; rm -f " + q(patch) + " " + q(list) + "; }\n" +
            "if [ ! -s " + q(list) + " ]; then echo $MARK_NO_CHANGES; cleanup; exit 0; fi\n" +
            "git -C " + q(info.worktreeRoot) + " diff --cached --binary " + q(info.baseCommit) +
            " > " + q(patch) + " 2>/dev/null\n" +
            "if [ ! -s " + q(patch) + " ]; then echo $MARK_NO_CHANGES; cleanup; exit 0; fi\n" +
            "if ! git -C " + q(info.repoRoot) + " apply --check --binary " + q(patch) + " 2>/dev/null; then\n" +
            "  echo $MARK_CONFLICT\n  echo $MARK_FILES\n  head -n $MAX_FILES_REPORTED " + q(list) + "\n" +
            "  echo $MARK_DETAIL\n" +
            "  git -C " + q(info.repoRoot) + " apply --check --binary " + q(patch) + " 2>&1 | head -n 20\n" +
            "  rm -f " + q(patch) + " " + q(list) + "\n  exit 0\nfi\n" +
            "if ! git -C " + q(info.repoRoot) + " apply --binary " + q(patch) + " 2>&1; then\n" +
            "  echo $MARK_APPLY_FAILED\n  echo $MARK_FILES\n  head -n $MAX_FILES_REPORTED " + q(list) + "\n" +
            "  rm -f " + q(patch) + " " + q(list) + "\n  exit 0\nfi\n" +
            "echo $MARK_MERGED\n echo $MARK_FILES\n head -n $MAX_FILES_REPORTED " + q(list) + "\n" +
            "cleanup\n"
    }

    /** Remove a kept worktree + branch (explicit discard). */
    fun discardScript(info: Info): String = gitEnv() +
        "git -C " + q(info.repoRoot) + " worktree remove --force " + q(info.worktreeRoot) +
        " >/dev/null 2>&1; git -C " + q(info.repoRoot) + " branch -D " + q(info.branch) +
        " >/dev/null 2>&1; echo $MARK_CLEANED\n"

    data class MergeOutcome(val status: Status, val files: List<String>, val detail: String)

    fun parseMerge(output: String): MergeOutcome {
        val lines = output.lines()
        fun section(marker: String): List<String> {
            val at = lines.indexOfFirst { it.trim() == marker }
            if (at < 0) return emptyList()
            val out = ArrayList<String>()
            for (i in at + 1 until lines.size) {
                val t = lines[i].trim()
                if (t.startsWith("MINIS_WT_")) break
                if (t.isNotEmpty()) out.add(t)
            }
            return out
        }
        val files = section(MARK_FILES).take(MAX_FILES_REPORTED)
        val detail = section(MARK_DETAIL).joinToString("\n").take(600)
        return when {
            lines.any { it.trim() == MARK_MERGED } -> MergeOutcome(Status.MERGED, files, detail)
            lines.any { it.trim() == MARK_NO_CHANGES } -> MergeOutcome(Status.NO_CHANGES, emptyList(), detail)
            lines.any { it.trim() == MARK_CONFLICT } -> MergeOutcome(Status.CONFLICT, files, detail)
            lines.any { it.trim() == MARK_GONE } -> MergeOutcome(Status.FAILED, emptyList(),
                "the worktree directory is gone; nothing was merged")
            lines.any { it.trim() == MARK_APPLY_FAILED } -> MergeOutcome(Status.CONFLICT, files,
                "git apply failed after a clean check; nothing was merged and the worktree is kept")
            else -> MergeOutcome(Status.FAILED, files, "merge produced no result")
        }
    }

    /** A path naming the parent project, rewritten into the worktree. */
    fun remapPath(path: String, info: Info): String {
        val p = path.trim()
        if (p == info.projectDir) return info.childDir
        if (p.startsWith(info.projectDir + "/")) return info.childDir + p.removePrefix(info.projectDir)
        if (p == info.repoRoot) return info.worktreeRoot
        if (p.startsWith(info.repoRoot + "/")) return info.worktreeRoot + p.removePrefix(info.repoRoot)
        return path
    }

    /**
     * Rewrite one tool call's arguments for a worktree child: absolute
     * parent-project paths become worktree paths, project-relative search
     * paths become absolute worktree paths, and shell/patch text naming
     * the parent project is redirected. Unparseable args pass through.
     */
    fun remapArgs(toolName: String, argsJson: String, info: Info): String {
        val o = runCatching { JSONObject(argsJson) }.getOrNull() ?: return argsJson
        var changed = false
        for (key in listOf("path", "cwd", "dir", "root", "working_directory")) {
            if (!o.has(key) || o.isNull(key)) continue
            val v = o.optString(key, "")
            if (v.isEmpty()) continue
            val mapped = when {
                v.startsWith("/") -> remapPath(v, info)
                toolName in setOf("grep", "glob", "lsp") && key == "path" ->
                    info.childDir + "/" + v.removePrefix("./")
                else -> v
            }
            if (mapped != v) { o.put(key, mapped); changed = true }
        }
        if (toolName in setOf("grep", "glob") && o.optString("path", "").isEmpty()) {
            o.put("path", info.childDir); changed = true
        }
        // Tools whose default directory is the parent project get the
        // worktree named explicitly.
        if (toolName in setOf("shell_job", "lsp") && o.optString("cwd", "").isEmpty()) {
            o.put("cwd", info.childDir); changed = true
        }
        for (key in listOf("command", "patch")) {
            if (!o.has(key) || o.isNull(key)) continue
            val v = o.optString(key, "")
            if (v.isEmpty()) continue
            var mapped = v.replace(info.projectDir + "/", info.childDir + "/")
                .replace(info.projectDir, info.childDir)
            if (info.repoRoot != info.projectDir) {
                mapped = mapped.replace(info.repoRoot + "/", info.worktreeRoot + "/")
                    .replace(info.repoRoot, info.worktreeRoot)
            }
            if (mapped != v) { o.put(key, mapped); changed = true }
        }
        return if (changed) o.toString() else argsJson
    }

    /** The brief appended to an isolated child's prompt. */
    fun childBrief(info: Info): String =
        "\n\n--- Worktree isolation ---\n" +
            "You are working in an isolated git worktree at ${info.childDir} (branch ${info.branch}), " +
            "not in the parent's working tree at ${info.projectDir}. Shell commands and search start in " +
            "the worktree; file tools must use paths under ${info.childDir}. The parent's uncommitted " +
            "changes were carried in; ignored files (build output, dependencies) were not, so install " +
            "or build what you need. Do not commit, push, or touch ${info.projectDir}: when you finish " +
            "cleanly your diff is merged back automatically if it applies without conflict, and kept " +
            "on the branch for manual merging if it does not. List the files you changed in your report."

    // ----------------------------------------------------------------- state

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun record(context: Context, info: Info): Info {
        val stamped = info.copy(updatedAtMs = System.currentTimeMillis())
        _byJob.update { it + (stamped.jobId to stamped) }
        runCatching {
            prefs(context).edit().putString(stamped.childSessionId, stamped.toJson().toString()).apply()
        }
        return stamped
    }

    /** The stored worktree for a child session (resume reattachment), or null. */
    fun storedForChild(context: Context, childSessionId: String): Info? {
        infoForChild(childSessionId)?.let { return it }
        val raw = runCatching { prefs(context).getString(childSessionId, null) }.getOrNull() ?: return null
        val info = runCatching { Info.fromJson(JSONObject(raw)) }.getOrNull() ?: return null
        _byJob.update { it + (info.jobId to info) }
        return info
    }

    // ------------------------------------------------------------------- run

    /**
     * Create the worktree for a delegation. Returns the recorded [Info]
     * (status RUNNING) or a refusal reason the parent model can act on.
     */
    suspend fun create(
        context: Context,
        shellSessionId: String,
        fsSessionId: String,
        parentSessionId: String,
        childSessionId: String,
        jobId: String,
        title: String,
        projectDir: String,
    ): Pair<Info?, String?> {
        val root = worktreeRoot(parentSessionId, jobId)
        val branch = branchName(title, jobId)
        val pending = record(context, Info(
            jobId = jobId, childSessionId = childSessionId, parentSessionId = parentSessionId,
            projectDir = projectDir, repoRoot = projectDir, worktreeRoot = root,
            childDir = root, branch = branch,
        ))
        val result = try {
            ExecutionCoordinator.execute(
                sessionId = shellSessionId,
                command = createScript(projectDir, root, branch),
                timeout = TIMEOUT_MS,
                fsSessionId = fsSessionId,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            record(context, pending.copy(status = Status.FAILED, detail = e.message ?: "create failed"))
            return null to "worktree creation failed: ${e.message}"
        }
        val outcome = parseCreate(result.output, projectDir)
        if (!outcome.ok) {
            record(context, pending.copy(status = Status.FAILED, detail = outcome.refusal))
            return null to outcome.refusal
        }
        val childDir = if (outcome.rel == ".") root else root + "/" + outcome.rel
        val info = record(context, pending.copy(
            repoRoot = outcome.repoRoot, childDir = childDir,
            baseCommit = outcome.baseCommit, status = Status.RUNNING,
        ))
        return info to null
    }

    /**
     * Merge a cleanly-finished child's worktree back, or keep it. Always
     * returns the recorded [Info] with its final status; never throws.
     */
    suspend fun merge(
        context: Context,
        shellSessionId: String,
        fsSessionId: String,
        info: Info,
    ): Info {
        if (info.status != Status.RUNNING) return info
        val outcome = try {
            val result = ExecutionCoordinator.execute(
                sessionId = shellSessionId,
                command = mergeScript(info),
                timeout = TIMEOUT_MS,
                fsSessionId = fsSessionId,
            )
            parseMerge(result.output)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            MergeOutcome(Status.FAILED, emptyList(), e.message ?: "merge failed")
        }
        return record(context, info.copy(
            status = outcome.status, files = outcome.files, detail = outcome.detail,
        ))
    }

    /** Mark a worktree kept-unmerged (child did not finish cleanly). */
    fun keep(context: Context, info: Info, why: String): Info =
        if (info.status == Status.RUNNING) {
            record(context, info.copy(status = Status.KEPT, detail = why))
        } else info
}
