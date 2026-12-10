package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m10-diff] Reading a unified patch into files, hunks and numbered lines. */
class UnifiedDiffTest {

    private fun only(patch: String): UnifiedDiff.FileDiff {
        val parsed = UnifiedDiff.parse(patch)
        assertEquals(1, parsed.files.size)
        return parsed.files[0]
    }

    @Test
    fun `a modified file is read into hunks with line numbers on both sides`() {
        val patch = "diff --git a/src/a.kt b/src/a.kt\n" +
            "index 1111111..2222222 100644\n" +
            "--- a/src/a.kt\n" +
            "+++ b/src/a.kt\n" +
            "@@ -3,4 +3,5 @@ fun main() {\n" +
            " keep\n" +
            "-old\n" +
            "+new\n" +
            "+more\n" +
            " tail\n" +
            " end\n" +
            "@@ -20 +21,2 @@\n" +
            " x\n" +
            "+y\n"
        val f = only(patch)
        assertEquals("src/a.kt", f.path)
        assertNull(f.oldPath)
        assertEquals(UnifiedDiff.Status.MODIFIED, f.status)
        assertFalse(f.binary)
        assertFalse(f.incomplete)
        assertEquals(3, f.added)
        assertEquals(1, f.removed)
        assertEquals(2, f.hunks.size)
        val h = f.hunks[0]
        assertEquals(3, h.oldStart)
        assertEquals(4, h.oldCount)
        assertEquals(3, h.newStart)
        assertEquals(5, h.newCount)
        assertEquals(
            listOf(
                UnifiedDiff.Line(UnifiedDiff.Kind.CONTEXT, "keep", 3, 3),
                UnifiedDiff.Line(UnifiedDiff.Kind.REMOVE, "old", 4, 0),
                UnifiedDiff.Line(UnifiedDiff.Kind.ADD, "new", 0, 4),
                UnifiedDiff.Line(UnifiedDiff.Kind.ADD, "more", 0, 5),
                UnifiedDiff.Line(UnifiedDiff.Kind.CONTEXT, "tail", 5, 6),
                UnifiedDiff.Line(UnifiedDiff.Kind.CONTEXT, "end", 6, 7),
            ),
            h.lines,
        )
        val second = f.hunks[1]
        assertEquals(20, second.oldStart)
        assertEquals(1, second.oldCount)
        assertEquals(
            listOf(
                UnifiedDiff.Line(UnifiedDiff.Kind.CONTEXT, "x", 20, 21),
                UnifiedDiff.Line(UnifiedDiff.Kind.ADD, "y", 0, 22),
            ),
            second.lines,
        )
        // Rows: two hunk headers plus the eight lines.
        assertEquals(10, f.rows.size)
        assertEquals(UnifiedDiff.Kind.HUNK, f.rows[0].kind)
        assertEquals("M", UnifiedDiff.badge(f))
        assertEquals(22, f.maxLineNo)
    }

    @Test
    fun `hunk headers are read, a missing count is one`() {
        assertEquals(listOf(3, 7, 3, 9), UnifiedDiff.parseHunkHeader("@@ -3,7 +3,9 @@ tail")!!.toList())
        assertEquals(listOf(1, 1, 1, 1), UnifiedDiff.parseHunkHeader("@@ -1 +1 @@")!!.toList())
        assertEquals(listOf(0, 0, 1, 12), UnifiedDiff.parseHunkHeader("@@ -0,0 +1,12 @@")!!.toList())
        assertNull(UnifiedDiff.parseHunkHeader("@@ nonsense @@"))
        assertNull(UnifiedDiff.parseHunkHeader("@@ -a,b +c,d @@"))
        assertNull(UnifiedDiff.parseHunkHeader("+@@ -1 +1 @@"))
    }

    @Test
    fun `new and deleted files are told apart, with and without the mode line`() {
        val added = only(
            "diff --git a/new file.txt b/new file.txt\n" +
                "new file mode 100644\n" +
                "index 0000000..3333333\n" +
                "--- /dev/null\n" +
                "+++ b/new file.txt\t\n" +
                "@@ -0,0 +1,2 @@\n" +
                "+one\n" +
                "+two\n",
        )
        assertEquals("new file.txt", added.path)
        assertEquals(UnifiedDiff.Status.ADDED, added.status)
        assertEquals(2, added.added)
        assertEquals(UnifiedDiff.Line(UnifiedDiff.Kind.ADD, "one", 0, 1), added.hunks[0].lines[0])
        assertEquals("A", UnifiedDiff.badge(added))

        val deleted = only(
            "diff --git a/gone.txt b/gone.txt\n" +
                "deleted file mode 100644\n" +
                "--- a/gone.txt\n" +
                "+++ /dev/null\n" +
                "@@ -1,2 +0,0 @@\n" +
                "-one\n" +
                "-two\n",
        )
        assertEquals("gone.txt", deleted.path)
        assertEquals(UnifiedDiff.Status.DELETED, deleted.status)
        assertEquals(2, deleted.removed)
        assertEquals(UnifiedDiff.Line(UnifiedDiff.Kind.REMOVE, "two", 2, 0), deleted.hunks[0].lines[1])
        assertEquals("D", UnifiedDiff.badge(deleted))

        // No mode line (some tools drop it): /dev/null alone decides.
        val bare = only("diff --git a/x b/x\n--- /dev/null\n+++ b/x\n@@ -0,0 +1 @@\n+a\n")
        assertEquals(UnifiedDiff.Status.ADDED, bare.status)
    }

    @Test
    fun `renames, copies, binary files and mode changes are recognised`() {
        val parsed = UnifiedDiff.parse(
            "diff --git a/old name.kt b/dir/new name.kt\n" +
                "similarity index 90%\n" +
                "rename from old name.kt\n" +
                "rename to dir/new name.kt\n" +
                "index 1..2 100644\n" +
                "--- a/old name.kt\t\n" +
                "+++ b/dir/new name.kt\t\n" +
                "@@ -1 +1 @@\n" +
                "-a\n" +
                "+b\n" +
                "diff --git a/img/logo.png b/img/logo.png\n" +
                "index 1..2 100644\n" +
                "Binary files a/img/logo.png and b/img/logo.png differ\n" +
                "diff --git a/run.sh b/run.sh\n" +
                "old mode 100644\n" +
                "new mode 100755\n" +
                "diff --git a/pure.kt b/moved.kt\n" +
                "similarity index 100%\n" +
                "rename from pure.kt\n" +
                "rename to moved.kt\n" +
                "diff --git a/a.txt b/b.txt\n" +
                "similarity index 100%\n" +
                "copy from a.txt\n" +
                "copy to b.txt\n",
        )
        assertEquals(5, parsed.files.size)
        val renamed = parsed.files[0]
        assertEquals("dir/new name.kt", renamed.path)
        assertEquals("old name.kt", renamed.oldPath)
        assertEquals(UnifiedDiff.Status.RENAMED, renamed.status)
        assertEquals("R", UnifiedDiff.badge(renamed))
        assertEquals("Renamed from old name.kt", renamed.rows[0].text)

        val binary = parsed.files[1]
        assertEquals("img/logo.png", binary.path)
        assertTrue(binary.binary)
        assertTrue(binary.hunks.isEmpty())
        assertEquals("B", UnifiedDiff.badge(binary))
        assertEquals("binary", UnifiedDiff.statusWord(binary))
        assertEquals(1, binary.rows.size)

        val mode = parsed.files[2]
        assertEquals("run.sh", mode.path)
        assertEquals("100644", mode.oldMode)
        assertEquals("100755", mode.newMode)
        assertEquals(UnifiedDiff.Status.MODIFIED, mode.status)
        assertEquals("Mode changed 100644 → 100755", mode.rows[0].text)

        assertEquals("moved.kt", parsed.files[3].path)
        assertEquals(UnifiedDiff.Status.RENAMED, parsed.files[3].status)
        assertEquals(UnifiedDiff.Status.COPIED, parsed.files[4].status)
        assertEquals("b.txt", parsed.files[4].path)
        assertNotNull(parsed.file("run.sh"))
        assertNull(parsed.file("nope"))
    }

    @Test
    fun `the no-newline marker is a note and does not shift line numbers`() {
        val f = only(
            "diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1,2 +1,2 @@\n one\n-two\n\\ No newline at end of file\n+two!\n\\ No newline at end of file\n",
        )
        val lines = f.hunks[0].lines
        assertEquals(5, lines.size)
        assertEquals(UnifiedDiff.Kind.NOTE, lines[2].kind)
        assertEquals(UnifiedDiff.Line(UnifiedDiff.Kind.ADD, "two!", 0, 2), lines[3])
        assertEquals(UnifiedDiff.Kind.NOTE, lines[4].kind)
        assertEquals(1, f.added)
        assertEquals(1, f.removed)
    }

    @Test
    fun `a removed line that looks like a header stays a removed line`() {
        val f = only(
            "diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1,3 +1,3 @@\n--- not a header\n-diff --git a/x b/x\n+++ plus\n+@@ -1 +1 @@\n ok\n",
        )
        assertEquals("a", f.path)
        assertEquals(2, f.removed)
        assertEquals(2, f.added)
        assertEquals("-- not a header", f.hunks[0].lines[0].text)
        assertEquals("diff --git a/x b/x", f.hunks[0].lines[1].text)
        assertEquals(1, f.hunks.size)
    }

    @Test
    fun `a patch cut at the byte cap keeps what it has and marks the last file`() {
        val patch = "diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1 +1 @@\n-x\n+y\n" +
            "diff --git a/b b/b\n--- a/b\n+++ b/b\n@@ -1,50 +1,50 @@\n keep\n-gone\n+half a li"
        val parsed = UnifiedDiff.parse(patch, truncated = true)
        assertTrue(parsed.truncated)
        assertEquals(2, parsed.files.size)
        assertFalse(parsed.files[0].incomplete)
        val cut = parsed.files[1]
        assertTrue(cut.incomplete)
        assertEquals(3, cut.hunks[0].lines.size)
        assertEquals("half a li", cut.hunks[0].lines[2].text)
        assertEquals("Diff truncated here", cut.rows[cut.rows.size - 1].text)
        assertEquals(2, parsed.added)
        assertEquals(2, parsed.removed)

        // Cut inside the header of a file: the name still comes from the first line.
        val head = UnifiedDiff.parse("diff --git a/dir/my file.kt b/dir/my file.kt\nindex 12", truncated = true)
        assertEquals(1, head.files.size)
        assertEquals("dir/my file.kt", head.files[0].path)
        assertTrue(head.files[0].incomplete)
    }

    @Test
    fun `text that is not a patch yields no files and never throws`() {
        assertTrue(UnifiedDiff.parse("").files.isEmpty())
        assertTrue(UnifiedDiff.parse("fatal: not a git repository\n").files.isEmpty())
        assertTrue(UnifiedDiff.parse("@@ -1 +1 @@\n-a\n+b\n").files.isEmpty())
        assertTrue(UnifiedDiff.parse("diff --git \n").files.isEmpty())
    }

    @Test
    fun `quoted paths and windows line ends are read`() {
        val f = only(
            "diff --git \"a/we\\\"ird.txt\" \"b/we\\\"ird.txt\"\r\n--- \"a/we\\\"ird.txt\"\r\n+++ \"b/we\\\"ird.txt\"\r\n@@ -1 +1 @@\r\n-a\r\n+b\r\n",
        )
        assertEquals("we\"ird.txt", f.path)
        assertEquals("a", f.hunks[0].lines[0].text)
        val binary = only("diff --git \"a/q\\\".bin\" \"b/q\\\".bin\"\nBinary files differ\n")
        assertEquals("q\".bin", binary.path)
    }

    @Test
    fun `column widths count tabs and wide characters and stop at the cap`() {
        assertEquals(3, UnifiedDiff.displayColumns("abc"))
        assertEquals(5, UnifiedDiff.displayColumns("\ta"))
        assertEquals(4, UnifiedDiff.displayColumns("日本"))
        assertEquals(UnifiedDiff.MAX_COLUMNS, UnifiedDiff.displayColumns("x".repeat(5_000)))
        val f = only("diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1 +1,2 @@\n a\n+" + "y".repeat(40) + "\n")
        assertEquals(40, f.maxColumns)
    }

    @Test
    fun `an empty new file gets a note instead of nothing`() {
        val f = only("diff --git a/empty b/empty\nnew file mode 100644\nindex 0000000..e69de29\n")
        assertEquals(UnifiedDiff.Status.ADDED, f.status)
        assertEquals(1, f.rows.size)
        assertEquals("Empty file added", f.rows[0].text)
    }
}
