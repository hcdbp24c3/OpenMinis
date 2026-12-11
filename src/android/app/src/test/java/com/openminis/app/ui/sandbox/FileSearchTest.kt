package com.openminis.app.ui.sandbox

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [fork: files-m16] Search in the file browser: how a query matches a name,
 * and the walk below the folder shown (order, limits, links, hidden files,
 * pseudo file systems, bind lookups).
 */
class FileSearchTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("filesearch").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun file(path: String): File {
        val f = File(root, path)
        f.parentFile?.mkdirs()
        f.writeText("x")
        return f
    }

    private fun matches(query: String, name: String): Boolean = FileSearchMatch.compile(query)!!.matches(name)

    private fun search(
        query: String,
        showHidden: Boolean = false,
        includeRoot: Boolean = true,
        rootLinux: String? = null,
        resolveDir: ((String) -> File?)? = null,
        limits: SearchLimits = SearchLimits(),
    ): Pair<List<String>, SearchOutcome> {
        val found = ArrayList<String>()
        val outcome = FileSearchWalker.walk(
            root = root,
            rootLinuxPath = rootLinux,
            matcher = FileSearchMatch.compile(query)!!,
            showHidden = showHidden,
            includeRoot = includeRoot,
            resolveDir = resolveDir,
            limits = limits,
        ) { hit -> found.add(if (hit.relDir.isEmpty()) hit.file.name else hit.relDir + "/" + hit.file.name) }
        return found to outcome
    }

    // ---- matching -----------------------------------------------------------

    @Test
    fun `a blank query compiles to nothing`() {
        assertNull(FileSearchMatch.compile(""))
        assertNull(FileSearchMatch.compile("   "))
    }

    @Test
    fun `matching ignores case and accents, both ways`() {
        assertEquals("tieng viet", FileSearchMatch.fold("Tiếng Việt"))
        assertEquals("duong dan", FileSearchMatch.fold("Đường dẫn"))
        assertTrue(matches("tieng viet", "Ghi chú Tiếng Việt.md"))
        assertTrue(matches("TIẾNG", "tieng-viet.txt"))
        assertTrue(matches("duong", "Đường dẫn.txt"))
        assertTrue(matches("readme", "README.md"))
        assertFalse(matches("readme", "notes.md"))
    }

    @Test
    fun `every word has to appear, in any order`() {
        assertTrue(matches("main kt", "MainActivity.kt"))
        assertTrue(matches("kt main", "MainActivity.kt"))
        assertFalse(matches("main java", "MainActivity.kt"))
    }

    @Test
    fun `a query with a wildcard is a glob over the whole name`() {
        assertTrue(matches("*.kt", "Main.kt"))
        assertFalse(matches("*.kt", "Main.kts"))
        assertFalse(matches("*.kt", "kt.md"))
        assertTrue(matches("test_??.py", "test_01.py"))
        assertFalse(matches("test_??.py", "test_1.py"))
        assertTrue(matches("*", "anything"))
        assertTrue(matches("a*b*c", "a-x-b-y-c"))
        assertFalse(matches("a*b*c", "a-x-c-y-b"))
        assertTrue(matches("*.KT", "main.kt"))
        // Without a wildcard the same letters match anywhere in the name.
        assertTrue(matches(".kt", "Main.kts"))
    }

    // ---- the walk -----------------------------------------------------------

    @Test
    fun `matches come nearest folder first with their relative folder`() {
        file("deep/er/note.txt")
        file("note.txt")
        file("a/note.md")
        file("a/other.txt")
        val (found, outcome) = search("note")
        assertEquals(listOf("note.txt", "a/note.md", "deep/er/note.txt"), found)
        assertEquals(SearchStop.NONE, outcome.stop)
    }

    @Test
    fun `the folder shown can be left to the caller, its subfolders are still searched`() {
        file("note.txt")
        file("a/note.md")
        val (found, _) = search("note", includeRoot = false)
        assertEquals(listOf("a/note.md"), found)
    }

    @Test
    fun `folders match by name too`() {
        file("src/main/App.kt")
        val (found, _) = search("main")
        assertEquals(listOf("src/main"), found)
    }

    @Test
    fun `hidden files and folders are skipped unless shown`() {
        file(".git/config.txt")
        file(".config.txt")
        file("config.txt")
        assertEquals(listOf("config.txt"), search("config").first)
        assertEquals(listOf(".config.txt", "config.txt", ".git/config.txt"), search("config", showHidden = true).first)
    }

    @Test
    fun `a link is reported but never entered`() {
        file("real/inside.txt")
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "inside-link").toPath(), File(root, "real/inside.txt").toPath())
        val (found, outcome) = search("inside")
        assertEquals(listOf("inside-link", "real/inside.txt"), found)
        assertEquals(SearchStop.NONE, outcome.stop)
        assertEquals(listOf("loop"), search("loop").first)
    }

    @Test
    fun `the walk stops at the result cap and says so`() {
        for (i in 1..9) file("f$i.txt")
        val (found, outcome) = search("f", limits = SearchLimits(maxResults = 4))
        assertEquals(4, found.size)
        assertEquals(SearchStop.TOO_MANY_RESULTS, outcome.stop)
    }

    @Test
    fun `the walk stops at the folder cap and at the depth cap`() {
        file("a/b/c/d/target.txt")
        file("a/target.txt")
        val (shallow, _) = search("target", limits = SearchLimits(maxDepth = 1))
        assertEquals(listOf("a/target.txt"), shallow)
        val (few, outcome) = search("target", limits = SearchLimits(maxFolders = 2))
        assertEquals(listOf("a/target.txt"), few)
        assertEquals(SearchStop.TOO_MANY_FOLDERS, outcome.stop)
    }

    @Test
    fun `cancelling stops the walk`() {
        file("a/x.txt")
        val outcome = FileSearchWalker.walk(
            root = root,
            rootLinuxPath = null,
            matcher = FileSearchMatch.compile("x")!!,
            showHidden = false,
            includeRoot = true,
            isCancelled = { true },
        ) { }
        assertEquals(SearchStop.CANCELLED, outcome.stop)
        assertEquals(0, outcome.found)
    }

    @Test
    fun `pseudo file systems are not entered from the Linux root`() {
        file("proc/1/status.txt")
        file("sys/status.txt")
        file("dev/status.txt")
        file("home/status.txt")
        file("home/proc/status.txt")
        val (found, _) = search("status", rootLinux = "/")
        assertEquals(listOf("home/status.txt", "home/proc/status.txt"), found)
        // Outside the Linux view there is nothing to tell them by: all are walked.
        assertEquals(5, search("status").first.size)
    }

    @Test
    fun `a folder the sandbox binds elsewhere is searched where it really is`() {
        val bound = Files.createTempDirectory("filesearch-bound").toFile()
        try {
            File(bound, "report.txt").writeText("x")
            File(root, "var/minis/workspace").mkdirs()
            val (found, _) = search(
                "report",
                rootLinux = "/",
                resolveDir = { linux -> if (linux == "/var/minis/workspace") bound else null },
            )
            assertEquals(listOf("var/minis/workspace/report.txt"), found)
        } finally {
            bound.deleteRecursively()
        }
    }

    // ---- wording ------------------------------------------------------------

    @Test
    fun `the status line counts results and says why a search stopped`() {
        assertEquals("1 result", SearchText.status(1, false, SearchStop.NONE, true))
        assertEquals("3 results in this folder", SearchText.status(3, false, SearchStop.NONE, false))
        assertEquals("2 results · searching subfolders", SearchText.status(2, true, SearchStop.NONE, true))
        assertEquals(
            "First 500 results. Type more to narrow it down.",
            SearchText.status(500, false, SearchStop.TOO_MANY_RESULTS, true),
        )
        assertEquals("", SearchText.location(""))
        assertEquals("in src/main", SearchText.location("src/main"))
    }
}
