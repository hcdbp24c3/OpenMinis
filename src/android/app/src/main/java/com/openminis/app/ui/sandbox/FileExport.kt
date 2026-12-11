package com.openminis.app.ui.sandbox

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/*
 * [fork: files-download] The parts of "download from the sandbox to the phone"
 * that need no Android: which rows are selected, which files a download
 * contains and under what names, the zip writer, progress and the wording of
 * the result. Everything here runs in a plain JVM test; the Android half (SAF
 * documents, share intents) is FileExporter.kt.
 */

/** The rows ticked in the file browser, by `File.absolutePath` (the list key). */
internal object FileSelection {
    fun toggle(selected: Set<String>, key: String): Set<String> =
        if (key in selected) selected - key else selected + key

    /** Drops keys that are no longer listed (deleted, hidden, another folder). */
    fun prune(selected: Set<String>, visible: Collection<String>): Set<String> {
        if (selected.isEmpty()) return selected
        val listed = visible.toHashSet()
        val kept = LinkedHashSet<String>()
        for (key in selected) if (key in listed) kept.add(key)
        return if (kept.size == selected.size) selected else kept
    }

    fun allSelected(selected: Set<String>, visible: Collection<String>): Boolean =
        visible.isNotEmpty() && visible.all { it in selected }

    /** "Select all" when something is unticked, "select none" when all are ticked. */
    fun toggleAll(selected: Set<String>, visible: Collection<String>): Set<String> =
        if (allSelected(selected, visible)) emptySet() else LinkedHashSet(visible)

    fun title(count: Int): String = if (count <= 0) "Select items" else "$count selected"
}

/** Names that are safe as a zip entry and on the phone's shared storage. */
internal object ExportNames {
    /** Not allowed in a file name on FAT / Android shared storage / Windows. */
    private const val FORBIDDEN = "\\/:*?\"<>|"

    /** A file name on Linux is at most 255 bytes; leave room for " (12)". */
    const val MAX_NAME_BYTES = 240

    /**
     * One path segment made portable: separators, control characters and the
     * characters shared storage rejects become `_`; trailing dots and spaces
     * (dropped by FAT) are removed; an empty result, `.` and `..` become `_`,
     * so a name can never climb out of the folder it is written into.
     */
    fun safeName(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(if (ch < ' ' || ch == '\u007f' || FORBIDDEN.indexOf(ch) >= 0) '_' else ch)
        }
        var end = sb.length
        while (end > 0 && (sb[end - 1] == '.' || sb[end - 1] == ' ')) end--
        val name = sb.substring(0, end)
        return if (name.isEmpty()) "_" else name
    }

    /** `"a.tar.gz"` -> `("a.tar", ".gz")`; a leading dot is not an extension. */
    fun splitExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return name to ""
        return name.substring(0, dot) to name.substring(dot)
    }

    private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /** [base] cut (by whole code points) until it fits [maxBytes] of UTF-8. */
    fun fitBytes(base: String, maxBytes: Int): String {
        var out = base
        while (out.isNotEmpty() && utf8Length(out) > maxBytes) {
            val cut = out.offsetByCodePoints(out.length, -1)
            out = out.substring(0, cut)
        }
        return out
    }

    /**
     * [name], or `name (1).ext`, `name (2).ext` ... when [taken] already holds
     * it. Names are compared without case, because the phone's shared storage
     * and Windows are case-insensitive while the sandbox is not (`README` and
     * `readme` can sit in one Linux folder). [taken] is updated.
     */
    fun uniqueName(name: String, isDirectory: Boolean, taken: MutableSet<String>): String {
        if (taken.add(name.lowercase(Locale.ROOT))) return name
        val parts = if (isDirectory) name to "" else splitExtension(name)
        var n = 1
        while (true) {
            val suffix = " ($n)" + parts.second
            val base = fitBytes(parts.first, maxOf(1, MAX_NAME_BYTES - utf8Length(suffix)))
            val candidate = base + suffix
            if (taken.add(candidate.lowercase(Locale.ROOT))) return candidate
            n++
        }
    }

    /** The name offered for the zip: the one item's name, or `<folder>-N-items`. */
    fun zipFileName(rootNames: List<String>, folderName: String): String {
        if (rootNames.size == 1) return safeName(rootNames[0]) + ".zip"
        val folder = folderName.trim('/', ' ')
        val base = if (folder.isEmpty()) "files" else safeName(folder)
        return "$base-${rootNames.size}-items.zip"
    }
}

/** A row the user chose: its name, its host file, its Linux (PRoot) path if known. */
internal data class ExportRoot(val name: String, val file: File, val linuxPath: String?)

/** One file or folder of a download; [path] is relative, `/`-separated and safe. */
internal data class ExportEntry(
    val source: File,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedMs: Long,
)

internal enum class SkipReason { LINK, SPECIAL, UNREADABLE, TOO_DEEP }

/** Something left out of a download on purpose; [path] is as the user sees it. */
internal data class ExportSkip(val path: String, val reason: SkipReason)

internal class ExportPlan(val entries: List<ExportEntry>, val skipped: List<ExportSkip>) {
    val fileCount: Int = entries.count { !it.isDirectory }
    val totalBytes: Long = entries.sumOf { if (it.isDirectory) 0L else it.size }
}

/** Thrown out of a copy when the user cancelled; never shown as an error. */
internal class ExportCancelledException : RuntimeException("cancelled")

/** The SOURCE could not be read (as opposed to the destination not written). */
internal class SourceReadException(message: String?) : IOException(message ?: "could not be read")

/**
 * Lists what a download contains.
 *
 * - A chosen row is followed even when it is a link (the user picked it, and
 *   opening it in the browser follows it too). Links met INSIDE a folder are
 *   never followed: they can point anywhere on the phone or loop, so they are
 *   skipped and counted.
 * - Device nodes, FIFOs and sockets are skipped (opening a FIFO would block).
 * - [resolveDir] maps a Linux path to the host folder PRoot binds there, the
 *   same lookup the listing uses, so `/var/minis/workspace` downloads the
 *   session's real files rather than the empty placeholder in the rootfs.
 * - Hidden files are included: a downloaded folder is the whole folder.
 * - Folders come before their content, so a destination can create them first.
 */
internal object FileExportPlanner {
    const val MAX_DEPTH = 64

    fun plan(
        roots: List<ExportRoot>,
        resolveDir: ((String) -> File?)? = null,
        isCancelled: () -> Boolean = { false },
    ): ExportPlan {
        val entries = ArrayList<ExportEntry>()
        val skipped = ArrayList<ExportSkip>()
        val taken = HashSet<String>()
        for (root in roots) {
            if (isCancelled()) throw ExportCancelledException()
            val file = root.file
            when {
                file.isDirectory -> {
                    val name = ExportNames.uniqueName(ExportNames.safeName(root.name), true, taken)
                    val dir = resolved(resolveDir, root.linuxPath) ?: file
                    entries.add(ExportEntry(dir, name, true, 0L, dir.lastModified()))
                    walk(dir, name, root.name, root.linuxPath, 1, resolveDir, isCancelled, entries, skipped)
                }
                file.isFile -> {
                    if (file.canRead()) {
                        val name = ExportNames.uniqueName(ExportNames.safeName(root.name), false, taken)
                        entries.add(ExportEntry(file, name, false, file.length(), file.lastModified()))
                    } else {
                        skipped.add(ExportSkip(root.name, SkipReason.UNREADABLE))
                    }
                }
                Files.isSymbolicLink(file.toPath()) -> skipped.add(ExportSkip(root.name, SkipReason.LINK))
                Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) ->
                    skipped.add(ExportSkip(root.name, SkipReason.SPECIAL))
                else -> skipped.add(ExportSkip(root.name, SkipReason.UNREADABLE))
            }
        }
        return ExportPlan(entries, skipped)
    }

    private fun resolved(resolveDir: ((String) -> File?)?, linuxPath: String?): File? {
        if (resolveDir == null || linuxPath == null) return null
        val dir = try {
            resolveDir(linuxPath)
        } catch (_: Exception) {
            null
        }
        return if (dir != null && dir.isDirectory) dir else null
    }

    private fun walk(
        dir: File,
        prefix: String,
        shownPrefix: String,
        linuxPath: String?,
        depth: Int,
        resolveDir: ((String) -> File?)?,
        isCancelled: () -> Boolean,
        entries: MutableList<ExportEntry>,
        skipped: MutableList<ExportSkip>,
    ) {
        if (depth > MAX_DEPTH) {
            skipped.add(ExportSkip(shownPrefix, SkipReason.TOO_DEEP))
            return
        }
        val children = dir.listFiles()
        if (children == null) {
            skipped.add(ExportSkip(shownPrefix, SkipReason.UNREADABLE))
            return
        }
        children.sortBy { it.name }
        val taken = HashSet<String>()
        for (child in children) {
            if (isCancelled()) throw ExportCancelledException()
            val shown = "$shownPrefix/${child.name}"
            val attrs = try {
                Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                skipped.add(ExportSkip(shown, SkipReason.UNREADABLE))
                continue
            }
            when {
                attrs.isSymbolicLink -> skipped.add(ExportSkip(shown, SkipReason.LINK))
                attrs.isDirectory -> {
                    val name = ExportNames.uniqueName(ExportNames.safeName(child.name), true, taken)
                    val childLinux = linuxPath?.let { "${it.trimEnd('/')}/${child.name}" }
                    val real = resolved(resolveDir, childLinux) ?: child
                    val path = "$prefix/$name"
                    entries.add(ExportEntry(real, path, true, 0L, attrs.lastModifiedTime().toMillis()))
                    walk(real, path, shown, childLinux, depth + 1, resolveDir, isCancelled, entries, skipped)
                }
                attrs.isRegularFile -> {
                    val name = ExportNames.uniqueName(ExportNames.safeName(child.name), false, taken)
                    entries.add(
                        ExportEntry(child, "$prefix/$name", false, attrs.size(), attrs.lastModifiedTime().toMillis()),
                    )
                }
                else -> skipped.add(ExportSkip(shown, SkipReason.SPECIAL))
            }
        }
    }
}

internal data class ExportProgress(
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
) {
    /** 0..1 by bytes; by file count when the files are all empty. */
    fun fraction(): Float {
        val f = when {
            bytesTotal > 0L -> bytesDone.toDouble() / bytesTotal.toDouble()
            filesTotal > 0 -> filesDone.toDouble() / filesTotal.toDouble()
            else -> 0.0
        }
        return f.coerceIn(0.0, 1.0).toFloat()
    }
}

/** A file that did not make it; [path] is its path inside the download. */
internal data class ExportFailure(val path: String, val message: String)

/** Stream copy and the zip writer: plain java.io, shared by every destination. */
internal object FileExportIo {
    const val BUFFER_BYTES = 64 * 1024

    /**
     * Copies [input] to [output] through [buffer], never the whole file in
     * memory. A failed read throws [SourceReadException]; a failed write
     * propagates as it is; a cancel throws [ExportCancelledException].
     */
    fun copy(
        input: InputStream,
        output: OutputStream,
        buffer: ByteArray,
        isCancelled: () -> Boolean,
        onBytes: (Int) -> Unit,
    ): Long {
        var total = 0L
        while (true) {
            if (isCancelled()) throw ExportCancelledException()
            val n = try {
                input.read(buffer)
            } catch (e: IOException) {
                throw SourceReadException(e.message)
            }
            if (n < 0) break
            if (n == 0) continue
            output.write(buffer, 0, n)
            total += n
            onBytes(n)
        }
        return total
    }

    class ZipOutcome(val filesWritten: Int, val bytesWritten: Long, val failures: List<ExportFailure>)

    /**
     * Writes [plan] as one zip onto [out] (not closed here). A source that
     * cannot be opened is left out and reported; one that fails half-way stays
     * in the zip truncated and is reported as incomplete. A destination error
     * or a cancel throws, and the caller removes the unfinished zip.
     */
    fun writeZip(
        out: OutputStream,
        plan: ExportPlan,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress, String) -> Unit,
        open: (File) -> InputStream = { FileInputStream(it) },
    ): ZipOutcome {
        val zip = ZipOutputStream(BufferedOutputStream(out, BUFFER_BYTES))
        zip.setLevel(Deflater.BEST_SPEED)
        val buffer = ByteArray(BUFFER_BYTES)
        val failures = ArrayList<ExportFailure>()
        val filesTotal = plan.fileCount
        val bytesTotal = plan.totalBytes
        var filesDone = 0
        var filesWritten = 0
        var bytesDone = 0L
        var bytesWritten = 0L
        for (entry in plan.entries) {
            if (isCancelled()) throw ExportCancelledException()
            if (entry.isDirectory) {
                val dirEntry = ZipEntry(entry.path + "/")
                if (entry.modifiedMs > 0L) dirEntry.time = entry.modifiedMs
                zip.putNextEntry(dirEntry)
                zip.closeEntry()
                continue
            }
            onProgress(ExportProgress(filesDone, filesTotal, bytesDone, bytesTotal), entry.path)
            val input: InputStream? = try {
                open(entry.source)
            } catch (e: Exception) {
                failures.add(ExportFailure(entry.path, e.message ?: "could not be opened"))
                null
            }
            var copied = 0L
            if (input != null) {
                try {
                    val fileEntry = ZipEntry(entry.path)
                    if (entry.modifiedMs > 0L) fileEntry.time = entry.modifiedMs
                    zip.putNextEntry(fileEntry)
                    var readFailure: String? = null
                    try {
                        FileExportIo.copy(input, zip, buffer, isCancelled) { n ->
                            copied += n
                            onProgress(
                                ExportProgress(filesDone, filesTotal, bytesDone + copied, bytesTotal),
                                entry.path,
                            )
                        }
                    } catch (e: SourceReadException) {
                        readFailure = e.message ?: "could not be read"
                    }
                    zip.closeEntry()
                    if (readFailure == null) {
                        filesWritten++
                        bytesWritten += copied
                    } else {
                        failures.add(ExportFailure(entry.path, "incomplete in the zip: $readFailure"))
                    }
                } finally {
                    try {
                        input.close()
                    } catch (_: IOException) {
                    }
                }
            }
            filesDone++
            bytesDone += maxOf(entry.size, copied)
        }
        zip.finish()
        zip.flush()
        onProgress(ExportProgress(filesDone, filesTotal, maxOf(bytesDone, bytesTotal), bytesTotal), "")
        return ZipOutcome(filesWritten, bytesWritten, failures)
    }
}

/** [DOWNLOADS]: every file on its own, straight into the phone's Downloads. */
internal enum class ExportKind { FILE, ZIP, FOLDER, SHARE_ZIP, DOWNLOADS }

/** [fork: files-m16] The ways a download can be saved; the dialog remembers the last one. */
internal enum class DownloadMode {
    DOWNLOADS, ZIP, FOLDER, SAVE_AS;

    companion object {
        /** The stored name back to a mode; null for nothing or something unknown. */
        fun parse(stored: String?): DownloadMode? = entries.firstOrNull { it.name == stored }
    }
}

/**
 * [fork: files-m16] Where "Save to Downloads" puts a file. A selected file
 * goes directly into Downloads; a file inside a selected folder keeps its
 * place under that folder, so `src/a/b.kt` becomes `Download/src/a/b.kt`.
 * Flattening a folder into Downloads would mix unrelated files and rename the
 * ones that share a name.
 */
internal object DownloadsPaths {
    /** `Environment.DIRECTORY_DOWNLOADS`, spelled out so this stays plain JVM. */
    const val DOWNLOADS_DIR = "Download"

    /** MediaStore RELATIVE_PATH for a plan entry [entryPath] (`/`-separated, safe). */
    fun relativePath(entryPath: String): String {
        val parent = entryPath.substringBeforeLast('/', "").trim('/')
        return if (parent.isEmpty()) "$DOWNLOADS_DIR/" else "$DOWNLOADS_DIR/$parent/"
    }

    fun displayName(entryPath: String): String = entryPath.substringAfterLast('/')
}

/**
 * How a download ended. [fatal] is the reason it stopped early (destination
 * not writable, storage full); [leftover] is true when an unfinished file
 * could not be removed from the destination and the user has to delete it.
 */
internal data class ExportResult(
    val kind: ExportKind,
    val filesSaved: Int = 0,
    val bytesSaved: Long = 0L,
    val failures: List<ExportFailure> = emptyList(),
    val skipped: List<ExportSkip> = emptyList(),
    val cancelled: Boolean = false,
    val fatal: String? = null,
    val leftover: Boolean = false,
) {
    /** Finished, nothing failed, nothing left out. */
    val clean: Boolean
        get() = !cancelled && fatal == null && failures.isEmpty() && skipped.isEmpty()
}

/** Wording for progress and results. English only, like the rest of this screen's fork UI. */
internal object ExportText {
    fun bytes(n: Long): String {
        if (n < 1024L) return "${maxOf(n, 0L)} B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = n.toDouble() / 1024.0
        var unit = 0
        while (value >= 1024.0 && unit < units.size - 1) {
            value /= 1024.0
            unit++
        }
        return String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    fun files(n: Int): String = if (n == 1) "1 file" else "$n files"

    fun progressLine(p: ExportProgress): String =
        "${p.filesDone} of ${files(p.filesTotal)} · ${bytes(minOf(p.bytesDone, maxOf(p.bytesTotal, 0L)))} of ${bytes(p.bytesTotal)}"

    fun title(r: ExportResult): String = when {
        r.cancelled -> "Cancelled"
        r.fatal != null -> if (fileByFile(r.kind) && r.filesSaved > 0) "Stopped early" else "Not saved"
        r.failures.isNotEmpty() || r.skipped.isNotEmpty() -> "Saved with exceptions"
        else -> "Saved"
    }

    /** Kinds that write one document per file, so a stop leaves the finished ones in place. */
    private fun fileByFile(kind: ExportKind): Boolean = kind == ExportKind.FOLDER || kind == ExportKind.DOWNLOADS

    fun summary(r: ExportResult): String {
        val lines = ArrayList<String>()
        val what = when (r.kind) {
            ExportKind.FILE -> "the file"
            ExportKind.ZIP, ExportKind.SHARE_ZIP -> "the zip"
            ExportKind.FOLDER -> "the folder"
            ExportKind.DOWNLOADS -> "Downloads"
        }
        val place = if (r.kind == ExportKind.DOWNLOADS) "in Downloads" else "in the folder"
        val stoppedEarly = r.cancelled || r.fatal != null
        if (stoppedEarly && !fileByFile(r.kind)) {
            lines.add(if (r.cancelled) "Nothing was saved." else "Could not write $what: ${r.fatal}")
            lines.add(
                if (r.leftover) "An unfinished file may be left at the destination. Delete it by hand."
                else "The unfinished file was removed.",
            )
        } else if (stoppedEarly) {
            lines.add(
                if (r.cancelled) "Stopped after ${files(r.filesSaved)} (${bytes(r.bytesSaved)})."
                else "Stopped after ${files(r.filesSaved)} (${bytes(r.bytesSaved)}): ${r.fatal}",
            )
            lines.add(
                if (r.leftover) "The files already copied stay $place. The one in progress may be left unfinished: delete it by hand."
                else "The files already copied stay $place. The one in progress was removed.",
            )
        } else {
            val where = when (r.kind) {
                ExportKind.FILE -> ""
                ExportKind.ZIP -> " into the zip"
                ExportKind.SHARE_ZIP -> " into a zip to share"
                ExportKind.FOLDER -> " to the folder"
                ExportKind.DOWNLOADS -> " to Downloads"
            }
            lines.add("Saved ${files(r.filesSaved)} (${bytes(r.bytesSaved)})$where.")
        }
        if (r.failures.isNotEmpty()) lines.add("${files(r.failures.size)} failed.")
        skipLine(r.skipped)?.let { lines.add(it) }
        return lines.joinToString("\n")
    }

    /** "Left out: 2 links, 1 special file." or null when nothing was skipped. */
    fun skipLine(skipped: List<ExportSkip>): String? {
        if (skipped.isEmpty()) return null
        val parts = ArrayList<String>()
        fun count(reason: SkipReason, one: String, many: String) {
            val n = skipped.count { it.reason == reason }
            if (n > 0) parts.add(if (n == 1) "1 $one" else "$n $many")
        }
        count(SkipReason.LINK, "link", "links")
        count(SkipReason.SPECIAL, "special file", "special files")
        count(SkipReason.UNREADABLE, "unreadable item", "unreadable items")
        count(SkipReason.TOO_DEEP, "folder nested too deep", "folders nested too deep")
        return "Left out: " + parts.joinToString(", ") + "."
    }

    /** The first [max] failures as lines, then "+N more". */
    fun failureLines(failures: List<ExportFailure>, max: Int): List<String> {
        val lines = failures.take(max).map { "${it.path}: ${it.message}" }
        return if (failures.size > max) lines + "+${failures.size - max} more" else lines
    }

    /** What the bulk delete could not do, or null when it did everything. */
    fun deleteProblems(protectedNames: List<String>, failedNames: List<String>): String? {
        val lines = ArrayList<String>()
        if (protectedNames.isNotEmpty()) {
            lines.add("Kept (mount point or read-only folder): " + names(protectedNames))
        }
        if (failedNames.isNotEmpty()) lines.add("Could not delete: " + names(failedNames))
        return if (lines.isEmpty()) null else lines.joinToString("\n")
    }

    private fun names(list: List<String>): String {
        val shown = list.take(5).joinToString(", ")
        return if (list.size > 5) "$shown, +${list.size - 5} more" else shown
    }
}

/** How a selection is handed to the share sheet. */
internal enum class ShareRoute {
    NONE, SINGLE, MULTIPLE, ZIP;

    companion object {
        /** More files than this go as one zip: a long URI list can overflow the intent. */
        const val MAX_DIRECT_FILES = 50

        fun of(fileCount: Int, folderCount: Int): ShareRoute = when {
            fileCount + folderCount <= 0 -> NONE
            folderCount > 0 -> ZIP
            fileCount == 1 -> SINGLE
            fileCount <= MAX_DIRECT_FILES -> MULTIPLE
            else -> ZIP
        }
    }
}
