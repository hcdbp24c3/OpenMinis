package com.openminis.app.ui.sandbox

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/*
 * [fork: files-m16] What the file browser does to files besides showing and
 * downloading them: new file / folder, rename, counting what a delete would
 * remove, copy and move, and the facts of the details dialog. Plain java.io /
 * java.nio, so all of it runs in a JVM test. Nothing here follows a symbolic
 * link: a link is renamed, copied, moved and counted as the link it is.
 */

/** Which names a file or folder in the sandbox may have. */
internal object FileNameRules {
    /** A name on Linux is at most 255 bytes. */
    const val MAX_BYTES = 255

    private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** Why [name] cannot be used, in words for the user; null when it can. */
    fun problem(name: String): String? {
        if (name.isEmpty()) return "Type a name."
        if (name == "." || name == "..") return "\"$name\" cannot be used as a name."
        for (ch in name) {
            if (ch == '/') return "A name cannot contain \"/\"."
            if (ch < ' ' || ch == '\u007f') return "A name cannot contain control characters."
        }
        if (utf8Length(name) > MAX_BYTES) return "The name is too long."
        return null
    }

    /**
     * A name that came from outside (a document picked on the phone) made
     * usable: separators and control characters become `_`, `.` / `..` / empty
     * become `_`, and an over-long name is cut before its extension.
     */
    fun clean(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) sb.append(if (ch == '/' || ch < ' ' || ch == '\u007f') '_' else ch)
        var name = sb.toString()
        if (name.isEmpty() || name == "." || name == "..") return "_"
        if (utf8Length(name) > MAX_BYTES) {
            val parts = ExportNames.splitExtension(name)
            val ext = if (utf8Length(parts.second) > 20) "" else parts.second
            name = ExportNames.fitBytes(parts.first, maxOf(1, MAX_BYTES - utf8Length(ext))) + ext
        }
        return name
    }
}

/** What a delete would remove, the selected rows included. */
internal data class TreeCount(
    val files: Int = 0,
    val folders: Int = 0,
    val links: Int = 0,
    val bytes: Long = 0L,
    /** The count stopped at the cap: there is more than this. */
    val truncated: Boolean = false,
) {
    val total: Int get() = files + folders + links
}

/** How a copy or move ended. */
internal class TransferReport(
    val done: Int,
    /** One line per row that was not transferred, "name: reason". */
    val problems: List<String>,
    val cancelled: Boolean,
)

/** The facts shown by "Details". */
internal data class FileDetails(
    val kind: String,
    /** Bytes of a file; null for a folder. */
    val size: Long?,
    val modifiedMs: Long,
    /** `rwxr-xr-x`, or null when the file system has no such thing. */
    val permissions: String?,
    /** Where a symbolic link points. */
    val linkTarget: String?,
    /** Rows directly inside a folder. */
    val childCount: Int?,
)

internal object FileOps {

    private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** True when something is at [file], a dangling link included. */
    fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /**
     * [name], or `name (1).ext`, `name (2).ext` ... when [dir] already has it.
     * Nothing in [dir] is ever overwritten by a paste or an import.
     */
    fun freeName(dir: File, name: String, isDirectory: Boolean): String {
        if (!existsNoFollow(File(dir, name))) return name
        val parts = if (isDirectory) name to "" else ExportNames.splitExtension(name)
        var n = 1
        while (true) {
            val suffix = " ($n)" + parts.second
            val base = ExportNames.fitBytes(parts.first, maxOf(1, FileNameRules.MAX_BYTES - utf8Length(suffix)))
            val candidate = base + suffix
            if (!existsNoFollow(File(dir, candidate))) return candidate
            n++
        }
    }

    /** Creates an empty folder. Returns what went wrong, or null. */
    fun createFolder(dir: File, name: String): String? {
        FileNameRules.problem(name)?.let { return it }
        val target = File(dir, name)
        if (existsNoFollow(target)) return "\"$name\" already exists."
        return try {
            Files.createDirectory(target.toPath())
            null
        } catch (e: Exception) {
            "The folder could not be created: ${reason(e)}"
        }
    }

    /** Creates an empty file. Returns what went wrong, or null. */
    fun createFile(dir: File, name: String): String? {
        FileNameRules.problem(name)?.let { return it }
        val target = File(dir, name)
        if (existsNoFollow(target)) return "\"$name\" already exists."
        return try {
            Files.createFile(target.toPath())
            null
        } catch (e: Exception) {
            "The file could not be created: ${reason(e)}"
        }
    }

    /** Renames [file] in its folder. Returns what went wrong, or null. */
    fun rename(file: File, newName: String): String? {
        FileNameRules.problem(newName)?.let { return it }
        if (newName == file.name) return null
        val parent = file.parentFile ?: return "This item cannot be renamed."
        if (!existsNoFollow(file)) return "\"${file.name}\" no longer exists."
        val target = File(parent, newName)
        if (existsNoFollow(target)) return "\"$newName\" already exists."
        return try {
            // No REPLACE_EXISTING: a name taken in the meantime is an error, not an overwrite.
            Files.move(file.toPath(), target.toPath())
            null
        } catch (e: Exception) {
            "Could not rename: ${reason(e)}"
        }
    }

    /**
     * Counts what deleting [roots] removes, the roots themselves included,
     * without following links. Stops at [cap] items and says so.
     */
    fun count(roots: List<File>, cap: Int = 50_000, isCancelled: () -> Boolean = { false }): TreeCount {
        var files = 0
        var folders = 0
        var links = 0
        var bytes = 0L
        var truncated = false
        val visitor = object : SimpleFileVisitor<Path>() {
            private fun step(): FileVisitResult {
                if (isCancelled()) return FileVisitResult.TERMINATE
                if (files + folders + links >= cap) {
                    truncated = true
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }

            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val next = step()
                if (next == FileVisitResult.CONTINUE) folders++
                return next
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val next = step()
                if (next != FileVisitResult.CONTINUE) return next
                if (attrs.isSymbolicLink) {
                    links++
                } else {
                    files++
                    if (attrs.isRegularFile) bytes += attrs.size()
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                // Unreadable, but it is there and the delete will try it.
                val next = step()
                if (next == FileVisitResult.CONTINUE) files++
                return next
            }
        }
        for (root in roots) {
            if (truncated || isCancelled()) break
            if (!existsNoFollow(root)) continue
            try {
                Files.walkFileTree(root.toPath(), visitor)
            } catch (_: Exception) {
                // Count what could be seen.
            }
        }
        return TreeCount(files, folders, links, bytes, truncated)
    }

    /** True when [inner] is [outer] or somewhere inside it (both resolved). */
    fun isInside(inner: File, outer: File): Boolean = try {
        inner.toPath().toRealPath().startsWith(outer.toPath().toRealPath())
    } catch (_: Exception) {
        inner.absoluteFile.toPath().normalize().startsWith(outer.absoluteFile.toPath().normalize())
    }

    private fun sameFolder(a: File?, b: File): Boolean {
        if (a == null) return false
        return try {
            Files.isSameFile(a.toPath(), b.toPath())
        } catch (_: Exception) {
            a.absoluteFile == b.absoluteFile
        }
    }

    /**
     * Copies or moves [sources] into [destDir]. Each row is all or nothing: a
     * row that fails or is cancelled half-way leaves nothing behind in
     * [destDir], and a moved row loses its original only after the copy is
     * whole. A name already taken in [destDir] gets " (1)", never overwritten.
     */
    fun transfer(
        sources: List<File>,
        destDir: File,
        move: Boolean,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {},
    ): TransferReport {
        val problems = ArrayList<String>()
        var done = 0
        var cancelled = false
        for (source in sources) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            val name = source.name
            if (!existsNoFollow(source)) {
                problems.add("$name: no longer exists")
                continue
            }
            val path = source.toPath()
            val isLink = Files.isSymbolicLink(path)
            val isDir = !isLink && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
            if (isDir && isInside(destDir, source)) {
                problems.add("$name: a folder cannot be put inside itself")
                continue
            }
            if (move && sameFolder(source.parentFile, destDir)) {
                problems.add("$name: is already in this folder")
                continue
            }
            val target = File(destDir, freeName(destDir, name, isDir))
            onProgress(name)
            if (move) {
                val renamed = try {
                    Files.move(path, target.toPath())
                    true
                } catch (_: Exception) {
                    false
                }
                if (renamed) {
                    done++
                    continue
                }
                // Another file system (or a folder that cannot be renamed
                // across): copy it whole, then remove the original.
                if (existsNoFollow(target)) removeTree(target)
            }
            val error = try {
                copyTree(path, target.toPath(), isCancelled, onProgress)
                null
            } catch (e: ExportCancelledException) {
                removeTree(target)
                cancelled = true
                break
            } catch (e: Exception) {
                reason(e)
            }
            if (error != null) {
                removeTree(target)
                problems.add("$name: $error")
                continue
            }
            if (move && !removeTree(source)) {
                problems.add("$name: copied, but the original could not be removed")
            }
            done++
        }
        return TransferReport(done, problems, cancelled)
    }

    /** Deletes [file] and what is under it, never following a link. True when it is gone. */
    private fun removeTree(file: File): Boolean = try {
        val action = if (Files.isSymbolicLink(file.toPath())) {
            FileBrowserDeletePolicy.Action.DELETE_LINK_ONLY
        } else {
            FileBrowserDeletePolicy.Action.DELETE_ITEM
        }
        FileBrowserDeletePolicy.delete(file, action)
    } catch (_: Exception) {
        false
    }

    private fun copyTree(source: Path, target: Path, isCancelled: () -> Boolean, onProgress: (String) -> Unit) {
        val buffer = ByteArray(FileExportIo.BUFFER_BYTES)
        val attrs = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isDirectory) {
            copyOne(source, target, attrs, buffer, isCancelled)
            return
        }
        Files.walkFileTree(
            source,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, dirAttrs: BasicFileAttributes): FileVisitResult {
                    if (isCancelled()) throw ExportCancelledException()
                    Files.createDirectory(target.resolve(source.relativize(dir).toString()))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, fileAttrs: BasicFileAttributes): FileVisitResult {
                    if (isCancelled()) throw ExportCancelledException()
                    onProgress(source.fileName.toString() + "/" + source.relativize(file).toString())
                    copyOne(file, target.resolve(source.relativize(file).toString()), fileAttrs, buffer, isCancelled)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    throw IOException("${source.relativize(file)} could not be read")
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    keepTimeAndMode(dir, target.resolve(source.relativize(dir).toString()))
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    /** One link (as a link) or one regular file; device nodes and the like are refused. */
    private fun copyOne(source: Path, target: Path, attrs: BasicFileAttributes, buffer: ByteArray, isCancelled: () -> Boolean) {
        when {
            attrs.isSymbolicLink -> Files.createSymbolicLink(target, Files.readSymbolicLink(source))
            attrs.isRegularFile -> {
                FileInputStream(source.toFile()).use { input ->
                    FileOutputStream(target.toFile()).use { output ->
                        FileExportIo.copy(input, output, buffer, isCancelled) { }
                    }
                }
                keepTimeAndMode(source, target)
            }
            else -> throw IOException("${source.fileName} is a special file and cannot be copied")
        }
    }

    private fun keepTimeAndMode(source: Path, target: Path) {
        try {
            Files.setPosixFilePermissions(target, Files.getPosixFilePermissions(source))
        } catch (_: Exception) {
            // Not a POSIX file system (an external folder): nothing to keep.
        }
        try {
            Files.setLastModifiedTime(target, Files.getLastModifiedTime(source))
        } catch (_: Exception) {
        }
    }

    /** The facts of one row for the details dialog. */
    fun details(file: File): FileDetails {
        val path = file.toPath()
        val isLink = Files.isSymbolicLink(path)
        val linkTarget = if (isLink) {
            try {
                Files.readSymbolicLink(path).toString()
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        // Size, date and content are the target's, as the list shows them.
        val isDir = file.isDirectory
        val kind = when {
            isLink && isDir -> "Link to a folder"
            isLink && file.exists() -> "Link to a file"
            isLink -> "Broken link"
            isDir -> "Folder"
            else -> "File"
        }
        val permissions = try {
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS))
        } catch (_: Exception) {
            null
        }
        val childCount = if (isDir) {
            try {
                file.list()?.size
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        return FileDetails(
            kind = kind,
            size = if (isDir) null else file.length(),
            modifiedMs = file.lastModified(),
            permissions = permissions,
            linkTarget = linkTarget,
            childCount = childCount,
        )
    }

    private fun reason(e: Exception): String {
        val message = e.message
        return when {
            e is java.nio.file.AccessDeniedException -> "permission denied"
            e is java.nio.file.FileAlreadyExistsException -> "the name is already taken"
            e is java.nio.file.NoSuchFileException -> "it no longer exists"
            message.isNullOrBlank() -> e.javaClass.simpleName
            else -> message
        }
    }
}

/** Wording for file operations. English only, like the rest of this screen's fork UI. */
internal object FileOpsText {
    private fun plural(n: Int, one: String, many: String): String = if (n == 1) "1 $one" else "$n $many"

    fun items(n: Int): String = plural(n, "item", "items")

    /** "Delete 2 folders and 3 files?" */
    fun deleteTitle(fileCount: Int, folderCount: Int): String {
        val parts = ArrayList<String>()
        if (folderCount > 0) parts.add(plural(folderCount, "folder", "folders"))
        if (fileCount > 0) parts.add(plural(fileCount, "file", "files"))
        return if (parts.isEmpty()) "Nothing to delete" else "Delete " + parts.joinToString(" and ") + "?"
    }

    /** "This removes 120 files, 14 folders and 2 links (3.4 MB)." */
    fun deleteCount(count: TreeCount): String {
        val parts = ArrayList<String>()
        if (count.files > 0) parts.add(plural(count.files, "file", "files"))
        if (count.folders > 0) parts.add(plural(count.folders, "folder", "folders"))
        if (count.links > 0) parts.add(plural(count.links, "link", "links"))
        if (parts.isEmpty()) return "Nothing is inside."
        val list = if (parts.size == 1) parts[0] else parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        return if (count.truncated) {
            "This removes more than $list."
        } else {
            "This removes $list (${ExportText.bytes(count.bytes)})."
        }
    }

    /** "Kept: skills, mounts" for rows a delete, move or copy will not touch. */
    fun keptLine(names: List<String>): String? {
        if (names.isEmpty()) return null
        return "Not touched (a folder Minis mounts, a folder holding one, or read-only): " + names(names)
    }

    fun pasteTitle(move: Boolean, count: Int): String = (if (move) "Move " else "Copy ") + items(count)

    /** Null when everything went through; otherwise what to tell the user. */
    fun transferProblems(report: TransferReport, move: Boolean): String? {
        if (report.problems.isEmpty() && !report.cancelled) return null
        val lines = ArrayList<String>()
        val did = if (move) "Moved ${items(report.done)}." else "Copied ${items(report.done)}."
        lines.add(if (report.cancelled) "Cancelled. $did" else did)
        lines.addAll(report.problems.take(8))
        if (report.problems.size > 8) lines.add("+${report.problems.size - 8} more")
        return lines.joinToString("\n")
    }

    /** Null when every document came in; otherwise what to tell the user. */
    fun importProblems(done: Int, problems: List<String>, cancelled: Boolean): String? {
        if (problems.isEmpty() && !cancelled) return null
        val lines = ArrayList<String>()
        lines.add(if (cancelled) "Cancelled. Imported ${ExportText.files(done)}." else "Imported ${ExportText.files(done)}.")
        lines.addAll(problems.take(8))
        if (problems.size > 8) lines.add("+${problems.size - 8} more")
        return lines.joinToString("\n")
    }

    private fun names(list: List<String>): String {
        val shown = list.take(5).joinToString(", ")
        return if (list.size > 5) "$shown, +${list.size - 5} more" else shown
    }
}
