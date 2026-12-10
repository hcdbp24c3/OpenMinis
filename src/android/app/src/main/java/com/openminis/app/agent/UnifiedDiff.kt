package com.openminis.app.agent

/**
 * [T-coding-m10-diff] Reads the text `git diff` prints (a unified patch) into
 * files, hunks and numbered lines, so the "Review changes" and Git screens can
 * draw a real diff instead of dumping the text.
 *
 * Pure Kotlin: no Android types, no I/O. It never throws on odd input: a patch
 * cut at the byte cap, a binary file, a mode-only change or text that is not a
 * patch at all simply yields fewer (or zero) files.
 */
object UnifiedDiff {
    enum class Status { ADDED, MODIFIED, DELETED, RENAMED, COPIED }

    enum class Kind { CONTEXT, ADD, REMOVE, HUNK, NOTE }

    /** [oldNo] / [newNo] are 1-based line numbers, 0 when the side has no such line. */
    data class Line(val kind: Kind, val text: String, val oldNo: Int, val newNo: Int)

    data class Hunk(
        val header: String,
        val oldStart: Int,
        val oldCount: Int,
        val newStart: Int,
        val newCount: Int,
        val lines: List<Line>,
    )

    data class FileDiff(
        val path: String,
        /** The previous path of a renamed or copied file, else null. */
        val oldPath: String?,
        val status: Status,
        val binary: Boolean,
        val oldMode: String?,
        val newMode: String?,
        val hunks: List<Hunk>,
        val added: Int,
        val removed: Int,
        /** The patch was cut inside this file: what is here is only its beginning. */
        val incomplete: Boolean,
    ) {
        /** Everything to draw for this file, top to bottom: notes, hunk headers, lines. */
        val rows: List<Line> by lazy { buildRows(this) }

        /** The largest line number shown, for sizing the gutter. */
        val maxLineNo: Int by lazy {
            var m = 0
            for (h in hunks) {
                val a = h.oldStart + h.oldCount - 1
                val b = h.newStart + h.newCount - 1
                if (a > m) m = a
                if (b > m) m = b
            }
            m
        }

        /** The widest row in monospace cells, capped at [MAX_COLUMNS]. */
        val maxColumns: Int by lazy {
            var m = 0
            for (r in rows) {
                val c = displayColumns(r.text)
                if (c > m) m = c
            }
            m
        }
    }

    data class Parsed(val files: List<FileDiff>, val truncated: Boolean) {
        val added: Int get() = files.sumOf { it.added }
        val removed: Int get() = files.sumOf { it.removed }

        fun file(path: String): FileDiff? = files.firstOrNull { it.path == path }
    }

    /** Rows wider than this are measured as this wide; the wrap toggle shows the rest. */
    const val MAX_COLUMNS = 400

    /** A file with more rows than this starts collapsed. */
    const val AUTO_COLLAPSE_ROWS = 300

    private const val DIFF_HEAD = "diff --git "

    /** "@@ -3,7 +3,9 @@ tail" → [oldStart, oldCount, newStart, newCount], or null. A missing count is 1. */
    fun parseHunkHeader(line: String): IntArray? {
        if (!line.startsWith("@@ -")) return null
        val end = line.indexOf(" @@", 3)
        if (end < 0) return null
        val parts = line.substring(3, end).trim().split(' ')
        if (parts.size != 2 || !parts[0].startsWith("-") || !parts[1].startsWith("+")) return null
        val old = range(parts[0].substring(1)) ?: return null
        val new = range(parts[1].substring(1)) ?: return null
        return intArrayOf(old[0], old[1], new[0], new[1])
    }

    private fun range(s: String): IntArray? {
        val comma = s.indexOf(',')
        val start = (if (comma < 0) s else s.substring(0, comma)).toIntOrNull() ?: return null
        val count = if (comma < 0) 1 else (s.substring(comma + 1).toIntOrNull() ?: return null)
        if (start < 0 || count < 0) return null
        return intArrayOf(start, count)
    }

    /** Width of [text] in monospace cells: a tab is 4, wide (CJK…) characters are 2. */
    fun displayColumns(text: String): Int {
        var n = 0
        for (c in text) {
            n += when {
                c == '\t' -> 4
                c.code >= 0x1100 -> 2
                else -> 1
            }
            if (n >= MAX_COLUMNS) return MAX_COLUMNS
        }
        return n
    }

    /** One letter for a status badge. */
    fun badge(file: FileDiff): String = when {
        file.binary && file.status == Status.MODIFIED -> "B"
        file.status == Status.ADDED -> "A"
        file.status == Status.DELETED -> "D"
        file.status == Status.RENAMED -> "R"
        file.status == Status.COPIED -> "C"
        else -> "M"
    }

    /** The word behind [badge], for accessibility and notes. */
    fun statusWord(file: FileDiff): String = when (file.status) {
        Status.ADDED -> "added"
        Status.DELETED -> "deleted"
        Status.RENAMED -> "renamed"
        Status.COPIED -> "copied"
        Status.MODIFIED -> if (file.binary) "binary" else "modified"
    }

    /** "a/x" or "b/x" (or git's other one-letter prefixes) → "x"; quotes and the tab after a spaced name removed. */
    private fun stripSide(raw: String): String? {
        var s = raw
        val tab = s.indexOf('\t')
        if (tab >= 0 && !s.startsWith("\"")) s = s.substring(0, tab)
        s = GitPanel.unquotePath(s.trimEnd('\r', '\t'))
        if (s == "/dev/null") return null
        if (s.length > 2 && s[1] == '/' && "abciwo".indexOf(s[0]) >= 0) return s.substring(2)
        return s
    }

    /** The path out of "diff --git a/X b/X" when nothing better follows (binary, mode-only, cut patch). */
    private fun pathFromHead(rest: String): String? {
        val s = rest.trimEnd('\r')
        if (s.startsWith("\"")) {
            // "a/x y" "b/x y" — take the second quoted token.
            val second = s.lastIndexOf(" \"")
            if (second > 0) return stripSide(s.substring(second + 1))
            val close = s.indexOf("\" ", 1)
            return if (close > 0) stripSide(s.substring(close + 2)) else stripSide(s)
        }
        // Unrenamed: "a/P b/P", so the text is 2·len(P) + 5 characters long.
        if (s.length >= 7 && (s.length - 5) % 2 == 0) {
            val n = (s.length - 5) / 2
            val left = s.substring(2, 2 + n)
            val right = s.substring(n + 5)
            if (s[1] == '/' && s[n + 2] == ' ' && s[n + 4] == '/' && left == right) return left
        }
        val at = s.lastIndexOf(" b/")
        return if (at >= 0) s.substring(at + 3) else null
    }

    private class Builder(val headPath: String?) {
        var minusPath: String? = null
        var plusPath: String? = null
        var sawMinus = false
        var sawPlus = false
        var renameFrom: String? = null
        var renameTo: String? = null
        var copy = false
        var newFile = false
        var deletedFile = false
        var binary = false
        var oldMode: String? = null
        var newMode: String? = null
        val hunks = ArrayList<Hunk>()
        var added = 0
        var removed = 0

        // The hunk being read.
        var header: String? = null
        var range: IntArray? = null
        var lines = ArrayList<Line>()
        var oldLeft = 0
        var newLeft = 0
        var oldNo = 0
        var newNo = 0

        fun inHunk(): Boolean = header != null && (oldLeft > 0 || newLeft > 0)

        fun closeHunk() {
            val h = header ?: return
            val r = range ?: intArrayOf(0, 0, 0, 0)
            hunks.add(Hunk(h, r[0], r[1], r[2], r[3], lines))
            header = null
            range = null
            lines = ArrayList()
        }

        fun build(incomplete: Boolean): FileDiff? {
            closeHunk()
            val path = renameTo ?: plusPath ?: minusPath ?: headPath ?: return null
            if (path.isEmpty()) return null
            val status = when {
                renameTo != null || renameFrom != null -> if (copy) Status.COPIED else Status.RENAMED
                newFile || (sawMinus && minusPath == null) -> Status.ADDED
                deletedFile || (sawPlus && plusPath == null) -> Status.DELETED
                else -> Status.MODIFIED
            }
            return FileDiff(
                path = path,
                oldPath = renameFrom,
                status = status,
                binary = binary,
                oldMode = oldMode,
                newMode = newMode,
                hunks = hunks,
                added = added,
                removed = removed,
                incomplete = incomplete,
            )
        }
    }

    /**
     * Reads [patch]. [truncated] says the text was cut at a byte cap: the last
     * file is then marked [FileDiff.incomplete]. Text before the first
     * "diff --git" line is ignored.
     */
    fun parse(patch: String, truncated: Boolean = false): Parsed {
        val files = ArrayList<FileDiff>()
        var cur: Builder? = null
        for (rawLine in patch.split('\n')) {
            val line = if (rawLine.endsWith("\r")) rawLine.substring(0, rawLine.length - 1) else rawLine
            val b = cur
            if (b != null && b.inHunk()) {
                val first = if (line.isEmpty()) ' ' else line[0]
                val text = if (line.isEmpty()) "" else line.substring(1)
                when (first) {
                    '+' -> {
                        if (b.newLeft > 0) b.newLeft -= 1
                        b.newNo += 1
                        b.added += 1
                        b.lines.add(Line(Kind.ADD, text, 0, b.newNo))
                    }
                    '-' -> {
                        if (b.oldLeft > 0) b.oldLeft -= 1
                        b.oldNo += 1
                        b.removed += 1
                        b.lines.add(Line(Kind.REMOVE, text, b.oldNo, 0))
                    }
                    '\\' -> b.lines.add(Line(Kind.NOTE, line, 0, 0))
                    else -> {
                        if (b.oldLeft > 0) b.oldLeft -= 1
                        if (b.newLeft > 0) b.newLeft -= 1
                        b.oldNo += 1
                        b.newNo += 1
                        b.lines.add(Line(Kind.CONTEXT, text, b.oldNo, b.newNo))
                    }
                }
                continue
            }
            if (line.startsWith(DIFF_HEAD)) {
                if (b != null) b.build(false)?.let { files.add(it) }
                cur = Builder(pathFromHead(line.substring(DIFF_HEAD.length)))
                continue
            }
            if (b == null) continue
            if (line.startsWith("@@ -")) {
                val r = parseHunkHeader(line)
                if (r != null) {
                    b.closeHunk()
                    b.header = line
                    b.range = r
                    b.oldLeft = r[1]
                    b.newLeft = r[3]
                    b.oldNo = r[0] - 1
                    b.newNo = r[2] - 1
                    // A side with no lines is numbered 0 by git; keep the counter at 0.
                    if (b.oldNo < 0) b.oldNo = 0
                    if (b.newNo < 0) b.newNo = 0
                }
                continue
            }
            if (line.startsWith("\\ ") && b.header != null) {
                // Follows the last line of a hunk whose counts are already used up.
                b.lines.add(Line(Kind.NOTE, line, 0, 0))
                continue
            }
            if (b.header != null) continue // stray text after a finished hunk
            when {
                line.startsWith("--- ") -> {
                    b.sawMinus = true
                    b.minusPath = stripSide(line.substring(4))
                }
                line.startsWith("+++ ") -> {
                    b.sawPlus = true
                    b.plusPath = stripSide(line.substring(4))
                }
                line.startsWith("rename from ") -> b.renameFrom = GitPanel.unquotePath(line.substring(12))
                line.startsWith("rename to ") -> b.renameTo = GitPanel.unquotePath(line.substring(10))
                line.startsWith("copy from ") -> {
                    b.copy = true
                    b.renameFrom = GitPanel.unquotePath(line.substring(10))
                }
                line.startsWith("copy to ") -> {
                    b.copy = true
                    b.renameTo = GitPanel.unquotePath(line.substring(8))
                }
                line.startsWith("new file mode ") -> {
                    b.newFile = true
                    b.newMode = line.substring(14).trim()
                }
                line.startsWith("deleted file mode ") -> {
                    b.deletedFile = true
                    b.oldMode = line.substring(18).trim()
                }
                line.startsWith("old mode ") -> b.oldMode = line.substring(9).trim()
                line.startsWith("new mode ") -> b.newMode = line.substring(9).trim()
                line.startsWith("Binary files ") || line.startsWith("GIT binary patch") -> b.binary = true
            }
        }
        val last = cur
        if (last != null) last.build(truncated)?.let { files.add(it) }
        return Parsed(files, truncated)
    }

    private fun buildRows(file: FileDiff): List<Line> {
        val out = ArrayList<Line>()
        val from = file.oldPath
        if (from != null && from != file.path) {
            out.add(Line(Kind.NOTE, (if (file.status == Status.COPIED) "Copied from " else "Renamed from ") + from, 0, 0))
        }
        val om = file.oldMode
        val nm = file.newMode
        if (om != null && nm != null && om != nm) out.add(Line(Kind.NOTE, "Mode changed $om → $nm", 0, 0))
        if (file.binary) out.add(Line(Kind.NOTE, "Binary file — no text diff", 0, 0))
        for (h in file.hunks) {
            out.add(Line(Kind.HUNK, h.header, 0, 0))
            out.addAll(h.lines)
        }
        if (file.hunks.isEmpty() && !file.binary && out.isEmpty()) {
            out.add(
                Line(
                    Kind.NOTE,
                    when (file.status) {
                        Status.ADDED -> "Empty file added"
                        Status.DELETED -> "Empty file deleted"
                        else -> "No text changes"
                    },
                    0,
                    0,
                ),
            )
        }
        if (file.incomplete) out.add(Line(Kind.NOTE, "Diff truncated here", 0, 0))
        return out
    }
}
