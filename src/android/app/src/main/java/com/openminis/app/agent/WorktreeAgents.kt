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
 *    carried — the child is told so. [audit-p0b] The untracked list is
 *    NUL-delimited (`-z`), so non-ASCII and newline names carry over; a
 *    carry failure refuses the delegation instead of silently starting
 *    the child from a partial tree. An untracked symlink to a regular
 *    file is carried as a copy of its target's contents, never as a link
 *    the child could write through into the parent; a symlink that
 *    cannot be copied that way (broken, or to a directory) is not
 *    carried and is named in the child's brief.
 *  - Merge (only when the child finished cleanly): the child's diff
 *    (working tree and any commits it made, via `git add -A` +
 *    `git diff --cached <baseline>`) is checked against the parent's
 *    CURRENT tree with `git apply --check`. Clean → applied to the parent
 *    working tree (never committed) and the worktree + branch are removed.
 *    Conflict → nothing is applied; the worktree and branch are kept and
 *    reported, so the parent (or the user) can merge by hand.
 *    [audit-p0b] Ignored files the child created are NOT in that diff, so
 *    they are handled explicitly: copied into the parent where the parent
 *    has no such file (never overwriting), otherwise — too many, too big,
 *    a symlink, or a different file already in the parent — the worktree
 *    is kept and the ignored files are reported, never silently deleted
 *    with it. An apply that fails partway is rolled back when it can be
 *    and reported as partial when it cannot; it never claims "nothing
 *    was merged" unless the rollback actually succeeded.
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

    /** [audit-p0b] Ignored files copied into the parent on merge: caps.
     *  Past either, the worktree is kept and reported instead of copying
     *  a build tree (or timing out halfway through one). */
    const val MAX_IGNORED_COPY_FILES = 500
    const val MAX_IGNORED_COPY_BYTES = 64L * 1024 * 1024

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
    // [audit-p0b] Ignored files preserved on merge, a merge that may have
    // landed partway, a worktree deliberately kept, untracked files that
    // were not carried into a fresh worktree.
    const val MARK_IGNORED = "MINIS_WT_IGNORED"
    const val MARK_PARTIAL = "MINIS_WT_PARTIAL"
    const val MARK_KEPT_WORKTREE = "MINIS_WT_KEPT_WORKTREE"
    const val MARK_NOT_CARRIED = "MINIS_WT_NOT_CARRIED"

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
        /** [audit-p0b] Ignored files the child created, preserved on merge. */
        val ignoredFiles: List<String> = emptyList(),
        /** [audit-p0b] The worktree + branch still exist (ignored files
         *  kept there, a partial merge, or cleanup failed). */
        val keptWorktree: Boolean = false,
        /** [audit-p0b] git apply failed partway and could not be rolled
         *  back: some of [files] may already be merged in the parent. */
        val partialMerge: Boolean = false,
        /** [audit-p0b] Untracked parent files not carried in (symlinks
         *  that could not be copied as regular files). */
        val notCarried: List<String> = emptyList(),
    ) {
        private fun ignoredSuffix(): String = when {
            ignoredFiles.isEmpty() -> ""
            keptWorktree -> " Ignored file(s) the sub agent created are preserved in the kept " +
                "worktree at $worktreeRoot (${ignoredFiles.size}: " +
                "${ignoredFiles.take(10).joinToString(", ")}${if (ignoredFiles.size > 10) ", …" else ""}); " +
                "copy what you need from there, then discard it " +
                "(git -C $repoRoot worktree remove --force $worktreeRoot && git -C $repoRoot branch -D $branch)."
            else -> " Ignored file(s) it created were preserved in $projectDir " +
                "(${ignoredFiles.size}: ${ignoredFiles.take(10).joinToString(", ")}" +
                "${if (ignoredFiles.size > 10) ", …" else ""})."
        }

        /** One line for the parent model / callback. */
        fun reportLine(): String = when (status) {
            Status.CREATING -> "Worktree: creating $childDir (branch $branch)."
            Status.RUNNING -> "Worktree: running isolated in $childDir (branch $branch); " +
                "its changes merge back only if it finishes cleanly and applies without conflict."
            Status.MERGED -> "Worktree: merged ${files.size} changed file(s) into $projectDir " +
                "(${files.take(10).joinToString(", ")}${if (files.size > 10) ", …" else ""}); " +
                (if (keptWorktree) "worktree and branch $branch KEPT (see below). "
                 else "worktree and branch $branch removed. ") +
                "Nothing was committed." + ignoredSuffix() +
                if (detail.isNotBlank()) " Note: ${detail.take(400)}" else ""
            Status.NO_CHANGES -> when {
                ignoredFiles.isNotEmpty() && keptWorktree ->
                    "Worktree: the sub agent changed no tracked files, but created ignored " +
                        "file(s) that were not copied into $projectDir." + ignoredSuffix() +
                        if (detail.isNotBlank()) " Note: ${detail.take(400)}" else ""
                ignoredFiles.isNotEmpty() ->
                    "Worktree: the sub agent changed no tracked files; worktree and branch " +
                        "$branch removed." + ignoredSuffix()
                else -> "Worktree: the sub agent changed no files; worktree and branch $branch removed."
            }
            Status.CONFLICT -> if (partialMerge) {
                "Worktree: PARTIAL MERGE — git apply failed partway into $projectDir and could " +
                    "not be rolled back, so SOME of its ${files.size} file(s) " +
                    "(${files.take(10).joinToString(", ")}) may already be merged there. " +
                    "Check the parent tree (git -C $repoRoot status / diff) before trusting it. " +
                    "The full work is kept in $worktreeRoot on branch $branch." + ignoredSuffix() +
                    if (detail.isNotBlank()) " git apply said: ${detail.take(400)}" else ""
            } else {
                "Worktree: CONFLICT — its changes do not apply cleanly to the current " +
                    "$projectDir, so NOTHING was merged. The work is kept in $worktreeRoot on branch $branch " +
                    "(${files.size} file(s): ${files.take(10).joinToString(", ")}). Merge it by hand " +
                    "(e.g. git -C $repoRoot diff $baseCommit $branch) or discard it " +
                    "(git -C $repoRoot worktree remove --force $worktreeRoot && git -C $repoRoot branch -D $branch)." +
                    ignoredSuffix() +
                    if (detail.isNotBlank()) " git apply said: ${detail.take(400)}" else ""
            }
            Status.KEPT -> "Worktree: kept unmerged at $worktreeRoot (branch $branch) because the run " +
                "did not finish cleanly. Inspect it there; discard with " +
                "git -C $repoRoot worktree remove --force $worktreeRoot && git -C $repoRoot branch -D $branch."
            Status.FAILED -> "Worktree: failed — $detail" +
                if (keptWorktree) " The worktree is kept at $worktreeRoot (branch $branch)." else ""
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
            .put("ignored_files", JSONArray(ignoredFiles))
            .put("kept_worktree", keptWorktree)
            .put("partial_merge", partialMerge)
            .put("not_carried", JSONArray(notCarried))

        companion object {
            fun fromJson(o: JSONObject): Info? {
                val jobId = o.optString("job_id", "")
                val child = o.optString("child_session_id", "")
                if (jobId.isEmpty() || child.isEmpty()) return null
                fun strings(key: String): List<String> {
                    val arr = o.optJSONArray(key) ?: return emptyList()
                    return (0 until arr.length()).mapNotNull { arr.optString(it).ifEmpty { null } }
                }
                val files = strings("files")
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
                    ignoredFiles = strings("ignored_files"),
                    keptWorktree = o.optBoolean("kept_worktree", false),
                    partialMerge = o.optBoolean("partial_merge", false),
                    notCarried = strings("not_carried"),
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
            // [audit-p0b] quotepath off so non-ASCII names print as
            // themselves in the file lists the parent reads.
            "export GIT_CONFIG_COUNT=2 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*' " +
            "GIT_CONFIG_KEY_1=core.quotepath GIT_CONFIG_VALUE_1=false\n"

    /**
     * Create the worktree and its baseline. Prints MARK_READY + base commit
     * and MARK_REL + the project's repo-relative path ("." at the root),
     * or one refusal marker. On any failure after `worktree add`, the
     * half-made worktree and branch are removed again.
     */
    fun createScript(projectDir: String, worktreeRoot: String, branch: String): String {
        val carry = worktreeRoot + ".carry.patch"
        val list0 = worktreeRoot + ".untracked0"
        val skip = worktreeRoot + ".notcarried"
        // [audit-p0b] One untracked file per argv word (the list is
        // NUL-delimited, so newline/non-ASCII names survive). A symlink
        // to a regular file is copied as the target's contents — never
        // as a link into the parent the child could write through. A
        // symlink that cannot be copied that way is named in the skip
        // list. Any real copy failure fails the whole create: starting
        // the child from a silently partial tree is how work is lost.
        val carryOne = "for f do src=\"\$MINIS_TOP/\$f\"; dst=\"\$MINIS_WT/\$f\"; " +
            "d=\$(dirname \"\$f\"); mkdir -p \"\$MINIS_WT/\$d\" || exit 1; " +
            "if [ -L \"\$src\" ]; then " +
            "if [ -f \"\$src\" ]; then cp -Lp \"\$src\" \"\$dst\" || exit 1; " +
            "else printf '%s\\n' \"\$f\" >> \"\$MINIS_SKIP\" || exit 1; fi; " +
            "elif [ -f \"\$src\" ]; then cp -p \"\$src\" \"\$dst\" || exit 1; " +
            "else printf '%s\\n' \"\$f\" >> \"\$MINIS_SKIP\" || exit 1; fi; done"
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
            " >/dev/null 2>&1; git -C \"\$top\" branch -D " + q(branch) +
            " >/dev/null 2>&1; rm -f " + q(carry) + " " + q(list0) + " " + q(skip) + "; }\n" +
            "if ! git -C \"\$top\" worktree add -q -b " + q(branch) + " " + q(worktreeRoot) +
            " HEAD 2>&1; then echo $MARK_FAILED; exit 0; fi\n" +
            // Carry the parent's uncommitted state: tracked diff, then untracked.
            // [audit-p0b] A failed diff is a failed create, not an empty carry.
            "if ! git -C \"\$top\" diff --binary HEAD > " + q(carry) + " 2>/dev/null; then\n" +
            "  cleanup; echo $MARK_FAILED; echo 'could not diff the parent working tree'; exit 0\nfi\n" +
            "if [ -s " + q(carry) + " ]; then\n" +
            "  if ! git -C " + q(worktreeRoot) + " apply --binary " + q(carry) + " 2>&1; then\n" +
            "    cleanup; echo $MARK_FAILED; exit 0\n  fi\nfi\n" +
            "rm -f " + q(carry) + "\n" +
            "if ! git -C \"\$top\" ls-files --others --exclude-standard -z > " + q(list0) +
            " 2>/dev/null; then\n" +
            "  cleanup; echo $MARK_FAILED; echo 'could not list untracked files'; exit 0\nfi\n" +
            ": > " + q(skip) + "\n" +
            "if [ -s " + q(list0) + " ]; then\n" +
            "  if ! MINIS_TOP=\"\$top\" MINIS_WT=" + q(worktreeRoot) + " MINIS_SKIP=" + q(skip) +
            " xargs -0 sh -c " + q(carryOne) + " minis-carry < " + q(list0) + " 2>&1; then\n" +
            "    cleanup; echo $MARK_FAILED; echo 'could not carry untracked files into the worktree'; exit 0\n  fi\nfi\n" +
            "rm -f " + q(list0) + "\n" +
            // Baseline commit: everything above is "where the child started".
            "git -C " + q(worktreeRoot) + " add -A . >/dev/null 2>&1 || " +
            "{ cleanup; echo $MARK_FAILED; echo 'could not stage the worktree baseline'; exit 0; }\n" +
            "if ! git -C " + q(worktreeRoot) + " diff --cached --quiet; then\n" +
            "  git -C " + q(worktreeRoot) + " commit -q -m 'minis worktree baseline' >/dev/null 2>&1 || { cleanup; echo $MARK_FAILED; exit 0; }\n" +
            "fi\n" +
            "base=\$(git -C " + q(worktreeRoot) + " rev-parse HEAD) || { cleanup; echo $MARK_FAILED; exit 0; }\n" +
            "if [ -s " + q(skip) + " ]; then echo $MARK_NOT_CARRIED; head -n $MAX_FILES_REPORTED " + q(skip) + "; fi\n" +
            "rm -f " + q(skip) + "\n" +
            "echo \"$MARK_REL \$rel\"\n" +
            "echo \"$MARK_READY \$base \$top\"\n"
    }

    data class CreateOutcome(val ok: Boolean, val baseCommit: String = "", val repoRoot: String = "",
                             val rel: String = ".", val refusal: String = "",
                             val notCarried: List<String> = emptyList())

    fun parseCreate(output: String, projectDir: String): CreateOutcome {
        var rel = "."
        val notCarried = ArrayList<String>()
        var inNotCarried = false
        for (line in output.lines()) {
            val t = line.trim()
            if (inNotCarried && !t.startsWith("MINIS_WT_")) {
                if (t.isNotEmpty()) notCarried.add(t)
                continue
            }
            inNotCarried = t == MARK_NOT_CARRIED
            when {
                t.startsWith("$MARK_REL ") -> rel = t.removePrefix("$MARK_REL ").trim().ifEmpty { "." }
                t.startsWith("$MARK_READY ") -> {
                    val rest = t.removePrefix("$MARK_READY ").trim()
                    val base = rest.substringBefore(' ')
                    val top = rest.substringAfter(' ', "").trim()
                    return CreateOutcome(
                        true, base, top.ifEmpty { projectDir }, rel,
                        notCarried = notCarried.take(MAX_FILES_REPORTED),
                    )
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
        val list0 = info.worktreeRoot + ".files0"
        val ign0 = info.worktreeRoot + ".ignored0"
        val ignList = info.worktreeRoot + ".ignored"
        val ignMeta = info.worktreeRoot + ".ignored-meta"
        val ignBad = info.worktreeRoot + ".ignored-bad"
        val detail = info.worktreeRoot + ".detail"
        val wt = q(info.worktreeRoot)
        val repo = q(info.repoRoot)
        val base = q(info.baseCommit)
        // [audit-p0b] Measure the ignored files: one line per file,
        // "bytes" or "SYM" for a symlink / non-regular file (those are
        // never copied; the worktree is kept so nothing dangles or
        // writes through a link after cleanup).
        val measure = "for f do p=\"\$MINIS_WT/\$f\"; " +
            "if [ -L \"\$p\" ] || [ ! -f \"\$p\" ]; then echo SYM; " +
            "else wc -c < \"\$p\"; fi; done"
        // [audit-p0b] Copy ignored files into the parent, never
        // overwriting: an identical file already there is fine, a
        // different one (or a copy failure) is named in MINIS_BAD and
        // keeps the worktree.
        val copyIgnored = "for f do src=\"\$MINIS_WT/\$f\"; dst=\"\$MINIS_REPO/\$f\"; " +
            "if [ -e \"\$dst\" ] || [ -L \"\$dst\" ]; then " +
            "cmp -s \"\$src\" \"\$dst\" || printf '%s\\n' \"\$f\" >> \"\$MINIS_BAD\"; " +
            "else d=\$(dirname \"\$f\"); " +
            "if mkdir -p \"\$MINIS_REPO/\$d\" && cp -p \"\$src\" \"\$dst\"; then :; " +
            "else printf '%s\\n' \"\$f\" >> \"\$MINIS_BAD\"; fi; fi; done"
        return gitEnv() +
            "if [ ! -d $wt ]; then echo $MARK_GONE; exit 0; fi\n" +
            "temps() { rm -f " + q(patch) + " " + q(list) + " " + q(list0) + " " + q(ign0) + " " +
            q(ignList) + " " + q(ignMeta) + " " + q(ignBad) + " " + q(detail) + "; }\n" +
            "cleanup() { git -C $repo worktree remove --force $wt >/dev/null 2>&1 && " +
            "git -C $repo branch -D " + q(info.branch) + " >/dev/null 2>&1 && echo $MARK_CLEANED || " +
            "echo $MARK_CLEANUP_FAILED; temps; }\n" +
            // Sections the parser reads: files, ignored, detail.
            "sections() { echo $MARK_FILES; head -n $MAX_FILES_REPORTED " + q(list) + " 2>/dev/null; " +
            "echo $MARK_IGNORED; head -n $MAX_FILES_REPORTED " + q(ignList) + " 2>/dev/null; " +
            "if [ -s " + q(detail) + " ]; then echo $MARK_DETAIL; head -n 20 " + q(detail) + "; fi; }\n" +
            "fail_kept() { echo $MARK_FAILED; sections; echo $MARK_KEPT_WORKTREE; temps; exit 0; }\n" +
            ": > " + q(list) + "; : > " + q(ignList) + "; : > " + q(detail) + "\n" +
            "git -C $wt add -A . >/dev/null 2>&1 || " +
            "{ echo 'git add failed in the worktree; nothing was merged' > " + q(detail) + "; fail_kept; }\n" +
            "git -C $wt diff --cached --name-only -z $base > " + q(list0) + " 2>/dev/null || " +
            "{ echo 'could not diff the worktree against its baseline; nothing was merged' > " + q(detail) + "; fail_kept; }\n" +
            "git -C $wt diff --cached --name-only $base > " + q(list) + " 2>/dev/null || " +
            "{ echo 'could not list the worktree changes; nothing was merged' > " + q(detail) + "; fail_kept; }\n" +
            // [audit-p0b] Ignored files are invisible to the diff above;
            // enumerate them before anything is applied or removed.
            "git -C $wt ls-files --others --ignored --exclude-standard -z > " + q(ign0) + " 2>/dev/null || " +
            "{ echo 'could not list ignored files in the worktree; nothing was merged' > " + q(detail) + "; fail_kept; }\n" +
            "git -C $wt ls-files --others --ignored --exclude-standard > " + q(ignList) + " 2>/dev/null || " +
            "{ echo 'could not list ignored files in the worktree; nothing was merged' > " + q(detail) + "; fail_kept; }\n" +
            "ign_count=\$(tr -cd '\\000' < " + q(ign0) + " | wc -c); ign_count=\$((ign_count))\n" +
            "ign_keep=0\n" +
            "if [ \"\$ign_count\" -gt $MAX_IGNORED_COPY_FILES ]; then ign_keep=1; " +
            "echo \"\$ign_count ignored files is too many to copy automatically\" > " + q(detail) + "; fi\n" +
            "if [ \"\$ign_count\" -gt 0 ] && [ \"\$ign_keep\" -eq 0 ]; then\n" +
            "  MINIS_WT=$wt xargs -0 sh -c " + q(measure) + " minis-measure < " + q(ign0) +
            " > " + q(ignMeta) + " 2>/dev/null || ign_keep=1\n" +
            "  if grep -q SYM " + q(ignMeta) + " 2>/dev/null; then ign_keep=1; " +
            "echo 'an ignored symlink or special file is among them' > " + q(detail) + "; fi\n" +
            "  ign_bytes=\$(awk '{s+=\$1} END {print s+0}' " + q(ignMeta) + " 2>/dev/null)\n" +
            "  if [ \"\${ign_bytes:-0}\" -gt $MAX_IGNORED_COPY_BYTES ]; then ign_keep=1; " +
            "echo \"ignored files total \$ign_bytes bytes, too much to copy automatically\" > " + q(detail) + "; fi\n" +
            "fi\n" +
            "tracked=0; [ -s " + q(list0) + " ] && tracked=1\n" +
            "if [ \"\$tracked\" -eq 0 ] && [ \"\$ign_count\" -eq 0 ]; then\n" +
            "  echo $MARK_NO_CHANGES; cleanup; exit 0\nfi\n" +
            "if [ \"\$tracked\" -eq 1 ]; then\n" +
            "  git -C $wt diff --cached --binary $base > " + q(patch) + " 2>/dev/null || " +
            "{ echo 'could not build the merge patch; nothing was merged' > " + q(detail) + "; fail_kept; }\n" +
            "  if [ ! -s " + q(patch) + " ]; then\n" +
            "    echo 'the worktree diff produced an empty patch; nothing was merged' > " + q(detail) + "; fail_kept\n  fi\n" +
            "  if ! git -C $repo apply --check --binary " + q(patch) + " 2> " + q(detail) + "; then\n" +
            "    echo $MARK_CONFLICT; sections; echo $MARK_KEPT_WORKTREE; temps; exit 0\n  fi\n" +
            "  if ! git -C $repo apply --binary " + q(patch) + " 2> " + q(detail) + "; then\n" +
            // [audit-p0b] Apply failed after a clean check: it may have
            // landed partway. Roll the whole patch back; only a
            // successful rollback earns "nothing was merged".
            "    if git -C $repo apply -R --binary " + q(patch) + " >/dev/null 2>&1; then\n" +
            "      echo 'git apply failed and was rolled back; nothing was merged' >> " + q(detail) + "\n" +
            "      echo $MARK_APPLY_FAILED; sections; echo $MARK_KEPT_WORKTREE; temps; exit 0\n" +
            "    else\n" +
            "      echo $MARK_PARTIAL; sections; echo $MARK_KEPT_WORKTREE; temps; exit 0\n" +
            "    fi\n  fi\n" +
            "  : > " + q(detail) + "\n" +
            "fi\n" +
            // Tracked changes are in (or there were none). Preserve the
            // ignored files: copy what the parent does not already have.
            "if [ \"\$ign_count\" -gt 0 ] && [ \"\$ign_keep\" -eq 0 ]; then\n" +
            "  : > " + q(ignBad) + "\n" +
            "  MINIS_WT=$wt MINIS_REPO=$repo MINIS_BAD=" + q(ignBad) +
            " xargs -0 sh -c " + q(copyIgnored) + " minis-copy-ignored < " + q(ign0) + " >/dev/null 2>&1\n" +
            "  if [ -s " + q(ignBad) + " ]; then ign_keep=1; " +
            "{ echo 'ignored file(s) not copied because the parent already has a different file, or the copy failed:'; " +
            "head -n 20 " + q(ignBad) + "; } > " + q(detail) + "; fi\n" +
            "fi\n" +
            "if [ \"\$tracked\" -eq 1 ]; then echo $MARK_MERGED; else echo $MARK_NO_CHANGES; fi\n" +
            "sections\n" +
            "if [ \"\$ign_keep\" -eq 1 ]; then echo $MARK_KEPT_WORKTREE; temps; else cleanup; fi\n"
    }

    /** Remove a kept worktree + branch (explicit discard). */
    fun discardScript(info: Info): String = gitEnv() +
        "git -C " + q(info.repoRoot) + " worktree remove --force " + q(info.worktreeRoot) +
        " >/dev/null 2>&1; git -C " + q(info.repoRoot) + " branch -D " + q(info.branch) +
        " >/dev/null 2>&1; echo $MARK_CLEANED\n"

    data class MergeOutcome(
        val status: Status,
        val files: List<String>,
        val detail: String,
        val ignoredFiles: List<String> = emptyList(),
        val keptWorktree: Boolean = false,
        val partialMerge: Boolean = false,
    )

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
        val ignored = section(MARK_IGNORED).take(MAX_FILES_REPORTED)
        var detail = section(MARK_DETAIL).joinToString("\n").take(600)
        // [audit-p0b] Cleanup is part of the outcome: a merged worktree
        // that could not be removed is kept, and said so.
        val cleanupFailed = lines.any { it.trim() == MARK_CLEANUP_FAILED }
        if (cleanupFailed) {
            detail = (detail + "\nworktree/branch cleanup failed; it may still exist").trim()
        }
        val kept = cleanupFailed || lines.any { it.trim() == MARK_KEPT_WORKTREE }
        return when {
            lines.any { it.trim() == MARK_PARTIAL } -> MergeOutcome(
                Status.CONFLICT, files,
                detail.ifEmpty { "git apply failed partway and could not be rolled back" },
                ignored, keptWorktree = true, partialMerge = true,
            )
            lines.any { it.trim() == MARK_MERGED } ->
                MergeOutcome(Status.MERGED, files, detail, ignored, kept)
            lines.any { it.trim() == MARK_NO_CHANGES } ->
                MergeOutcome(Status.NO_CHANGES, emptyList(), detail, ignored, kept)
            lines.any { it.trim() == MARK_CONFLICT } ->
                MergeOutcome(Status.CONFLICT, files, detail, ignored, keptWorktree = true)
            lines.any { it.trim() == MARK_GONE } -> MergeOutcome(Status.FAILED, emptyList(),
                "the worktree directory is gone; nothing was merged")
            lines.any { it.trim() == MARK_APPLY_FAILED } -> MergeOutcome(Status.CONFLICT, files,
                detail.ifEmpty {
                    "git apply failed after a clean check and was rolled back; " +
                        "nothing was merged and the worktree is kept"
                },
                ignored, keptWorktree = true)
            lines.any { it.trim() == MARK_FAILED } -> MergeOutcome(
                Status.FAILED, files,
                detail.ifEmpty { "merge failed; nothing was merged" },
                ignored, keptWorktree = kept,
            )
            else -> MergeOutcome(Status.FAILED, files, "merge produced no result", ignored, kept)
        }
    }

    /**
     * [audit-p0b] The worktree a resumed child reattaches to, or null
     * when there is nothing safe to reattach to. A child that was kept
     * unmerged (failed / timed out / conflicted) resumes INSIDE its
     * worktree — resuming it in the parent tree silently drops the
     * isolation the delegation asked for. A merged / no-changes /
     * failed-to-create worktree is done and never reattached.
     */
    fun resumeInfo(info: Info?, newJobId: String): Info? {
        if (info == null || info.baseCommit.isBlank()) return null
        if (info.status != Status.RUNNING && info.status != Status.KEPT &&
            info.status != Status.CONFLICT
        ) return null
        return info.copy(
            jobId = newJobId, status = Status.RUNNING, detail = "",
            partialMerge = false,
        )
    }

    /**
     * [audit-p0b] The file_undo journal scope for a worktree child: its
     * own tree, never the parent's. Sharing one journal let a no-path
     * file_undo in either tree undo the other tree's last change.
     */
    fun journalKey(info: Info): String = info.parentSessionId + "-wt-" + info.childSessionId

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
            "or build what you need. Ignored files you create (a generated config, a .env) are preserved " +
            "when you finish: copied into the parent where it has no such file, otherwise the worktree " +
            "is kept and reported — they are not silently deleted, but a file the parent already has " +
            "is never overwritten. Do not commit, push, or touch ${info.projectDir}: when you finish " +
            "cleanly your diff is merged back automatically if it applies without conflict, and kept " +
            "on the branch for manual merging if it does not. List the files you changed in your report." +
            if (info.notCarried.isEmpty()) "" else
                "\nThese untracked parent files were NOT carried in (symlinks that could not be " +
                    "copied as regular files): ${info.notCarried.joinToString(", ")}. " +
                    "Recreate what you need inside the worktree; do not follow them into the parent."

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
            notCarried = outcome.notCarried,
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
            MergeOutcome(
                Status.FAILED, emptyList(),
                (e.message ?: "merge failed") + "; the worktree is kept",
                keptWorktree = true,
            )
        }
        return record(context, info.copy(
            status = outcome.status, files = outcome.files, detail = outcome.detail,
            ignoredFiles = outcome.ignoredFiles, keptWorktree = outcome.keptWorktree,
            partialMerge = outcome.partialMerge,
        ))
    }

    /** Mark a worktree kept-unmerged (child did not finish cleanly). */
    fun keep(context: Context, info: Info, why: String): Info =
        if (info.status == Status.RUNNING) {
            record(context, info.copy(status = Status.KEPT, detail = why, keptWorktree = true))
        } else info
}
