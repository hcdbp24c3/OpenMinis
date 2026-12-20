package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.ContextOffload
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.ui.chat.ToolTitleReminder
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import org.json.JSONObject

/**
 * [batch1-apply-patch] Atomic multi-file patching.
 *
 * Format (the one models already know from other coding agents):
 *
 * ```
 * *** Begin Patch
 * *** Add File: /abs/new.txt
 * +line
 * *** Update File: /abs/existing.txt
 * @@
 *  context
 * -old
 * +new
 * *** Move File: /abs/old.txt -> /abs/new-name.txt
 * *** Delete File: /abs/gone.txt
 * *** End Patch
 * ```
 *
 * A Move may carry update hunks after its header (rename + edit in one op).
 * Paths are absolute Linux paths, exactly as in file_read/file_write/file_edit.
 *
 * Atomicity contract: every op is parsed and validated against the current
 * files, and every new file content is computed in memory, BEFORE anything
 * is written. One bad hunk, one missing file, one path that already exists
 * where an Add/Move wants to land — the whole patch is refused and no file
 * changes. [audit-p0b] Two ops naming the same file through different
 * paths (a symlink, a hard link, a case/Unicode alias, a symlinked
 * directory) are refused by inode/canonical identity, not by path
 * string; the total original + new bytes held in memory are capped, so
 * a 50-file patch cannot OOM mid-write; each file is re-checked against
 * its planned original right before it is written, and rollback only
 * touches a file that still holds what this patch wrote — a concurrent
 * change (shell, another chat) is reported, never silently overwritten
 * or deleted by the rollback. Rollback restores symlinks as symlinks
 * and permission bits as they were. The write phase itself cannot be a
 * filesystem transaction, so a failure mid-write rolls back the files
 * already written from the in-memory originals and says so. Each
 * touched file is journaled before it is
 * written, so file_undo steps back through a patch one file at a time, and
 * the turn snapshot (ShadowGit) sees the patch like any other file tool, so
 * turn_changes / Review changes show it.
 */
object ApplyPatchTool {
    const val NAME = "apply_patch"

    const val MAX_FILES = 50
    const val MAX_PATCH_CHARS = 262_144

    /**
     * [audit-p0b] Caps on what one patch holds in memory: the originals
     * kept for rollback plus the new contents. Per-file caps alone
     * allowed 50 x 8 MiB originals (and as much again in new content),
     * which could OOM mid-write with no rollback. Past either cap the
     * patch is refused before anything is read or written.
     */
    const val MAX_TOTAL_ORIGINAL_BYTES = 32L * 1024 * 1024
    const val MAX_TOTAL_NEW_BYTES = 32L * 1024 * 1024

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Apply one patch that adds, updates, deletes and/or moves several files ATOMICALLY: " +
            "every file and hunk is validated before anything is written, so one failure changes nothing. " +
            "Prefer this over several file_edit/file_write calls when one change touches multiple files. " +
            "Format:\n*** Begin Patch\n*** Add File: /abs/new.txt\n+line\n" +
            "*** Update File: /abs/existing.txt\n@@\n context\n-old\n+new\n" +
            "*** Move File: /abs/old.txt -> /abs/new.txt\n*** Delete File: /abs/gone.txt\n*** End Patch\n" +
            "Paths are absolute. Update hunks start with @@ and use ' ' context, '-' removed, '+' added lines; " +
            "the context+removed block must match exactly once in the file, so include enough context. " +
            "A Move may be followed by update hunks to rename and edit together. " +
            "file_undo steps back through the patch one file at a time; turn_changes shows the result.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user. Use the same language as the user."),
            "patch" to AgentToolParam("string", "The whole patch text, from '*** Begin Patch' to '*** End Patch'. Keep it as small as the change allows."),
        ),
        required = listOf("tool_title", "patch"),
        propertyOrdering = listOf("tool_title", "patch"),
    )

    // ------------------------------------------------------------------ ops

    enum class LineKind { CONTEXT, ADD, REMOVE }

    data class PatchLine(val kind: LineKind, val text: String)

    data class Hunk(val lines: List<PatchLine>)

    sealed interface Op {
        val paths: List<String>
        data class Add(val path: String, val lines: List<String>, val noFinalNewline: Boolean) : Op {
            override val paths get() = listOf(path)
        }
        data class Update(val path: String, val hunks: List<Hunk>, val noFinalNewline: Boolean) : Op {
            override val paths get() = listOf(path)
        }
        data class Delete(val path: String) : Op {
            override val paths get() = listOf(path)
        }
        data class Move(
            val from: String,
            val to: String,
            val hunks: List<Hunk>,
            val noFinalNewline: Boolean,
        ) : Op {
            override val paths get() = listOf(from, to)
        }
    }

    class PatchError(message: String) : Exception(message)

    private fun pathError(path: String): String? = when {
        path.isBlank() -> "a file path is empty"
        !path.startsWith("/") -> "path must be absolute: $path"
        path == "/" -> "path must name a file, not /"
        path.endsWith("/") -> "path must name a file, not a directory: $path"
        path.any { it == '\n' || it == '\r' || it == '\t' || it == '\u0000' } ->
            "path must be a single line without tabs: $path"
        path.split('/').any { it == ".." || it == "." } ->
            "path must not contain '.' or '..' steps: $path"
        path.contains("//") -> "path must not contain '//': $path"
        else -> null
    }

    /** Parse [patch]; throws [PatchError] with a model-readable reason. Pure. */
    fun parse(patch: String): List<Op> {
        if (patch.length > MAX_PATCH_CHARS) {
            throw PatchError("patch is ${patch.length} chars; apply_patch accepts at most $MAX_PATCH_CHARS. Split it.")
        }
        val raw = patch.replace("\r\n", "\n").replace('\r', '\n').lines()
        var i = 0
        while (i < raw.size && raw[i].isBlank()) i++
        if (i >= raw.size || raw[i].trim() != "*** Begin Patch") {
            throw PatchError("patch must start with '*** Begin Patch'")
        }
        i++
        val ops = mutableListOf<Op>()
        var ended = false
        while (i < raw.size) {
            val line = raw[i]
            if (line.isBlank()) { i++; continue }
            if (line.trim() == "*** End Patch") { ended = true; i++; break }
            val header = line.trim()
            i++
            when {
                header.startsWith("*** Add File:") -> {
                    val path = header.removePrefix("*** Add File:").trim()
                    pathError(path)?.let { throw PatchError(it) }
                    val lines = mutableListOf<String>()
                    var noFinal = false
                    while (i < raw.size && !raw[i].startsWith("*** ")) {
                        val l = raw[i]; i++
                        when {
                            l.startsWith("+") -> lines.add(l.substring(1))
                            l.startsWith("\\") -> noFinal = true
                            else -> throw PatchError("Add File $path: every content line must start with '+': $l")
                        }
                    }
                    ops.add(Op.Add(path, lines, noFinal))
                }
                header.startsWith("*** Delete File:") -> {
                    val path = header.removePrefix("*** Delete File:").trim()
                    pathError(path)?.let { throw PatchError(it) }
                    if (i < raw.size && !raw[i].startsWith("*** ") && raw[i].isNotBlank()) {
                        throw PatchError("Delete File $path takes no hunks")
                    }
                    ops.add(Op.Delete(path))
                }
                header.startsWith("*** Update File:") || header.startsWith("*** Move File:") -> {
                    val isMove = header.startsWith("*** Move File:")
                    var from = header.substringAfter(':').trim()
                    var to: String? = null
                    if (isMove) {
                        val arrow = from.indexOf(" -> ")
                        if (arrow < 0) throw PatchError("Move File needs '*** Move File: /abs/old -> /abs/new'")
                        to = from.substring(arrow + 4).trim()
                        from = from.substring(0, arrow).trim()
                    }
                    pathError(from)?.let { throw PatchError(it) }
                    to?.let { pathError(it)?.let { e -> throw PatchError(e) } }
                    val hunks = mutableListOf<Hunk>()
                    var current: MutableList<PatchLine>? = null
                    var noFinal = false
                    while (i < raw.size && !raw[i].startsWith("*** ")) {
                        val l = raw[i]; i++
                        when {
                            l.startsWith("@@") -> {
                                current = mutableListOf()
                                hunks.add(Hunk(current))
                            }
                            l.startsWith("\\") -> noFinal = true
                            else -> {
                                val hunk = current
                                    ?: throw PatchError("$from: hunk lines must follow a '@@' line")
                                when {
                                    l.isEmpty() -> hunk.add(PatchLine(LineKind.CONTEXT, ""))
                                    l[0] == ' ' -> hunk.add(PatchLine(LineKind.CONTEXT, l.substring(1)))
                                    l[0] == '-' -> hunk.add(PatchLine(LineKind.REMOVE, l.substring(1)))
                                    l[0] == '+' -> hunk.add(PatchLine(LineKind.ADD, l.substring(1)))
                                    else -> throw PatchError(
                                        "$from: hunk lines start with ' ', '-' or '+': $l",
                                    )
                                }
                            }
                        }
                    }
                    if (to != null) {
                        if (from == to) throw PatchError("Move File source and destination are the same: $from")
                        ops.add(Op.Move(from, to, hunks, noFinal))
                    } else {
                        if (hunks.isEmpty()) throw PatchError("Update File $from has no hunks")
                        ops.add(Op.Update(from, hunks, noFinal))
                    }
                }
                else -> throw PatchError("unknown patch header: $header")
            }
        }
        if (!ended) throw PatchError("patch must end with '*** End Patch'")
        while (i < raw.size) {
            if (raw[i].isNotBlank()) throw PatchError("text after '*** End Patch': ${raw[i]}")
            i++
        }
        if (ops.isEmpty()) throw PatchError("patch contains no file operations")
        if (ops.size > MAX_FILES) throw PatchError("patch touches ${ops.size} files; at most $MAX_FILES per call")
        val seen = HashSet<String>()
        for (op in ops) for (p in op.paths) {
            if (!seen.add(p)) throw PatchError("path appears more than once in the patch: $p")
        }
        return ops
    }

    /** Every Linux path a patch touches; empty when it does not parse. */
    fun pathsOf(patch: String): List<String> =
        try { parse(patch).flatMap { it.paths } } catch (_: PatchError) { emptyList() }

    // ------------------------------------------------------------- applying

    private class Planned(
        val op: Op,
        val source: File,
        val dest: File?,
        val original: ByteArray?,
        val newContent: ByteArray?,
        val added: Int,
        val removed: Int,
        val summary: String,
        /** [audit-p0b] The source was a symlink to this target: rollback
         *  recreates the link, not a regular file with the target's bytes. */
        val sourceSymlinkTarget: java.nio.file.Path? = null,
        /** [audit-p0b] Permission bits to restore on rollback. */
        val sourcePermissions: Set<java.nio.file.attribute.PosixFilePermission>? = null,
    )

    /**
     * [audit-p0b] Identity of a touched path for dedupe: the inode when
     * the file exists (hard links and symlinks to one file share it),
     * else the canonical folded path (a symlinked ancestor, a case or
     * Unicode alias of a not-yet-created name). Two ops with one
     * identity would write the same file twice and let order decide.
     */
    internal fun identityKey(file: File): String {
        val path = file.absoluteFile.toPath()
        val fileKey = try {
            if (Files.exists(path)) {
                Files.readAttributes(
                    path, java.nio.file.attribute.BasicFileAttributes::class.java,
                ).fileKey()
            } else null
        } catch (_: Exception) {
            null
        }
        return if (fileKey != null) "inode:$fileKey" else "path:" + FileToolIO.lockKey(file)
    }

    /** Read at most [limit] bytes; a file that grew past it is refused. */
    private fun readBounded(file: File, path: String): ByteArray {
        val limit = FileToolIO.MAX_EDIT_BYTES
        if (file.length() > limit) {
            throw PatchError("$path is larger than $limit bytes; use the shell")
        }
        val bytes = file.inputStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) {
                    throw PatchError("$path is larger than $limit bytes; use the shell")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
        return bytes
    }

    private fun symlinkTarget(file: File): java.nio.file.Path? =
        if (Files.isSymbolicLink(file.toPath())) {
            runCatching { Files.readSymbolicLink(file.toPath()) }.getOrNull()
        } else null

    private fun permissionsOf(file: File): Set<java.nio.file.attribute.PosixFilePermission>? =
        runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()

    private fun decodeText(bytes: ByteArray, path: String): String {
        if (bytes.any { it == 0.toByte() }) throw PatchError("$path looks binary; apply_patch only edits text")
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            throw PatchError("$path is not valid UTF-8 text; apply_patch cannot edit it")
        }
    }

    private fun lineCount(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        var n = bytes.count { it == '\n'.code.toByte() }
        if (bytes.last() != '\n'.code.toByte()) n++
        return n
    }

    /** Apply [hunks] to [content]; throws [PatchError] when a hunk does not match exactly once. */
    internal fun applyHunks(content: String, hunks: List<Hunk>, path: String, noFinalNewline: Boolean): String {
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val hadFinal = content.endsWith("\n")
        val lines = content.replace("\r\n", "\n").split("\n").toMutableList()
        if (hadFinal && lines.isNotEmpty()) lines.removeAt(lines.size - 1)
        if (content.isEmpty()) lines.clear()
        for ((index, hunk) in hunks.withIndex()) {
            val oldBlock = hunk.lines.filter { it.kind != LineKind.ADD }.map { it.text }
            val newBlock = hunk.lines.filter { it.kind != LineKind.REMOVE }.map { it.text }
            if (oldBlock.isEmpty()) {
                throw PatchError("$path hunk ${index + 1} has no context or removed lines, so its position is ambiguous; add context lines")
            }
            if (oldBlock == newBlock) throw PatchError("$path hunk ${index + 1} changes nothing")
            val matches = mutableListOf<Int>()
            var at = 0
            while (at + oldBlock.size <= lines.size) {
                if (lines.subList(at, at + oldBlock.size) == oldBlock) matches.add(at)
                at++
            }
            when {
                matches.isEmpty() -> throw PatchError(
                    "$path hunk ${index + 1} does not match the file (context/removed lines not found). " +
                        "Re-read the file and redo the patch; nothing was written.",
                )
                matches.size > 1 -> throw PatchError(
                    "$path hunk ${index + 1} matches ${matches.size} places; add more context so it matches exactly once. Nothing was written.",
                )
            }
            val start = matches[0]
            repeat(oldBlock.size) { lines.removeAt(start) }
            lines.addAll(start, newBlock)
        }
        if (lines.isEmpty()) return ""
        val joined = lines.joinToString(eol)
        return if (hadFinal && !noFinalNewline) joined + eol else joined
    }

    private fun plan(op: Op, resolve: (String) -> File): Planned = when (op) {
        is Op.Add -> {
            val file = resolve(op.path)
            if (file.exists() || Files.isSymbolicLink(file.toPath())) {
                throw PatchError("Add File ${op.path}: the file already exists; use Update File")
            }
            val text = if (op.lines.isEmpty()) "" else
                op.lines.joinToString("\n") + if (op.noFinalNewline) "" else "\n"
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size > FileToolIO.MAX_EDIT_BYTES) throw PatchError("Add File ${op.path} is too large")
            Planned(op, file, null, null, bytes, op.lines.size, 0, "A +${op.lines.size} -0 ${op.path}")
        }
        is Op.Delete -> {
            val file = resolve(op.path)
            if (!file.isFile) throw PatchError("Delete File ${op.path}: no such file")
            val original = readBounded(file, op.path)
            Planned(op, file, null, original, null, 0, lineCount(original),
                "D +0 -${lineCount(original)} ${op.path}",
                sourceSymlinkTarget = symlinkTarget(file),
                sourcePermissions = permissionsOf(file))
        }
        is Op.Update -> {
            val file = resolve(op.path)
            if (!file.isFile) throw PatchError("Update File ${op.path}: no such file")
            val original = readBounded(file, op.path)
            val updated = applyHunks(decodeText(original, op.path), op.hunks, op.path, op.noFinalNewline)
            val bytes = updated.toByteArray(Charsets.UTF_8)
            if (bytes.contentEquals(original)) throw PatchError("Update File ${op.path} changes nothing")
            val added = op.hunks.sumOf { h -> h.lines.count { it.kind == LineKind.ADD } }
            val removed = op.hunks.sumOf { h -> h.lines.count { it.kind == LineKind.REMOVE } }
            Planned(op, file, null, original, bytes, added, removed, "M +$added -$removed ${op.path}",
                sourceSymlinkTarget = symlinkTarget(file),
                sourcePermissions = permissionsOf(file))
        }
        is Op.Move -> {
            val source = resolve(op.from)
            val dest = resolve(op.to)
            if (!source.isFile) throw PatchError("Move File ${op.from}: no such file")
            if (dest.exists() || Files.isSymbolicLink(dest.toPath())) {
                throw PatchError("Move File ${op.to}: the destination already exists")
            }
            val original = readBounded(source, op.from)
            val bytes = if (op.hunks.isEmpty()) original else
                applyHunks(decodeText(original, op.from), op.hunks, op.from, op.noFinalNewline)
                    .toByteArray(Charsets.UTF_8)
            val added = op.hunks.sumOf { h -> h.lines.count { it.kind == LineKind.ADD } }
            val removed = op.hunks.sumOf { h -> h.lines.count { it.kind == LineKind.REMOVE } }
            Planned(op, source, dest, original, bytes, added, removed,
                "R +$added -$removed ${op.from} -> ${op.to}",
                sourceSymlinkTarget = symlinkTarget(source),
                sourcePermissions = permissionsOf(source))
        }
    }

    /**
     * Validate everything, then write. [resolve] maps a Linux path to its
     * host file; [beforeWrite] is called with (Linux path, host file) right
     * before that file changes (the undo journal). Pure apart from file I/O,
     * so tests run it on temp files.
     */
    internal fun apply(
        ops: List<Op>,
        resolve: (String) -> File,
        beforeWrite: (String, File) -> Unit = { _, _ -> },
    ): ToolExecutionResult {
        // [audit-p0b] Size guard before reading anything: the sum of the
        // files this patch would hold in memory, from their lengths.
        try {
            var originalTotal = 0L
            for (op in ops) {
                val sourcePath = when (op) {
                    is Op.Add -> null
                    is Op.Update -> op.path
                    is Op.Delete -> op.path
                    is Op.Move -> op.from
                } ?: continue
                val f = resolve(sourcePath)
                if (f.isFile) originalTotal += f.length()
            }
            if (originalTotal > MAX_TOTAL_ORIGINAL_BYTES) {
                return ToolExecutionResult(
                    "Error: this patch would hold $originalTotal bytes of originals in memory " +
                        "(at most $MAX_TOTAL_ORIGINAL_BYTES); split it. Nothing was written.",
                    false,
                )
            }
        } catch (e: Exception) {
            return ToolExecutionResult(
                "Error: could not validate the patch (${e.message}). Nothing was written.", false,
            )
        }
        val planned = try {
            val list = ops.map { plan(it, resolve) }
            // [audit-p0b] Dedupe by identity, not path string: two ops
            // on one inode (symlink/hard link/alias) refuse the patch.
            val byIdentity = HashMap<String, String>()
            for (pl in list) {
                val touched = when (val op = pl.op) {
                    is Op.Add -> listOf(op.path to pl.source)
                    is Op.Update -> listOf(op.path to pl.source)
                    is Op.Delete -> listOf(op.path to pl.source)
                    is Op.Move -> listOf(op.from to pl.source, op.to to pl.dest!!)
                }
                for ((linuxPath, hostFile) in touched) {
                    // Both keys: inode catches hard links, the folded
                    // canonical path catches case/Unicode/symlinked-dir
                    // aliases of a name that does not exist yet.
                    val keys = listOf(identityKey(hostFile), "path:" + FileToolIO.lockKey(hostFile))
                        .distinct()
                    val earlier = keys.firstNotNullOfOrNull { byIdentity[it] }
                    keys.forEach { byIdentity[it] = linuxPath }
                    if (earlier != null) {
                        throw PatchError(
                            "$earlier and $linuxPath are the same file (symlink, hard link or " +
                                "path alias); a patch may touch a file only once. Nothing was written.",
                        )
                    }
                }
            }
            val newTotal = list.sumOf { (it.newContent?.size ?: 0).toLong() }
            if (newTotal > MAX_TOTAL_NEW_BYTES) {
                throw PatchError(
                    "this patch would hold $newTotal bytes of new content in memory " +
                        "(at most $MAX_TOTAL_NEW_BYTES); split it. Nothing was written.",
                )
            }
            list
        } catch (e: PatchError) {
            return ToolExecutionResult("Error: ${e.message}", false)
        } catch (e: OutOfMemoryError) {
            return ToolExecutionResult(
                "Error: ran out of memory validating the patch. Nothing was written.", false,
            )
        } catch (e: Exception) {
            return ToolExecutionResult(
                "Error: could not validate the patch (${e.message}). Nothing was written.", false,
            )
        }

        val started = mutableListOf<Planned>()
        try {
            for (p in planned) {
                // [audit-p0b] Validation is stale the moment it is done:
                // a shell command or another chat may have changed a
                // file since planning. Re-check each file against its
                // planned original right before writing it; a change
                // aborts the patch instead of overwriting that work.
                recheck(p)
                started.add(p)
                when (val op = p.op) {
                    is Op.Add -> {
                        beforeWrite(op.path, p.source)
                        p.source.parentFile?.mkdirs()
                        FileToolIO.replaceContents(p.source, p.newContent!!)
                    }
                    is Op.Update -> {
                        beforeWrite(op.path, p.source)
                        FileToolIO.replaceContents(p.source, p.newContent!!)
                    }
                    is Op.Delete -> {
                        beforeWrite(op.path, p.source)
                        if ((p.source.exists() || Files.isSymbolicLink(p.source.toPath())) &&
                            !p.source.delete()
                        ) {
                            throw PatchError("could not delete ${op.path}")
                        }
                    }
                    is Op.Move -> {
                        // Journal order matters for file_undo (LIFO): source
                        // first, destination second, so undo removes the new
                        // name before restoring the old one.
                        beforeWrite(op.from, p.source)
                        beforeWrite(op.to, p.dest!!)
                        p.dest.parentFile?.mkdirs()
                        FileToolIO.replaceContents(p.dest, p.newContent!!)
                        p.sourcePermissions?.let { perms ->
                            runCatching { Files.setPosixFilePermissions(p.dest.toPath(), perms) }
                        }
                        if (!p.source.delete()) throw PatchError("could not remove ${op.from} after moving it")
                    }
                }
            }
        } catch (e: Exception) {
            val rollbackFailures = rollback(started)
            val note = if (rollbackFailures.isEmpty()) {
                "Every file was rolled back; nothing changed."
            } else {
                "Rollback could not restore: ${rollbackFailures.joinToString(", ")}. Check those files."
            }
            return ToolExecutionResult("Error: ${e.message}. $note", false)
        } catch (e: OutOfMemoryError) {
            // [audit-p0b] Even OOM mid-write attempts the rollback from
            // the in-memory originals before reporting.
            val rollbackFailures = runCatching { rollback(started) }.getOrDefault(
                started.map { it.op.paths.joinToString(" -> ") },
            )
            val note = if (rollbackFailures.isEmpty()) {
                "Every file was rolled back; nothing changed."
            } else {
                "Rollback could not restore: ${rollbackFailures.joinToString(", ")}. Check those files."
            }
            return ToolExecutionResult("Error: ran out of memory applying the patch. $note", false)
        }

        val added = planned.sumOf { it.added }
        val removed = planned.sumOf { it.removed }
        val sb = StringBuilder()
        sb.append("Applied patch atomically: ${planned.size} file(s), +$added -$removed\n")
        for (p in planned) sb.append("  ").append(p.summary).append('\n')
        sb.append("turn_changes shows this in the turn diff. file_undo steps back one file at a time.")
        return ToolExecutionResult(sb.toString(), true)
    }

    /** [audit-p0b] The file still matches what planning saw, or abort. */
    private fun recheck(p: Planned) {
        fun changed(path: String): Nothing = throw PatchError(
            "$path changed while the patch was being validated (another writer?); " +
                "re-read it and redo the patch",
        )
        when (val op = p.op) {
            is Op.Add -> {
                if (p.source.exists() || Files.isSymbolicLink(p.source.toPath())) changed(op.path)
            }
            is Op.Update, is Op.Delete -> {
                val path = op.paths.first()
                if (symlinkTarget(p.source) != p.sourceSymlinkTarget) changed(path)
                if (!p.source.isFile) changed(path)
                if (!readBounded(p.source, path).contentEquals(p.original)) changed(path)
            }
            is Op.Move -> {
                if (symlinkTarget(p.source) != p.sourceSymlinkTarget) changed(op.from)
                if (!p.source.isFile) changed(op.from)
                if (!readBounded(p.source, op.from).contentEquals(p.original)) changed(op.from)
                if (p.dest!!.exists() || Files.isSymbolicLink(p.dest.toPath())) changed(op.to)
            }
        }
    }

    /**
     * Roll back [started] in reverse. [audit-p0b] A file is only touched
     * when it still holds exactly what this patch left there; anything
     * else is a concurrent change and is reported, not overwritten.
     * Symlinks are recreated as symlinks and modes restored.
     */
    private fun rollback(started: List<Planned>): List<String> {
        val failures = mutableListOf<String>()
        fun holds(file: File, expected: ByteArray?): Boolean = try {
            when {
                expected == null ->
                    !file.exists() && !Files.isSymbolicLink(file.toPath())
                !file.isFile -> false
                else -> readBounded(file, file.path).contentEquals(expected)
            }
        } catch (_: Exception) {
            false
        }
        fun restoreSource(p: Planned, linuxPath: String) {
            val target = p.sourceSymlinkTarget
            if (target != null) {
                // The patch deleted or wrote through the link. Put the
                // link itself back; the target file was never ours to
                // rewrite here (an Update through it is restored by
                // writing the original bytes through the restored link).
                if (Files.isSymbolicLink(p.source.toPath()) &&
                    symlinkTarget(p.source) == target
                ) {
                    FileToolIO.replaceContents(p.source, p.original!!)
                } else if (!p.source.exists() && !Files.isSymbolicLink(p.source.toPath())) {
                    p.source.parentFile?.mkdirs()
                    Files.createSymbolicLink(p.source.toPath(), target)
                } else {
                    failures.add("$linuxPath (changed since the patch; left as it is)")
                    return
                }
            } else {
                p.source.parentFile?.mkdirs()
                FileToolIO.replaceContents(p.source, p.original!!)
                p.sourcePermissions?.let { perms ->
                    runCatching { Files.setPosixFilePermissions(p.source.toPath(), perms) }
                }
            }
        }
        for (p in started.asReversed()) {
            try {
                when (val op = p.op) {
                    is Op.Add -> {
                        if (holds(p.source, p.newContent)) {
                            if (!p.source.delete()) failures.add(op.path)
                        } else if (p.source.exists() || Files.isSymbolicLink(p.source.toPath())) {
                            failures.add("${op.path} (changed since the patch; left as it is)")
                        }
                    }
                    is Op.Update -> {
                        if (holds(p.source, p.newContent) &&
                            symlinkTarget(p.source) == p.sourceSymlinkTarget
                        ) {
                            restoreSource(p, op.path)
                        } else {
                            failures.add("${op.path} (changed since the patch; left as it is)")
                        }
                    }
                    is Op.Delete -> {
                        if (holds(p.source, null)) {
                            restoreSource(p, op.path)
                        } else {
                            failures.add("${op.path} (recreated since the patch; left as it is)")
                        }
                    }
                    is Op.Move -> {
                        val destHeld = holds(p.dest!!, p.newContent)
                        if (destHeld) {
                            if (!p.dest.delete()) failures.add(op.to)
                        } else if (p.dest.exists() || Files.isSymbolicLink(p.dest.toPath())) {
                            failures.add("${op.to} (changed since the patch; left as it is)")
                        }
                        // Source: still there with the original (the move
                        // failed before removing it), or gone (restore it).
                        when {
                            holds(p.source, p.original) &&
                                symlinkTarget(p.source) == p.sourceSymlinkTarget -> Unit
                            holds(p.source, null) -> restoreSource(p, op.from)
                            else -> failures.add(
                                "${op.from} (changed since the patch; left as it is)",
                            )
                        }
                    }
                }
            } catch (_: Exception) {
                failures.add(p.op.paths.joinToString(" -> "))
            }
        }
        return failures
    }

    // ------------------------------------------------------------ Android

    fun execute(
        argsJson: String,
        sessionId: String,
        context: Context,
        // [audit-p0b] Undo-journal scope: a worktree child journals
        // against its own tree, never the parent's (see
        // WorktreeAgents.journalKey). Defaults to the session.
        journalSessionId: String = sessionId,
    ): ToolExecutionResult {
        val args = try { JSONObject(argsJson) } catch (_: Exception) {
            return ToolExecutionResult("Error: arguments are not valid JSON", false)
        }
        val toolTitle = ToolTitleReminder.titleOf(args) ?: NAME
        val patch = args.optString("patch", "")
        if (patch.isBlank()) {
            return ToolExecutionResult("Error: 'patch' is required", false, toolTitle = toolTitle)
        }
        // Same offload-placeholder guard as file_write/file_edit: a patch
        // re-issued from rewritten history must not write the stub.
        ContextOffload.placeholderRefusal(NAME, "patch", patch, "the patched files")?.let {
            return ToolExecutionResult(it, false, toolTitle = toolTitle)
        }
        val ops = try {
            parse(patch)
        } catch (e: PatchError) {
            return ToolExecutionResult("Error: ${e.message}. Nothing was written.", false, toolTitle = toolTitle)
        }
        for (path in ops.flatMap { it.paths }) {
            if (com.openminis.app.sandbox.MinisManual.isManualPath(path)) {
                return ToolExecutionResult(
                    com.openminis.app.sandbox.MinisManual.readOnlyError(path) + " Nothing was written.",
                    false, toolTitle = toolTitle,
                )
            }
            if (PRootKernel.isLinuxPathUnderReadOnlyMount(path)) {
                return ToolExecutionResult(
                    "Error: $path is inside a read-only mounted folder and cannot be modified. Nothing was written.",
                    false, toolTitle = toolTitle,
                )
            }
        }
        val resolved = HashMap<String, File>()
        for (path in ops.flatMap { it.paths }) {
            resolved[path] = PRootKernel.resolveSessionHostPath(sessionId, path, context)
                ?: return ToolExecutionResult(
                    "Error: Cannot resolve path: $path. Nothing was written.", false, toolTitle = toolTitle,
                )
        }
        return try {
            FileToolIO.run("Applying patch", writes = true) {
                // Hold every touched file's turn (sorted, so two patches
                // cannot deadlock) while validating and writing: a
                // concurrent file_edit of one of them waits instead of
                // interleaving with the validate/write pair.
                FileToolIO.withPathLocks(resolved.values.toList(), "Applying patch") {
                    apply(ops, resolve = { resolved.getValue(it) }) { linuxPath, hostFile ->
                        FileJournal.record(FileJournal.dir(context, journalSessionId), linuxPath, hostFile)
                    }
                }
            }.copy(toolTitle = toolTitle)
        } catch (e: FileToolIO.TimedOut) {
            ToolExecutionResult("Error: ${e.message}", false, toolTitle = toolTitle, timedOut = true)
        } catch (e: FileToolIO.OutOfMemory) {
            ToolExecutionResult("Error: ${e.message}", false, toolTitle = toolTitle)
        } catch (e: Exception) {
            ToolExecutionResult("Error applying patch: ${e.message}", false, toolTitle = toolTitle)
        }
    }
}
