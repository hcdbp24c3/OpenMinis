package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.data.ContextOffload
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ApplyPatchTool
import com.openminis.app.tools.FileEditTool
import com.openminis.app.tools.FileJournal
import com.openminis.app.tools.FileReadTool
import com.openminis.app.tools.FileToolIO
import com.openminis.app.tools.FileUndoTool
import com.openminis.app.tools.FileWriteTool
import com.openminis.app.tools.ReadImageTool
import com.openminis.app.tools.SearchTools
import com.openminis.app.tools.ShellJobTool
import com.openminis.app.tools.ToolExecutionResult
import com.openminis.app.tools.TurnChangesTool
import java.io.File
import java.io.RandomAccessFile
import org.json.JSONObject

/**
 * [T-coding-m15-ssh] The tools other than `shell_execute` in a conversation
 * that runs on an SSH host.
 *
 * One rule decides where a file tool acts: a path under `/var/minis/` is the
 * phone (attachments, skills, memory, offloaded context — the app's own
 * storage, which the rest of the prompt refers to); every other path is the
 * host. The model is told this rule in the runtime prompt, and every refusal
 * below repeats the relevant half, so it cannot edit a local file while
 * believing it is remote or the other way round.
 *
 * Remote and working: file_read, file_write, file_edit, file_undo, grep, glob.
 * Local only (refused or explained here): shell_job start, turn_changes,
 * apply_patch (a multi-file patch cannot be made atomic over separate SSH
 * transfers, so it is refused rather than half-applied),
 * read_image of a remote path. See NOTES.md for the Review/Git panels and
 * shadow snapshots, which stay local.
 *
 * How a remote file is touched: the file is copied to a scratch file in the
 * sandbox (one ssh call, a byte-clean pipe, size-capped on the host before any
 * byte is sent), the existing local tool logic runs on that copy, and the
 * result is uploaded on stdin to a temp file beside the target and renamed over
 * it (atomic; the mode of an existing file is kept; a symlink is followed).
 * Content never travels on a command line.
 */
object SshTools {

    /** Largest remote file `file_read` will fetch. */
    const val MAX_READ_BYTES = 8L * 1024 * 1024

    const val TRANSFER_TIMEOUT_MS = 120_000L
    const val SEARCH_TIMEOUT_MS = 60_000L
    const val PATH_MAX = 4096

    private const val EXIT_ABSENT = 44
    private const val EXIT_IS_DIR = 45
    private const val EXIT_UNREADABLE = 46
    private const val EXIT_TOO_LARGE = 47
    private const val EXIT_MKDIR = 48
    private const val EXIT_WRITE = 49
    private const val EXIT_RENAME = 50
    private const val EXIT_CHANGED = 51
    private const val EXIT_NO_RG = 94
    private const val MARK_OK = "MINIS_OK"
    private const val MARK_SIZE = "MINIS_SIZE"
    private const val MARK_NO_RG = "MINIS_NO_RG"

    // ------------------------------------------------------------ tool list

    /**
     * In a remote conversation `shell_execute` gains one optional parameter,
     * `environment`, so the model can still run a command in the local sandbox,
     * and its `cwd` text describes remote directories. Every other conversation
     * gets the list back untouched (same instance), so its cached tool
     * definitions do not change.
     */
    fun adjustTools(context: Context, sessionId: String, tools: List<AgentToolDefinition>): List<AgentToolDefinition> {
        val profile = SshEnvironment.current(context, sessionId) ?: return tools
        return adjust(tools, SshHostResolver.displayName(profile))
    }

    fun adjust(tools: List<AgentToolDefinition>, label: String): List<AgentToolDefinition> = tools.map { tool ->
        if (tool.name != "shell_execute") {
            tool
        } else {
            val params = LinkedHashMap(tool.parameters)
            if (params.containsKey("cwd")) {
                params["cwd"] = AgentToolParam(
                    "string",
                    "Absolute directory ON THE SSH HOST to run the command in. Setting it also makes that directory this " +
                        "conversation's remote working directory for later calls. Omit to use the current one. Pass ~ to reset it.",
                )
            }
            params[SshEnvironment.ARG_ENVIRONMENT] = AgentToolParam(
                "string",
                "Where the command runs. Omit or \"${SshEnvironment.ENV_REMOTE}\": on the SSH host \"$label\" (this conversation's " +
                    "environment). \"${SshEnvironment.ENV_LOCAL}\": in the phone's local sandbox, for minis-* / android-* commands, " +
                    "skill scripts and files under /var/minis.",
                enumValues = listOf(SshEnvironment.ENV_REMOTE, SshEnvironment.ENV_LOCAL),
            )
            tool.copy(
                parameters = params,
                propertyOrdering = tool.propertyOrdering?.let { if (SshEnvironment.ARG_ENVIRONMENT in it) it else it + SshEnvironment.ARG_ENVIRONMENT },
            )
        }
    }

    // ------------------------------------------------------------- pure bits

    private fun q(s: String): String = SshCommand.q(s)

    /**
     * The shell expression for a remote path, or an error. Absolute paths are
     * quoted whole; `~` and `~/x` expand through "$HOME"; a relative path is
     * resolved against the remote working directory [dir].
     */
    fun pathExpr(path: String, dir: String?): Pair<String?, String?> {
        val p = path.trim()
        if (p.isEmpty()) return null to "Error: 'path' is required"
        if (p.length > PATH_MAX) return null to "Error: 'path' is too long."
        if (p.any { it == '\n' || it == '\r' || it == '\u0000' }) return null to "Error: 'path' must be a single line."
        return when {
            p == "~" -> "\"\$HOME\"" to null
            p.startsWith("~/") -> ("\"\$HOME\"/" + q(p.substring(2))) to null
            p.startsWith("/") -> q(p) to null
            !dir.isNullOrEmpty() -> q(dir.trimEnd('/') + "/" + p) to null
            else -> null to "Error: on the SSH host, 'path' must be absolute (or start with ~/) because no remote working directory is set: $p"
        }
    }

    fun fetchScript(pathExpr: String, cap: Long): String =
        "f=$pathExpr\n" +
            "[ -e \"\$f\" ] || exit $EXIT_ABSENT\n" +
            "[ -d \"\$f\" ] && exit $EXIT_IS_DIR\n" +
            "[ -r \"\$f\" ] || exit $EXIT_UNREADABLE\n" +
            "s=\$(wc -c < \"\$f\" | tr -d ' ') || exit $EXIT_UNREADABLE\n" +
            "[ \"\$s\" -le $cap ] || { echo \"$MARK_SIZE \$s\"; exit $EXIT_TOO_LARGE; }\n" +
            "cat -- \"\$f\"\n"

    /**
     * Receives the new content on stdin. [expectSize] guards a read-modify-write:
     * "absent", a byte count, or null for "whatever is there".
     */
    fun uploadScript(pathExpr: String, append: Boolean, expectSize: String?): String = buildString {
        append("f=").append(pathExpr).append('\n')
        append("if [ -L \"\$f\" ]; then r=\$(readlink -f -- \"\$f\" 2>/dev/null); [ -n \"\$r\" ] && f=\$r; fi\n")
        append("[ -d \"\$f\" ] && exit $EXIT_IS_DIR\n")
        append("d=\$(dirname -- \"\$f\")\n")
        append("[ -d \"\$d\" ] || mkdir -p -- \"\$d\" || exit $EXIT_MKDIR\n")
        append("old=absent; [ -e \"\$f\" ] && old=\$(wc -c < \"\$f\" | tr -d ' ')\n")
        if (expectSize != null) {
            append("[ \"\$old\" = ").append(q(expectSize)).append(" ] || { echo MINIS_CHANGED; exit $EXIT_CHANGED; }\n")
        }
        if (append) {
            append("cat >> \"\$f\" || exit $EXIT_WRITE\n")
        } else {
            append("t=\"\$f.minis-tmp.\$\$\"\n")
            append("cat > \"\$t\" || { rm -f -- \"\$t\"; exit $EXIT_WRITE; }\n")
            append("if [ -e \"\$f\" ]; then chmod --reference=\"\$f\" \"\$t\" 2>/dev/null || { [ -x \"\$f\" ] && chmod +x \"\$t\"; }; fi\n")
            append("mv -f -- \"\$t\" \"\$f\" || { rm -f -- \"\$t\"; exit $EXIT_RENAME; }\n")
        }
        append("echo \"$MARK_OK \$(wc -c < \"\$f\" | tr -d ' ')\"\n")
    }

    fun removeScript(pathExpr: String): String =
        "f=$pathExpr\n[ -d \"\$f\" ] && exit $EXIT_IS_DIR\nrm -f -- \"\$f\" || exit $EXIT_RENAME\necho \"$MARK_OK 0\"\n"

    /** The message for one of the scripts' own exit codes, or null. */
    fun fileError(code: Int, path: String, label: String): String? = when (code) {
        EXIT_ABSENT -> "Error: File not found on \"$label\": $path"
        EXIT_IS_DIR -> "Error: Path is a directory on \"$label\": $path"
        EXIT_UNREADABLE -> "Error: $path on \"$label\" cannot be read by the SSH user (permissions)."
        EXIT_MKDIR -> "Error: the parent directory of $path could not be created on \"$label\" (permissions)."
        EXIT_WRITE -> "Error: $path could not be written on \"$label\" (permissions or disk full). The file is unchanged."
        EXIT_RENAME -> "Error: $path could not be replaced on \"$label\" (permissions). The file is unchanged."
        EXIT_CHANGED -> "Error: $path changed on \"$label\" between reading and writing it, so nothing was written. Read it again and redo the edit."
        124 -> "Error: the transfer of $path timed out."
        else -> null
    }

    /** `MINIS_OK <bytes>` anywhere in [output] → bytes. */
    fun parseOk(output: String): Long? {
        for (line in output.lines()) {
            val t = line.trim()
            if (t.startsWith("$MARK_OK ")) return t.substring(MARK_OK.length + 1).trim().toLongOrNull()
        }
        return null
    }

    fun parseSize(firstLine: String): Long? {
        val t = firstLine.trim()
        return if (t.startsWith("$MARK_SIZE ")) t.substring(MARK_SIZE.length + 1).trim().toLongOrNull() else null
    }

    /** The search script of [SearchTools] with its `cd` replaced by a remote one and an rg check in front. */
    fun remoteSearchScript(localScript: String, dir: String?): String {
        val body = localScript.substringAfter('\n')
        val cd = if (dir.isNullOrEmpty()) "cd || exit ${SshCommand.EXIT_CD_FAILED}" else "cd ${q(dir)} || exit ${SshCommand.EXIT_CD_FAILED}"
        return "$cd\ncommand -v rg >/dev/null 2>&1 || { echo $MARK_NO_RG; exit $EXIT_NO_RG; }\n$body"
    }

    /** `grep -rn` stand-in for a host without ripgrep. */
    fun grepFallbackScript(args: JSONObject, dir: String?): String? {
        val pattern = if (args.has("pattern") && !args.isNull("pattern")) args.optString("pattern", "") else ""
        if (pattern.isEmpty()) return null
        val path = if (args.has("path") && !args.isNull("path")) args.optString("path", "").trim() else ""
        if (SearchTools.pathError(path) != null) return null
        val glob = if (args.has("glob") && !args.isNull("glob")) args.optString("glob", "").trim() else ""
        val limit = SearchTools.clampLimit(args.optInt("limit", 0))
        val sb = StringBuilder()
        sb.append(if (dir.isNullOrEmpty()) "cd" else "cd " + q(dir)).append(" || exit ").append(SshCommand.EXIT_CD_FAILED).append('\n')
        sb.append("grep -rnI")
        if (args.optBoolean("ignore_case", false)) sb.append(" -i")
        sb.append(if (args.optBoolean("fixed_strings", false)) " -F" else " -E")
        if (glob.isNotEmpty() && glob.indexOf('/') < 0) sb.append(" --include=").append(q(glob))
        sb.append(" --exclude-dir=.git --exclude-dir=node_modules")
        sb.append(" -e ").append(q(pattern)).append(" -- ").append(q(if (path.isEmpty()) "." else path))
        sb.append(" 2>/dev/null | cut -c1-400 | head -n ").append(limit + 1).append('\n')
        return sb.toString()
    }

    // `find -name` stand-in for the simple glob shapes (a bare file-name pattern, optionally under any directory); null for anything else.
    fun globFallbackScript(args: JSONObject, dir: String?): String? {
        val raw = if (args.has("pattern") && !args.isNull("pattern")) args.optString("pattern", "").trim() else ""
        val pattern = raw.removePrefix("**/")
        if (pattern.isEmpty() || pattern.indexOf('/') >= 0 || pattern.contains("**") || pattern.indexOf('{') >= 0) return null
        val path = if (args.has("path") && !args.isNull("path")) args.optString("path", "").trim() else ""
        if (SearchTools.pathError(path) != null) return null
        val limit = SearchTools.clampLimit(args.optInt("limit", 0))
        val sb = StringBuilder()
        sb.append(if (dir.isNullOrEmpty()) "cd" else "cd " + q(dir)).append(" || exit ").append(SshCommand.EXIT_CD_FAILED).append('\n')
        sb.append("find ").append(q(if (path.isEmpty()) "." else path))
        sb.append(" \\( -name .git -o -name node_modules \\) -prune -o -type f -name ").append(q(pattern))
        sb.append(" -print 2>/dev/null | sort | head -n ").append(limit + 1).append('\n')
        return sb.toString()
    }

    private fun localOnly(what: String, label: String, instead: String): String =
        "Error: $what works only in the phone's local sandbox, and this conversation runs on the SSH host \"$label\". " +
            "Nothing was done. $instead"

    // -------------------------------------------------------------- journal

    internal fun journalDir(context: Context, sessionId: String, profileId: String): File {
        val safe = sessionId.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("").ifEmpty { "default" }
        return File(File(context.cacheDir, "file_journal_ssh"), safe + "__" + profileId)
    }

    /** What a file was before a remote write, kept on the phone so file_undo can put it back. */
    private fun recordBefore(root: File, path: String, before: File?, tooLarge: Boolean) {
        try {
            val pre = File(root, "pre")
            pre.parentFile?.mkdirs()
            pre.delete()
            if (tooLarge) {
                // A sparse stand-in: FileJournal sees "larger than the cap" and keeps no copy.
                RandomAccessFile(pre, "rw").use { it.setLength(FileJournal.MAX_FILE_BYTES + 1) }
            } else if (before != null) {
                before.copyTo(pre, overwrite = true)
            }
            FileJournal.record(root, path, pre)
            pre.delete()
        } catch (_: Exception) {
            // Best effort, like the local journal.
        }
    }

    // ------------------------------------------------------------ transfers

    private class Fetched(val code: Int, val file: File?, val size: Long, val error: String?)

    /** Copy a remote file into a sandbox scratch file. The caller deletes [Fetched.file]. */
    private suspend fun fetch(
        context: Context,
        session: SshRunner.Session,
        profile: SshHostProfile,
        path: String,
        expr: String,
        cap: Long,
    ): Fetched {
        val scratch = SshRunner.scratch(context, ".out") ?: return Fetched(-1, null, 0, SshRunner.NOT_READY)
        val r = SshRunner.runScript(
            context, session, profile, fetchScript(expr, cap),
            SshRunner.scaledTimeout(context, profile, TRANSFER_TIMEOUT_MS),
            stdoutGuest = scratch.second,
        )
        if (r.exitCode == 0) return Fetched(0, scratch.first, scratch.first.length(), null)
        val failure = SshCommand.classify(r.exitCode, r.output)
        val size = if (r.exitCode == EXIT_TOO_LARGE) {
            try {
                parseSize(scratch.first.bufferedReader().use { it.readLine().orEmpty() }) ?: -1L
            } catch (_: Exception) {
                -1L
            }
        } else {
            0L
        }
        scratch.first.delete()
        val error = when {
            failure != null -> SshRunner.failureText(context, failure, profile, r.output).replace("the command did NOT run on the host", "nothing was read or written on the host")
            r.exitCode == -1 && r.output.startsWith("Error: ") -> r.output
            r.exitCode == EXIT_TOO_LARGE -> null
            else -> fileError(r.exitCode, path, SshHostResolver.displayName(profile))
                ?: "Error: reading $path on \"${SshHostResolver.displayName(profile)}\" failed (status ${r.exitCode})."
        }
        return Fetched(r.exitCode, null, size, error)
    }

    /** Send [source] (a sandbox scratch file) to the host. Returns (bytes on the host, error). */
    private suspend fun upload(
        context: Context,
        session: SshRunner.Session,
        profile: SshHostProfile,
        path: String,
        script: String,
        sourceGuest: String?,
    ): Pair<Long?, String?> {
        val r = SshRunner.runScript(context, session, profile, script, SshRunner.scaledTimeout(context, profile, TRANSFER_TIMEOUT_MS), stdinGuest = sourceGuest)
        if (r.exitCode == 0) {
            val bytes = parseOk(r.output)
            return if (bytes != null) bytes to null else null to "Error: writing $path on \"${SshHostResolver.displayName(profile)}\" did not confirm; read the file to check it."
        }
        val failure = SshCommand.classify(r.exitCode, r.output)
        val error = when {
            failure != null -> SshRunner.failureText(context, failure, profile, r.output).replace("the command did NOT run on the host", "the write did not complete on the host") +
                " Read the file before writing again."
            r.exitCode == -1 && r.output.startsWith("Error: ") -> r.output
            else -> fileError(r.exitCode, path, SshHostResolver.displayName(profile))
                ?: "Error: writing $path on \"${SshHostResolver.displayName(profile)}\" failed (status ${r.exitCode})."
        }
        return null to error
    }

    // ------------------------------------------------------------ intercept

    private fun argPath(args: JSONObject): String =
        if (args.has("path") && !args.isNull("path")) args.optString("path", "") else ""

    /**
     * Null = the tool runs locally as before (a local conversation, a tool this
     * object does not handle, or a path under /var/minis). Otherwise the result
     * of running it on the host, or the reason it did not run.
     */
    suspend fun intercept(
        context: Context,
        activeSessionId: String,
        fsSessionId: String,
        name: String,
        argsJson: String,
        isSubAgent: Boolean,
    ): ToolExecutionResult? {
        val handled = name == ApplyPatchTool.NAME ||
            name == FileReadTool.NAME || name == FileWriteTool.NAME || name == FileEditTool.NAME ||
            name == FileUndoTool.NAME || name == SearchTools.GREP || name == SearchTools.GLOB ||
            name == ShellJobTool.NAME || name == TurnChangesTool.NAME || name == ReadImageTool.NAME
        if (!handled) return null
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return null
        }
        val title = args.optString("tool_title", name)
        fun fail(text: String) = ToolExecutionResult(text, false, toolTitle = title)

        // Tools that touch files: if the user switched environments mid-turn, hand the call back once.
        if (name != TurnChangesTool.NAME && name != ReadImageTool.NAME) {
            val listing = name == ShellJobTool.NAME && args.optString("action", "") != "start"
            if (!listing) SshEnvironment.switchNotice(context, fsSessionId)?.let { return fail(it) }
        }
        val profile = SshEnvironment.current(context, fsSessionId) ?: return null
        val label = SshHostResolver.displayName(profile)
        val path = argPath(args)

        when (name) {
            ShellJobTool.NAME -> {
                if (args.optString("action", "") != "start") return null
                return fail(
                    localOnly(
                        "shell_job", label,
                        "To run something long on the host, use ssh_job_start (detached on the host, " +
                            "polled with ssh_job_status / ssh_job_logs). For a job in the local sandbox, " +
                            "the user has to switch the conversation back to Local first.",
                    ),
                )
            }
            TurnChangesTool.NAME ->
                return fail(localOnly("turn_changes", label, "Changes on the host are not snapshotted; use `git status` and `git diff` through shell_execute."))
            ApplyPatchTool.NAME -> {
                // A patch whose every path is on the phone runs locally.
                val patchPaths = ApplyPatchTool.pathsOf(args.optString("patch", ""))
                if (patchPaths.isNotEmpty() && patchPaths.all { SshEnvironment.isLocalPath(it) }) return null
                return fail(
                    localOnly(
                        "apply_patch", label,
                        "It cannot be atomic across separate SSH transfers, so it is refused on the host rather " +
                            "than half-applied. Use file_edit/file_write per file, or shell_execute with git apply.",
                    ),
                )
            }
            ReadImageTool.NAME -> {
                if (path.isEmpty() || SshEnvironment.isLocalPath(path) || path.startsWith("minis://")) return null
                return fail(localOnly("read_image", label, "It can read images under /var/minis on the phone, not files on the host."))
            }
        }

        if (name == FileUndoTool.NAME) {
            if (path.isNotEmpty() && SshEnvironment.isLocalPath(path)) return null
        } else if (name == SearchTools.GREP || name == SearchTools.GLOB) {
            if (path.isNotEmpty() && SshEnvironment.isLocalPath(path)) return null
        } else if (path.isBlank()) {
            return fail("Error: 'path' is required")
        } else if (SshEnvironment.isLocalPath(path)) {
            return null
        }

        val session = SshRunner.Session(activeSessionId, fsSessionId)
        val dir = SshEnvironment.effectiveDir(context, fsSessionId, profile)
        return try {
            if (name == FileUndoTool.NAME) {
                val root = journalDir(context, fsSessionId, profile.id)
                val entries = FileJournal.entries(root)
                val wanted = path.trim()
                val entry = if (wanted.isEmpty()) entries.lastOrNull() else entries.lastOrNull { it.linuxPath == wanted }
                if (entry == null) {
                    // Nothing recorded for the host: an unnamed undo falls through to the local journal.
                    return if (wanted.isEmpty()) null else fail(
                        "Error: nothing to undo for $wanted on \"$label\". Only changes made by file_write or file_edit in this conversation are recorded.",
                    )
                }
                SshRunner.ensureTrusted(context, session, profile, isSubAgent)?.let { return fail(it) }
                return undo(context, session, profile, root, entry, dir, title)
            }
            SshRunner.ensureTrusted(context, session, profile, isSubAgent)?.let { return fail(it) }
            when (name) {
                FileReadTool.NAME -> read(context, session, profile, args, path, dir, title)
                FileWriteTool.NAME -> write(context, session, profile, fsSessionId, args, path, dir, title)
                FileEditTool.NAME -> edit(context, session, profile, fsSessionId, args, path, dir, title)
                else -> search(context, session, profile, name, args, dir, title)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            fail("Error: $name on \"$label\" failed unexpectedly. Nothing is known to have changed; check before repeating a write.")
        }
    }

    // ----------------------------------------------------------------- read

    private suspend fun read(
        context: Context, session: SshRunner.Session, profile: SshHostProfile,
        args: JSONObject, path: String, dir: String?, title: String,
    ): ToolExecutionResult {
        val (expr, pathErr) = pathExpr(path, dir)
        if (expr == null) return ToolExecutionResult(pathErr.orEmpty(), false, toolTitle = title)
        val offset = args.optInt("offset", 1).coerceAtLeast(1)
        val maxLength = args.optInt("max_length", 15000).coerceAtMost(50_000)
        val direction = args.optString("direction", "head")
        val lines = if (args.has("lines")) args.optInt("lines") else null
        if (lines != null && lines < 0) return ToolExecutionResult("Error: 'lines' must not be negative", false, toolTitle = title)

        val got = fetch(context, session, profile, path, expr, MAX_READ_BYTES)
        val file = got.file ?: return ToolExecutionResult(
            got.error ?: (
                "Error: $path on \"${SshHostResolver.displayName(profile)}\" is ${if (got.size >= 0) "${got.size} bytes" else "too large"}; file_read fetches remote files up to " +
                    "$MAX_READ_BYTES bytes. Use shell_execute (head, tail, sed -n, rg) to read part of it."
                ),
            false, toolTitle = title,
        )
        return try {
            FileToolIO.run("Reading $path") {
                FileReadTool.read(file, path, offset, lines, maxLength, direction, title)
            }
        } catch (e: FileToolIO.TimedOut) {
            ToolExecutionResult("Error: ${e.message}", false, toolTitle = title, timedOut = true)
        } catch (e: FileToolIO.OutOfMemory) {
            ToolExecutionResult("Error: ${e.message} Read a smaller range through shell_execute (head / tail / rg).", false, toolTitle = title)
        } finally {
            file.delete()
        }
    }

    // ---------------------------------------------------------------- write

    private suspend fun write(
        context: Context, session: SshRunner.Session, profile: SshHostProfile, fsSessionId: String,
        args: JSONObject, path: String, dir: String?, title: String,
    ): ToolExecutionResult {
        val content = args.optString("content", "")
        val append = args.optBoolean("append", false)
        if (ContextOffload.isOffloadPlaceholder(content)) {
            return ToolExecutionResult(ContextOffload.placeholderArgumentError("file_write", "content", "the file at $path"), false, toolTitle = title)
        }
        val (expr, pathErr) = pathExpr(path, dir)
        if (expr == null) return ToolExecutionResult(pathErr.orEmpty(), false, toolTitle = title)

        // What is there now, for file_undo. Larger than the journal keeps → no copy, and undo says so.
        val before = fetch(context, session, profile, path, expr, FileJournal.MAX_FILE_BYTES)
        val absent = before.code == EXIT_ABSENT
        val tooLarge = before.code == EXIT_TOO_LARGE
        if (before.file == null && !absent && !tooLarge) {
            return ToolExecutionResult(before.error ?: "Error: $path could not be checked on \"${SshHostResolver.displayName(profile)}\".", false, toolTitle = title)
        }
        val source = SshRunner.scratch(context, ".in")
        if (source == null) {
            before.file?.delete()
            return ToolExecutionResult(SshRunner.NOT_READY, false, toolTitle = title)
        }
        return try {
            source.first.writeText(content)
            val (bytes, error) = upload(context, session, profile, path, uploadScript(expr, append, null), source.second)
            if (bytes == null) {
                ToolExecutionResult(error.orEmpty(), false, toolTitle = title)
            } else {
                recordBefore(journalDir(context, fsSessionId, profile.id), path, before.file, tooLarge)
                ToolExecutionResult("Wrote to $path on \"${SshHostResolver.displayName(profile)}\" ($bytes bytes)", true, toolTitle = title)
            }
        } finally {
            source.first.delete()
            before.file?.delete()
        }
    }

    // ----------------------------------------------------------------- edit

    private suspend fun edit(
        context: Context, session: SshRunner.Session, profile: SshHostProfile, fsSessionId: String,
        args: JSONObject, path: String, dir: String?, title: String,
    ): ToolExecutionResult {
        val oldString = args.optString("old_string", "")
        val newString = args.optString("new_string", "")
        val replaceAll = args.optBoolean("replace_all", false)
        if (oldString.isEmpty()) return ToolExecutionResult("Error: 'old_string' is required and cannot be empty", false, toolTitle = title)
        if (ContextOffload.isOffloadPlaceholder(newString)) {
            return ToolExecutionResult(ContextOffload.placeholderArgumentError("file_edit", "new_string", "the file at $path"), false, toolTitle = title)
        }
        val (expr, pathErr) = pathExpr(path, dir)
        if (expr == null) return ToolExecutionResult(pathErr.orEmpty(), false, toolTitle = title)

        val before = fetch(context, session, profile, path, expr, FileToolIO.MAX_EDIT_BYTES)
        val original = before.file ?: return ToolExecutionResult(
            before.error ?: (
                "Error: $path on \"${SshHostResolver.displayName(profile)}\" is larger than ${FileToolIO.MAX_EDIT_BYTES} bytes; file_edit cannot handle it. " +
                    "Use shell_execute (e.g. sed or a script) for larger files."
                ),
            false, toolTitle = title,
        )
        val work = SshRunner.scratch(context, ".in")
        if (work == null) {
            original.delete()
            return ToolExecutionResult(SshRunner.NOT_READY, false, toolTitle = title)
        }
        return try {
            original.copyTo(work.first, overwrite = true)
            val edited = try {
                FileToolIO.run("Editing $path", writes = true) {
                    FileEditTool.edit(work.first, path, oldString, newString, replaceAll, title)
                }
            } catch (e: FileToolIO.TimedOut) {
                return ToolExecutionResult("Error: ${e.message}", false, toolTitle = title, timedOut = true)
            } catch (e: FileToolIO.OutOfMemory) {
                return ToolExecutionResult("Error: ${e.message} Use shell_execute (e.g. sed or a script) for large files.", false, toolTitle = title)
            }
            if (!edited.success) return edited
            val (bytes, error) = upload(
                context, session, profile, path,
                uploadScript(expr, append = false, expectSize = original.length().toString()),
                work.second,
            )
            if (bytes == null) {
                ToolExecutionResult(error.orEmpty(), false, toolTitle = title)
            } else {
                recordBefore(journalDir(context, fsSessionId, profile.id), path, original, tooLarge = false)
                edited.copy(output = edited.output.replace("Edited $path", "Edited $path on \"${SshHostResolver.displayName(profile)}\""))
            }
        } finally {
            work.first.delete()
            original.delete()
        }
    }

    // ----------------------------------------------------------------- undo

    private suspend fun undo(
        context: Context, session: SshRunner.Session, profile: SshHostProfile,
        root: File, entry: FileJournal.Entry, dir: String?, title: String,
    ): ToolExecutionResult {
        val path = entry.linuxPath
        val (expr, pathErr) = pathExpr(path, dir)
        if (expr == null) return ToolExecutionResult(pathErr.orEmpty(), false, toolTitle = title)
        // FileJournal's states: "0" = the change created the file, "1" = a copy was kept, "2" = too large to keep.
        when (entry.state) {
            "0" -> {
                val (ok, error) = upload(context, session, profile, path, removeScript(expr), null)
                if (ok == null) return ToolExecutionResult(error.orEmpty(), false, toolTitle = title)
            }
            "1" -> {
                val saved = File(root, entry.seq.toString() + ".bak")
                if (saved.isFile) {
                    val source = SshRunner.scratch(context, ".in") ?: return ToolExecutionResult(SshRunner.NOT_READY, false, toolTitle = title)
                    try {
                        saved.copyTo(source.first, overwrite = true)
                        val (ok, error) = upload(context, session, profile, path, uploadScript(expr, append = false, expectSize = null), source.second)
                        if (ok == null) return ToolExecutionResult(error.orEmpty(), false, toolTitle = title)
                    } finally {
                        source.first.delete()
                    }
                }
            }
        }
        // The host is restored (or there was nothing to restore); let the journal drop the entry and word the answer.
        val result = FileJournal.undo(root, path)
        File(root, "pre").delete()
        return ToolExecutionResult(
            if (result.success) result.message + " (on \"${SshHostResolver.displayName(profile)}\")" else result.message,
            result.success, toolTitle = title,
        )
    }

    // --------------------------------------------------------------- search

    private suspend fun search(
        context: Context, session: SshRunner.Session, profile: SshHostProfile,
        name: String, args: JSONObject, dir: String?, title: String,
    ): ToolExecutionResult {
        val isGlob = name == SearchTools.GLOB
        val built = if (isGlob) SearchTools.globScript(args, "/") else SearchTools.grepScript(args, "/")
        val local = built.first ?: return ToolExecutionResult(built.second ?: "Error: invalid arguments.", false, toolTitle = title)
        val limit = SearchTools.clampLimit(args.optInt("limit", 0))
        val empty = if (isGlob) "No files match." else "No matches."
        var r = SshRunner.runScript(context, session, profile, remoteSearchScript(local, dir), SshRunner.scaledTimeout(context, profile, SEARCH_TIMEOUT_MS))
        var note = ""
        if (r.exitCode == EXIT_NO_RG) {
            val fallback = (if (isGlob) globFallbackScript(args, dir) else grepFallbackScript(args, dir))
                ?: return ToolExecutionResult(
                    "Error: ripgrep (rg) is not installed on \"${SshHostResolver.displayName(profile)}\" and this pattern has no simple stand-in. " +
                        "Use `find` / `grep -rn` through shell_execute, or install ripgrep on the host.",
                    false, toolTitle = title,
                )
            r = SshRunner.runScript(context, session, profile, fallback, SshRunner.scaledTimeout(context, profile, SEARCH_TIMEOUT_MS))
            note = if (isGlob) {
                "\n[ripgrep is not installed on \"${SshHostResolver.displayName(profile)}\": used find -name, which ignores .gitignore]"
            } else {
                "\n[ripgrep is not installed on \"${SshHostResolver.displayName(profile)}\": used grep -E, whose regex syntax differs slightly and which ignores .gitignore]"
            }
        }
        SshCommand.classify(r.exitCode, r.output)?.let {
            return ToolExecutionResult(SshRunner.failureText(context, it, profile, r.output), false, toolTitle = title)
        }
        if (r.exitCode == -1 && r.output.startsWith("Error: ")) return ToolExecutionResult(r.output, false, toolTitle = title)
        if (r.exitCode == SshCommand.EXIT_CD_FAILED) {
            return ToolExecutionResult("Error: the remote working directory ${dir ?: "~"} is not available on \"${SshHostResolver.displayName(profile)}\".", false, toolTitle = title)
        }
        if (r.exitCode == 124) return ToolExecutionResult("Error: the search on \"${SshHostResolver.displayName(profile)}\" timed out; narrow the path or pattern.", false, toolTitle = title)
        val body = SshCommand.scrub(r.output, SshRunner.chainOrSelf(context, profile)).lines().filterNot { it.trim().startsWith("(exit code:") }.joinToString("\n")
        return ToolExecutionResult(SearchTools.render(body, limit, empty) + note, true, toolTitle = title)
    }
}
