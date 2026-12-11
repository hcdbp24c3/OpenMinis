package com.openminis.app.ui.sandbox

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [fork: files-m16] File operations of the file browser (names, new, rename,
 * count, copy and move), where "Save to Downloads" puts a file, and the folder
 * guard that keeps mount points out of a delete or a move.
 */
class FileOpsTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("fileops").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun file(path: String, text: String = "x"): File {
        val f = File(root, path)
        f.parentFile?.mkdirs()
        f.writeText(text)
        return f
    }

    private fun dir(path: String): File = File(root, path).also { it.mkdirs() }

    // ---- names --------------------------------------------------------------

    @Test
    fun `a name must be usable as one path segment`() {
        assertNull(FileNameRules.problem("notes.txt"))
        assertNull(FileNameRules.problem(".env"))
        assertNull(FileNameRules.problem("Ghi chú.md"))
        assertNotNull(FileNameRules.problem(""))
        assertNotNull(FileNameRules.problem("."))
        assertNotNull(FileNameRules.problem(".."))
        assertNotNull(FileNameRules.problem("a/b"))
        assertNotNull(FileNameRules.problem("a\nb"))
        assertNotNull(FileNameRules.problem("a".repeat(256)))
        assertNull(FileNameRules.problem("a".repeat(255)))
    }

    @Test
    fun `a picked document's name is made usable`() {
        assertEquals("a_b.txt", FileNameRules.clean("a/b.txt"))
        assertEquals("_", FileNameRules.clean(".."))
        assertEquals("_", FileNameRules.clean("  "))
        assertEquals("photo.jpg", FileNameRules.clean(" photo.jpg "))
        val long = FileNameRules.clean("a".repeat(300) + ".txt")
        assertTrue(long.endsWith(".txt"))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= FileNameRules.MAX_BYTES)
    }

    @Test
    fun `a taken name gets a number before the extension`() {
        assertEquals("a.txt", FileOps.freeName(root, "a.txt", false))
        file("a.txt")
        assertEquals("a (1).txt", FileOps.freeName(root, "a.txt", false))
        file("a (1).txt")
        assertEquals("a (2).txt", FileOps.freeName(root, "a.txt", false))
        dir("v1.2")
        assertEquals("v1.2 (1)", FileOps.freeName(root, "v1.2", true))
    }

    // ---- new and rename -----------------------------------------------------

    @Test
    fun `new folder and new file refuse a taken or unusable name`() {
        assertNull(FileOps.createFolder(root, "docs"))
        assertTrue(File(root, "docs").isDirectory)
        assertNotNull(FileOps.createFolder(root, "docs"))
        assertNull(FileOps.createFile(root, "a.txt"))
        assertTrue(File(root, "a.txt").isFile)
        assertEquals(0L, File(root, "a.txt").length())
        assertNotNull(FileOps.createFile(root, "a.txt"))
        assertNotNull(FileOps.createFile(root, "x/y"))
        assertFalse(File(root, "x").exists())
    }

    @Test
    fun `rename never overwrites`() {
        val a = file("a.txt", "A")
        file("b.txt", "B")
        assertNotNull(FileOps.rename(a, "b.txt"))
        assertEquals("A", File(root, "a.txt").readText())
        assertEquals("B", File(root, "b.txt").readText())
        assertNull(FileOps.rename(a, "c.txt"))
        assertFalse(File(root, "a.txt").exists())
        assertEquals("A", File(root, "c.txt").readText())
        assertNull("the same name is a no-op", FileOps.rename(File(root, "c.txt"), "c.txt"))
        assertNotNull(FileOps.rename(File(root, "c.txt"), "x/y"))
    }

    @Test
    fun `renaming a link renames the link, not its target`() {
        val target = file("target.txt", "T")
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertNull(FileOps.rename(link, "link2"))
        assertTrue(Files.isSymbolicLink(File(root, "link2").toPath()))
        assertEquals("T", target.readText())
    }

    // ---- counting -----------------------------------------------------------

    @Test
    fun `count includes the rows themselves and does not follow links`() {
        file("d/a.txt", "12345")
        file("d/sub/b.txt", "123")
        val outside = Files.createTempDirectory("fileops-outside").toFile()
        try {
            File(outside, "big.bin").writeText("0123456789")
            Files.createSymbolicLink(File(root, "d/link").toPath(), outside.toPath())
            val single = file("single.txt", "1")
            val count = FileOps.count(listOf(File(root, "d"), single))
            assertEquals(3, count.files)
            assertEquals(2, count.folders)
            assertEquals(1, count.links)
            assertEquals(9L, count.bytes)
            assertFalse(count.truncated)
            assertEquals(6, count.total)
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test
    fun `count stops at the cap and says so`() {
        for (i in 1..20) file("d/f$i.txt")
        val count = FileOps.count(listOf(File(root, "d")), cap = 5)
        assertTrue(count.truncated)
        assertEquals(5, count.total)
    }

    // ---- copy and move ------------------------------------------------------

    @Test
    fun `copy keeps the tree, links stay links, a taken name gets a number`() {
        file("src/a.txt", "A")
        file("src/sub/b.txt", "B")
        val target = file("target.txt", "T")
        Files.createSymbolicLink(File(root, "src/link").toPath(), target.toPath())
        val dest = dir("dest")
        file("dest/src/old.txt", "OLD")
        val report = FileOps.transfer(listOf(File(root, "src")), dest, move = false)
        assertEquals(1, report.done)
        assertTrue(report.problems.isEmpty())
        assertEquals("OLD", File(dest, "src/old.txt").readText())
        assertEquals("A", File(dest, "src (1)/a.txt").readText())
        assertEquals("B", File(dest, "src (1)/sub/b.txt").readText())
        assertTrue(Files.isSymbolicLink(File(dest, "src (1)/link").toPath()))
        assertEquals("A", File(root, "src/a.txt").readText())
    }

    @Test
    fun `move takes the original away and never overwrites`() {
        val a = file("a.txt", "A")
        val dest = dir("dest")
        file("dest/a.txt", "OLD")
        val report = FileOps.transfer(listOf(a), dest, move = true)
        assertEquals(1, report.done)
        assertFalse(a.exists())
        assertEquals("OLD", File(dest, "a.txt").readText())
        assertEquals("A", File(dest, "a (1).txt").readText())
    }

    @Test
    fun `a folder cannot go into itself and a move into the same folder is refused`() {
        file("d/a.txt")
        val inner = dir("d/inner")
        val into = FileOps.transfer(listOf(File(root, "d")), inner, move = false)
        assertEquals(0, into.done)
        assertEquals(1, into.problems.size)
        assertEquals(emptyList<String>(), inner.list()!!.toList())
        val same = FileOps.transfer(listOf(File(root, "d/a.txt")), File(root, "d"), move = true)
        assertEquals(0, same.done)
        assertEquals(1, same.problems.size)
        assertTrue(File(root, "d/a.txt").exists())
        // Copying into the same folder is a duplicate.
        val dup = FileOps.transfer(listOf(File(root, "d/a.txt")), File(root, "d"), move = false)
        assertEquals(1, dup.done)
        assertTrue(File(root, "d/a (1).txt").exists())
    }

    @Test
    fun `a cancelled copy leaves nothing half-made`() {
        file("src/a.txt", "A")
        file("src/b.txt", "B")
        val dest = dir("dest")
        var calls = 0
        val report = FileOps.transfer(listOf(File(root, "src")), dest, move = false, isCancelled = { calls++ >= 2 })
        assertTrue(report.cancelled)
        assertEquals(0, report.done)
        assertEquals(emptyList<String>(), dest.list()!!.toList())
        assertTrue(File(root, "src/a.txt").exists())
        assertTrue(File(root, "src/b.txt").exists())
    }

    @Test
    fun `a missing source is reported, the rest goes through`() {
        val a = file("a.txt", "A")
        val dest = dir("dest")
        val report = FileOps.transfer(listOf(File(root, "gone.txt"), a), dest, move = false)
        assertEquals(1, report.done)
        assertEquals(1, report.problems.size)
        assertTrue(report.problems[0].startsWith("gone.txt: "))
        assertNotNull(FileOpsText.transferProblems(report, move = false))
        assertNull(FileOpsText.transferProblems(TransferReport(2, emptyList(), false), move = true))
    }

    @Test
    fun `details tell a file, a folder and a link apart`() {
        val f = file("a.txt", "12345")
        val d = dir("d")
        file("d/x.txt")
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), f.toPath())
        assertEquals("File", FileOps.details(f).kind)
        assertEquals(5L, FileOps.details(f).size)
        assertEquals("Folder", FileOps.details(d).kind)
        assertNull(FileOps.details(d).size)
        assertEquals(1, FileOps.details(d).childCount)
        assertEquals("Link to a file", FileOps.details(link).kind)
        assertEquals(f.path, FileOps.details(link).linkTarget)
    }

    // ---- wording ------------------------------------------------------------

    @Test
    fun `the delete confirmation says what goes`() {
        assertEquals("Delete 1 folder?", FileOpsText.deleteTitle(0, 1))
        assertEquals("Delete 2 folders and 3 files?", FileOpsText.deleteTitle(3, 2))
        assertEquals("Delete 1 file?", FileOpsText.deleteTitle(1, 0))
        assertEquals("Nothing to delete", FileOpsText.deleteTitle(0, 0))
        assertEquals(
            "This removes 120 files, 14 folders and 2 links (2.0 KB).",
            FileOpsText.deleteCount(TreeCount(files = 120, folders = 14, links = 2, bytes = 2048)),
        )
        assertEquals(
            "This removes more than 5 files and 1 folder.",
            FileOpsText.deleteCount(TreeCount(files = 5, folders = 1, truncated = true)),
        )
        assertNull(FileOpsText.keptLine(emptyList()))
    }

    // ---- Save to Downloads --------------------------------------------------

    @Test
    fun `a selected file goes straight into Downloads, a folder's files keep their place`() {
        assertEquals("Download/", DownloadsPaths.relativePath("notes.txt"))
        assertEquals("notes.txt", DownloadsPaths.displayName("notes.txt"))
        assertEquals("Download/src/main/", DownloadsPaths.relativePath("src/main/App.kt"))
        assertEquals("App.kt", DownloadsPaths.displayName("src/main/App.kt"))
    }

    @Test
    fun `the last download choice round-trips and unknown values are ignored`() {
        for (mode in DownloadMode.entries) assertEquals(mode, DownloadMode.parse(mode.name))
        assertNull(DownloadMode.parse(null))
        assertNull(DownloadMode.parse("SOMETHING_ELSE"))
    }

    @Test
    fun `the result of saving to Downloads is worded for Downloads`() {
        val ok = ExportResult(ExportKind.DOWNLOADS, filesSaved = 3, bytesSaved = 2048)
        assertEquals("Saved 3 files (2.0 KB) to Downloads.", ExportText.summary(ok))
        val stopped = ExportResult(ExportKind.DOWNLOADS, filesSaved = 2, bytesSaved = 10, cancelled = true)
        assertTrue(ExportText.summary(stopped).contains("stay in Downloads"))
        // The folder wording is unchanged.
        val folder = ExportResult(ExportKind.FOLDER, filesSaved = 2, bytesSaved = 10, cancelled = true)
        assertTrue(ExportText.summary(folder).contains("stay in the folder"))
    }

    // ---- mount points -------------------------------------------------------

    @Test
    fun `a folder that holds a mount point is left alone as a whole`() {
        for (p in listOf("/", "/var", "/var/minis", "/var/minis/mounts", "/var/minis/workspace", "/proc", "/var/minis/mounts/sdcard")) {
            assertTrue(p, FileBrowserDeletePolicy.holdsMountPoint(p))
        }
        for (p in listOf("/home", "/var/log", "/var/minis/workspace/project", "/var/minisx", "/tmp")) {
            assertFalse(p, FileBrowserDeletePolicy.holdsMountPoint(p))
        }
        assertTrue(FileBrowserDeletePolicy.isPseudoFs("/proc"))
        assertTrue(FileBrowserDeletePolicy.isPseudoFs("/sys/kernel"))
        assertFalse(FileBrowserDeletePolicy.isPseudoFs("/home/proc"))
        assertFalse(FileBrowserDeletePolicy.isPseudoFs("/process"))
    }
}
