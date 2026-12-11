package com.openminis.app.plugins

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * [T-coding-m14-plugins] Getting a plugin's files onto disk safely.
 *
 * Unpacking only ever WRITES files: nothing from an archive is run, no
 * install script is looked for, and archive symlinks never become links
 * (java.util.zip hands a link entry over as a small plain file holding the
 * target text, which is what gets written). Every entry name is checked
 * before a byte is written, sizes are counted as they are read (a zip's
 * declared sizes are not trusted), and a local folder is copied without
 * following links.
 *
 * Pure JVM: no Android types.
 */
object PluginArchive {
    const val MAX_ARCHIVE_BYTES = 40L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 60L * 1024 * 1024
    const val MAX_FILE_BYTES = 8L * 1024 * 1024
    const val MAX_FILES = 3000
    const val MAX_ENTRIES = 20_000
    const val MAX_DEPTH = 16
    const val MAX_SEGMENT_CHARS = 120
    const val MAX_PATH_CHARS = 400

    /** Folders that never carry plugin content and can hold most of a repository's files. */
    val SKIPPED_DIRS: Set<String> = setOf(".git", ".hg", ".svn", "node_modules", "__MACOSX", ".gradle", ".idea")

    class Summary(val files: Int, val bytes: Long, val skipped: Int)

    /**
     * Why an archive entry or folder path may not be written, or null when it
     * may. [name] uses `/`; a trailing `/` (a folder entry) is allowed.
     */
    fun entryPathError(name: String?): String? {
        if (name == null || name.isEmpty()) return "empty path"
        if (name.length > MAX_PATH_CHARS) return "path too long"
        if (name.indexOf('\u0000') >= 0) return "path contains a NUL character"
        if (name.indexOf('\\') >= 0) return "path contains a backslash"
        if (name.startsWith("/")) return "absolute path"
        if (name.length >= 2 && name[1] == ':') return "drive-letter path"
        if (name.startsWith("~")) return "home-relative path"
        val parts = name.trimEnd('/').split('/')
        if (parts.size > MAX_DEPTH) return "path too deep"
        for (part in parts) {
            if (part.isEmpty()) return "empty path segment"
            if (part == "." || part == "..") return "path leaves the plugin folder"
            if (part.length > MAX_SEGMENT_CHARS) return "path segment too long"
            for (ch in part) {
                if (ch < ' ' || ch == '\u007f') return "path contains a control character"
            }
        }
        return null
    }

    /** True when [name] sits in a folder that is never unpacked (`.git/…`, `node_modules/…`). */
    fun isSkipped(name: String): Boolean {
        for (part in name.split('/')) {
            if (part in SKIPPED_DIRS) return true
        }
        return false
    }

    /** [dest]/[relative], only when it really stays inside [dest]. */
    fun resolveInside(dest: File, relative: String): File {
        val error = entryPathError(relative)
        if (error != null) throw PluginException("Refused \"${shown(relative)}\": $error.")
        val root = dest.canonicalFile
        val target = File(root, relative).canonicalFile
        val rootPath = root.path
        if (target.path != rootPath && !target.path.startsWith(rootPath + File.separator)) {
            throw PluginException("Refused \"${shown(relative)}\": path leaves the plugin folder.")
        }
        return target
    }

    private fun shown(path: String): String = PluginRules.cleanLine(path, 80)

    /**
     * Unpack a zip from [input] into the empty folder [dest]. Throws
     * [PluginException] on an unsafe entry or a limit; the caller deletes
     * [dest] then.
     */
    fun extractZip(input: InputStream, dest: File): Summary {
        if (!dest.isDirectory && !dest.mkdirs()) throw PluginException("Could not create a folder to unpack into.")
        var entries = 0
        var files = 0
        var skipped = 0
        var total = 0L
        val buffer = ByteArray(16 * 1024)
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                if (entries > MAX_ENTRIES) throw PluginException("The archive has more than $MAX_ENTRIES entries.")
                val name = entry.name
                val error = entryPathError(name)
                if (error != null) throw PluginException("Refused the archive: entry \"${shown(name ?: "")}\" has an unsafe path ($error).")
                if (isSkipped(name)) {
                    skipped++
                    zip.closeEntry()
                    continue
                }
                val target = resolveInside(dest, name.trimEnd('/'))
                if (entry.isDirectory) {
                    target.mkdirs()
                    zip.closeEntry()
                    continue
                }
                files++
                if (files > MAX_FILES) throw PluginException("The archive has more than $MAX_FILES files.")
                val parent = target.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                    throw PluginException("Could not create a folder while unpacking.")
                }
                if (target.exists()) throw PluginException("Refused the archive: \"${shown(name)}\" appears twice.")
                var size = 0L
                FileOutputStream(target).use { out ->
                    while (true) {
                        val n = zip.read(buffer)
                        if (n <= 0) break
                        size += n
                        total += n
                        if (size > MAX_FILE_BYTES) throw PluginException("\"${shown(name)}\" is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB.")
                        if (total > MAX_TOTAL_BYTES) throw PluginException("The archive unpacks to more than ${MAX_TOTAL_BYTES / (1024 * 1024)} MB.")
                        out.write(buffer, 0, n)
                    }
                }
                zip.closeEntry()
            }
        }
        if (files == 0) throw PluginException("The archive is empty or is not a zip file.")
        return Summary(files, total, skipped)
    }

    private fun isSymlink(file: File): Boolean = try {
        Files.isSymbolicLink(file.toPath())
    } catch (_: Exception) {
        true
    }

    /**
     * Copy the folder [source] into the empty folder [dest]. A symbolic link
     * anywhere inside is refused rather than followed.
     */
    fun copyFolder(source: File, dest: File): Summary {
        if (isSymlink(source) || !source.isDirectory) throw PluginException("That is not a folder.")
        if (!dest.isDirectory && !dest.mkdirs()) throw PluginException("Could not create a folder to copy into.")
        val counter = LongArray(3) // files, bytes, skipped
        copyInto(source, dest, "", 0, counter)
        if (counter[0] == 0L) throw PluginException("The folder is empty.")
        return Summary(counter[0].toInt(), counter[1], counter[2].toInt())
    }

    private fun copyInto(dir: File, destRoot: File, prefix: String, depth: Int, counter: LongArray) {
        if (depth > MAX_DEPTH) throw PluginException("The folder is nested more than $MAX_DEPTH levels deep.")
        val children = dir.listFiles() ?: return
        children.sortBy { it.name }
        for (child in children) {
            val rel = if (prefix.isEmpty()) child.name else prefix + "/" + child.name
            if (child.name in SKIPPED_DIRS) {
                counter[2]++
                continue
            }
            if (isSymlink(child)) throw PluginException("Refused the folder: \"${shown(rel)}\" is a symbolic link.")
            val error = entryPathError(rel)
            if (error != null) throw PluginException("Refused the folder: \"${shown(rel)}\" has an unsafe name ($error).")
            if (child.isDirectory) {
                copyInto(child, destRoot, rel, depth + 1, counter)
            } else if (child.isFile) {
                counter[0]++
                if (counter[0] > MAX_FILES) throw PluginException("The folder has more than $MAX_FILES files.")
                val size = child.length()
                if (size > MAX_FILE_BYTES) throw PluginException("\"${shown(rel)}\" is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB.")
                counter[1] += size
                if (counter[1] > MAX_TOTAL_BYTES) throw PluginException("The folder holds more than ${MAX_TOTAL_BYTES / (1024 * 1024)} MB.")
                val target = resolveInside(destRoot, rel)
                val parent = target.parentFile
                if (parent != null && !parent.isDirectory) parent.mkdirs()
                child.inputStream().use { input -> FileOutputStream(target).use { out -> input.copyTo(out) } }
            }
        }
    }

    /** True when [dir] holds something a plugin can be made of. */
    fun looksLikePlugin(dir: File): Boolean =
        File(dir, "plugin.json").isFile ||
            File(dir, ".claude-plugin/plugin.json").isFile ||
            File(dir, "SKILL.md").isFile ||
            File(dir, "skills").isDirectory ||
            File(dir, "commands").isDirectory ||
            File(dir, "agents").isDirectory ||
            File(dir, ".mcp.json").isFile

    /**
     * The folder inside [unpacked] where the plugin starts: [subdir] when
     * given, else [unpacked] itself or the single wrapper folder archives of
     * a repository put around everything (`repo-main/`), up to two levels.
     */
    fun locateRoot(unpacked: File, subdir: String): File {
        var base = unpacked
        val wanted = subdir.trim('/')
        if (wanted.isNotEmpty()) {
            val error = entryPathError(wanted)
            if (error != null) throw PluginException("The sub-folder \"${shown(subdir)}\" is not usable ($error).")
        }
        // The repository wrapper is skipped first, so a sub-folder is relative to the repository.
        for (i in 0 until 2) {
            if (wanted.isEmpty() && looksLikePlugin(base)) break
            if (wanted.isNotEmpty() && File(base, wanted).isDirectory) break
            val children = base.listFiles()?.filter { !it.name.startsWith(".") || it.name == ".claude-plugin" } ?: break
            if (children.size == 1 && children[0].isDirectory && !isSymlink(children[0])) base = children[0] else break
        }
        if (wanted.isEmpty()) return base
        val target = resolveInside(base, wanted)
        if (!target.isDirectory) throw PluginException("The sub-folder \"${shown(subdir)}\" does not exist in that source.")
        return target
    }

    /** Relative paths (with `/`) of every regular file under [dir], sorted. Links are left out. */
    fun listFiles(dir: File): List<String> {
        val out = ArrayList<String>()
        collect(dir, "", 0, out)
        out.sort()
        return out
    }

    private fun collect(dir: File, prefix: String, depth: Int, out: MutableList<String>) {
        if (depth > MAX_DEPTH) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (isSymlink(child)) continue
            val rel = if (prefix.isEmpty()) child.name else prefix + "/" + child.name
            if (child.isDirectory) collect(child, rel, depth + 1, out) else if (child.isFile) out.add(rel)
        }
    }

    /** SHA-256 over every file's path and bytes, in path order. Same content, same hash. */
    fun contentHash(dir: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        for (rel in listFiles(dir)) {
            digest.update(rel.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            File(dir, rel).inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    digest.update(buffer, 0, n)
                }
            }
            digest.update(0.toByte())
        }
        return hex(digest.digest())
    }

    /** [T-coding-m15-plugins] SHA-256 of a file's bytes, in hex. */
    fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    fun sha256(text: String): String = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0f])
        }
        return sb.toString()
    }

    /** Read a small text file; null when it is missing, too big, a link or not text. */
    fun readText(file: File, maxBytes: Long): String? {
        return try {
            if (isSymlink(file) || !file.isFile) return null
            if (file.length() > maxBytes) return null
            val text = file.readText(Charsets.UTF_8)
            if (text.indexOf('\u0000') >= 0) null else text
        } catch (_: Exception) {
            null
        }
    }
}
