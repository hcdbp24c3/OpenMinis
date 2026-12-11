package com.openminis.app.ui.sandbox

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.Locale

/*
 * [fork: files-m16] Search in the file browser, the part that needs no
 * Android: how a typed query matches a file name, and the walk that looks for
 * matches below the folder shown. Runs in a plain JVM test.
 */

/** How a typed query matches a file name. */
internal object FileSearchMatch {

    /**
     * [text] for comparing: lower case, accents removed ("Tiếng Việt" ->
     * "tieng viet"), so a query typed without accents finds accented names
     * and the other way round. `đ` has no decomposition and is mapped by hand.
     */
    fun fold(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val sb = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            when {
                Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                ch == 'đ' || ch == 'Đ' -> sb.append('d')
                else -> sb.append(ch)
            }
        }
        return sb.toString().lowercase(Locale.ROOT)
    }

    /** A compiled query. */
    class Matcher internal constructor(
        private val glob: String?,
        private val terms: List<String>,
    ) {
        fun matches(name: String): Boolean {
            val folded = fold(name)
            if (glob != null) return globMatches(glob, folded)
            for (term in terms) if (!folded.contains(term)) return false
            return true
        }
    }

    /**
     * Null for a blank query. A query with `*` or `?` is a glob over the whole
     * name (`*.kt`, `test_??.py`); otherwise every space-separated word has to
     * appear somewhere in the name, in any order.
     */
    fun compile(query: String): Matcher? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        val folded = fold(trimmed)
        if (folded.indexOf('*') >= 0 || folded.indexOf('?') >= 0) return Matcher(folded, emptyList())
        val terms = folded.split(' ', '\t').filter { it.isNotEmpty() }
        if (terms.isEmpty()) return null
        return Matcher(null, terms)
    }

    /** `*` any run (also empty), `?` one character; no regex, no backtracking blow-up. */
    internal fun globMatches(pattern: String, text: String): Boolean {
        var p = 0
        var t = 0
        var star = -1
        var mark = 0
        while (t < text.length) {
            if (p < pattern.length && (pattern[p] == '?' || pattern[p] == text[t])) {
                p++
                t++
            } else if (p < pattern.length && pattern[p] == '*') {
                star = p
                mark = t
                p++
            } else if (star >= 0) {
                p = star + 1
                mark++
                t = mark
            } else {
                return false
            }
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }
}

/** A match below the folder shown; [relDir] is its folder relative to that one ("" = in it). */
internal data class SearchFound(val file: File, val relDir: String)

internal data class SearchLimits(
    /** Matches collected before the walk stops. */
    val maxResults: Int = 500,
    /** Folder levels below the folder shown. */
    val maxDepth: Int = 16,
    /** Folders opened before the walk stops. */
    val maxFolders: Int = 20_000,
)

/** Why a search stopped early, when it did. */
internal enum class SearchStop { NONE, TOO_MANY_RESULTS, TOO_MANY_FOLDERS, CANCELLED }

internal class SearchOutcome(val stop: SearchStop, val foldersVisited: Int, val found: Int)

/**
 * Looks for names matching a query in the subfolders of a folder, nearest
 * folders first (breadth first), so shallow matches show up before deep ones.
 *
 * - Links are reported as matches but never entered: they can point anywhere
 *   on the phone or loop.
 * - Device nodes, FIFOs and sockets are ignored, and folders the sandbox binds
 *   a pseudo file system over (`/proc`, `/sys`, `/dev`) are not entered.
 * - [resolveDir] maps a Linux path to the host folder PRoot binds there, the
 *   lookup the listing itself uses, so a search from `/var/minis` looks into
 *   the session's real `workspace`, not the empty placeholder in the rootfs.
 * - With [showHidden] off, dot files are not reported and dot folders are not
 *   entered, like the listing.
 */
internal object FileSearchWalker {

    private val PSEUDO_FS = setOf("/proc", "/sys", "/dev")

    private class Pending(val dir: File, val relDir: String, val linuxPath: String?, val depth: Int)

    /**
     * Walks below [root]. [includeRoot] false skips the matches directly in
     * [root] (the caller already has that listing) but still enters its folders.
     */
    fun walk(
        root: File,
        rootLinuxPath: String?,
        matcher: FileSearchMatch.Matcher,
        showHidden: Boolean,
        includeRoot: Boolean,
        resolveDir: ((String) -> File?)? = null,
        limits: SearchLimits = SearchLimits(),
        isCancelled: () -> Boolean = { false },
        onFound: (SearchFound) -> Unit,
    ): SearchOutcome {
        val queue = ArrayDeque<Pending>()
        queue.add(Pending(root, "", rootLinuxPath, 0))
        var folders = 0
        var found = 0
        while (true) {
            val next = queue.poll() ?: break
            if (isCancelled()) return SearchOutcome(SearchStop.CANCELLED, folders, found)
            if (folders >= limits.maxFolders) return SearchOutcome(SearchStop.TOO_MANY_FOLDERS, folders, found)
            folders++
            val children = try {
                next.dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: continue
            children.sortWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
            val report = includeRoot || next.depth > 0
            for (child in children) {
                if (isCancelled()) return SearchOutcome(SearchStop.CANCELLED, folders, found)
                val name = child.name
                if (!showHidden && name.startsWith(".")) continue
                val attrs = try {
                    Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    continue
                }
                val isLink = attrs.isSymbolicLink
                val isDir = attrs.isDirectory
                if (!isLink && !isDir && !attrs.isRegularFile) continue
                if (report && matcher.matches(name)) {
                    onFound(SearchFound(child, next.relDir))
                    found++
                    if (found >= limits.maxResults) return SearchOutcome(SearchStop.TOO_MANY_RESULTS, folders, found)
                }
                if (isDir && !isLink && next.depth < limits.maxDepth) {
                    val childLinux = next.linuxPath?.let { join(it, name) }
                    if (childLinux != null && childLinux in PSEUDO_FS) continue
                    val real = resolved(resolveDir, childLinux) ?: child
                    queue.add(Pending(real, if (next.relDir.isEmpty()) name else "${next.relDir}/$name", childLinux, next.depth + 1))
                }
            }
        }
        return SearchOutcome(SearchStop.NONE, folders, found)
    }

    private fun join(dir: String, name: String): String = "${dir.trimEnd('/')}/$name"

    private fun resolved(resolveDir: ((String) -> File?)?, linuxPath: String?): File? {
        if (resolveDir == null || linuxPath == null) return null
        val dir = try {
            resolveDir(linuxPath)
        } catch (_: Exception) {
            null
        }
        return if (dir != null && dir.isDirectory) dir else null
    }
}

/** Wording of the line under the search field. */
internal object SearchText {
    fun status(count: Int, searching: Boolean, stop: SearchStop, subfolders: Boolean): String {
        val results = if (count == 1) "1 result" else "$count results"
        return when {
            searching -> "$results · searching subfolders"
            stop == SearchStop.TOO_MANY_RESULTS -> "First $count results. Type more to narrow it down."
            stop == SearchStop.TOO_MANY_FOLDERS -> "$results · stopped: too many folders to look through"
            !subfolders -> "$results in this folder"
            else -> results
        }
    }

    /** "in src/main" for a match in a subfolder, "" for one in the folder shown. */
    fun location(relDir: String): String = if (relDir.isEmpty()) "" else "in $relDir"
}
