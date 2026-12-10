package com.openminis.app.ui.sandbox

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream

/**
 * [fork: files-download] Selection, what a download contains and under which
 * names, the zip writer, progress and result wording. Plain JVM: no Android.
 */
class FileExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(file: File, text: String): File {
        val parent: File? = file.parentFile
        if (parent != null) parent.mkdirs()
        file.writeText(text)
        return file
    }

    private fun paths(plan: ExportPlan): List<String> = plan.entries.map { it.path }

    /** Entry name -> content, for every entry of a zip (folders have empty content). */
    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val zin = ZipInputStream(ByteArrayInputStream(bytes))
        while (true) {
            val entry = zin.nextEntry ?: break
            out[entry.name] = String(zin.readBytes(), Charsets.UTF_8)
        }
        zin.close()
        return out
    }

    // ------------------------------------------------------------ selection

    @Test
    fun `toggle adds and removes a key`() {
        val one = FileSelection.toggle(emptySet(), "/a")
        assertEquals(setOf("/a"), one)
        assertEquals(setOf("/a", "/b"), FileSelection.toggle(one, "/b"))
        assertEquals(emptySet<String>(), FileSelection.toggle(one, "/a"))
    }

    @Test
    fun `prune keeps only what is still listed`() {
        val selected = setOf("/a", "/b", "/c")
        assertEquals(setOf("/a", "/c"), FileSelection.prune(selected, listOf("/a", "/c", "/d")))
        assertEquals(emptySet<String>(), FileSelection.prune(selected, emptyList()))
        // Nothing dropped: the very same set comes back.
        assertTrue(FileSelection.prune(selected, listOf("/c", "/b", "/a")) === selected)
    }

    @Test
    fun `select all toggles between everything and nothing`() {
        val visible = listOf("/a", "/b")
        assertFalse(FileSelection.allSelected(setOf("/a"), visible))
        assertEquals(setOf("/a", "/b"), FileSelection.toggleAll(setOf("/a"), visible))
        assertTrue(FileSelection.allSelected(setOf("/a", "/b"), visible))
        assertEquals(emptySet<String>(), FileSelection.toggleAll(setOf("/a", "/b"), visible))
        // An empty folder has nothing to select, and is never "all selected".
        assertFalse(FileSelection.allSelected(emptySet(), emptyList()))
    }

    @Test
    fun `selection title counts the rows`() {
        assertEquals("Select items", FileSelection.title(0))
        assertEquals("1 selected", FileSelection.title(1))
        assertEquals("12 selected", FileSelection.title(12))
    }

    // ---------------------------------------------------------------- names

    @Test
    fun `safe names cannot hold separators or climb out`() {
        assertEquals("a_b", ExportNames.safeName("a/b"))
        assertEquals("a_b", ExportNames.safeName("a\\b"))
        assertEquals("_", ExportNames.safeName(".."))
        assertEquals("_", ExportNames.safeName("."))
        assertEquals("_", ExportNames.safeName(""))
        assertEquals("_", ExportNames.safeName("..."))
        assertEquals(".._evil", ExportNames.safeName("../evil"))
        assertEquals("log-12_30.txt", ExportNames.safeName("log-12:30.txt"))
        assertEquals("a_b_c", ExportNames.safeName("a\nb\u0000c"))
        assertEquals("q_.txt", ExportNames.safeName("q?.txt"))
    }

    @Test
    fun `safe names keep ordinary and hidden names`() {
        assertEquals(".gitignore", ExportNames.safeName(".gitignore"))
        assertEquals("Báo cáo (1).pdf", ExportNames.safeName("Báo cáo (1).pdf"))
        assertEquals("..hidden", ExportNames.safeName("..hidden"))
        assertEquals("name", ExportNames.safeName("name. ."))
    }

    @Test
    fun `extension split`() {
        assertEquals("a.tar" to ".gz", ExportNames.splitExtension("a.tar.gz"))
        assertEquals(".gitignore" to "", ExportNames.splitExtension(".gitignore"))
        assertEquals("README" to "", ExportNames.splitExtension("README"))
        assertEquals("a." to "", ExportNames.splitExtension("a."))
    }

    @Test
    fun `unique names number the clash and ignore case`() {
        val taken = HashSet<String>()
        assertEquals("README.md", ExportNames.uniqueName("README.md", false, taken))
        assertEquals("readme (1).md", ExportNames.uniqueName("readme.md", false, taken))
        assertEquals("README (2).md", ExportNames.uniqueName("README.md", false, taken))
        assertEquals("other.md", ExportNames.uniqueName("other.md", false, taken))
        // A folder keeps its dots: nothing is treated as an extension.
        assertEquals("v1.2", ExportNames.uniqueName("v1.2", true, taken))
        assertEquals("V1.2 (1)", ExportNames.uniqueName("V1.2", true, taken))
    }

    @Test
    fun `a numbered name still fits a file name`() {
        val long = "x".repeat(250) + ".txt"
        val taken = HashSet<String>()
        ExportNames.uniqueName(long, false, taken)
        val second = ExportNames.uniqueName(long, false, taken)
        assertTrue(second.endsWith(" (1).txt"))
        assertTrue(second.toByteArray(Charsets.UTF_8).size <= ExportNames.MAX_NAME_BYTES)
        // Cut on whole characters, never in the middle of one.
        assertEquals("éé", ExportNames.fitBytes("ééé", 5))
    }

    @Test
    fun `zip file name`() {
        assertEquals("project.zip", ExportNames.zipFileName(listOf("project"), "workspace"))
        assertEquals("workspace-3-items.zip", ExportNames.zipFileName(listOf("a", "b", "c"), "workspace"))
        assertEquals("files-2-items.zip", ExportNames.zipFileName(listOf("a", "b"), "/"))
        assertEquals("files-2-items.zip", ExportNames.zipFileName(listOf("a", "b"), ""))
    }

    // ----------------------------------------------------------------- plan

    @Test
    fun `a folder is listed whole, folders before their content`() {
        val root = tmp.newFolder("proj")
        write(File(root, "a.txt"), "aaa")
        write(File(root, "src/main.kt"), "fun main() {}")
        write(File(root, ".env"), "SECRET=1")
        File(root, "empty").mkdirs()

        val plan = FileExportPlanner.plan(listOf(ExportRoot("proj", root, null)))
        assertEquals(
            listOf("proj", "proj/.env", "proj/a.txt", "proj/empty", "proj/src", "proj/src/main.kt"),
            paths(plan),
        )
        assertEquals(3, plan.fileCount)
        assertEquals(("aaa".length + "fun main() {}".length + "SECRET=1".length).toLong(), plan.totalBytes)
        assertTrue(plan.skipped.isEmpty())
        assertTrue(plan.entries.first { it.path == "proj/empty" }.isDirectory)
    }

    @Test
    fun `several chosen rows sit side by side`() {
        val dir = tmp.newFolder("dir")
        val a = write(File(dir, "a.txt"), "1")
        val sub = File(dir, "sub")
        write(File(sub, "b.txt"), "22")
        val plan = FileExportPlanner.plan(listOf(ExportRoot("a.txt", a, null), ExportRoot("sub", sub, null)))
        assertEquals(listOf("a.txt", "sub", "sub/b.txt"), paths(plan))
    }

    @Test
    fun `links inside a folder are left out, a chosen link is followed`() {
        val outside = tmp.newFolder("outside")
        write(File(outside, "precious.txt"), "keep")
        val root = tmp.newFolder("root")
        write(File(root, "real.txt"), "r")
        Files.createSymbolicLink(File(root, "dirlink").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "filelink").toPath(), File(outside, "precious.txt").toPath())
        Files.createSymbolicLink(File(root, "dangling").toPath(), File(outside, "nope").toPath())

        val plan = FileExportPlanner.plan(listOf(ExportRoot("root", root, null)))
        assertEquals(listOf("root", "root/real.txt"), paths(plan))
        assertEquals(
            setOf("root/dangling", "root/dirlink", "root/filelink"),
            plan.skipped.map { it.path }.toSet(),
        )
        assertTrue(plan.skipped.all { it.reason == SkipReason.LINK })

        // The user picked the link itself: it is followed, like opening it.
        val chosen = FileExportPlanner.plan(
            listOf(
                ExportRoot("dirlink", File(root, "dirlink"), null),
                ExportRoot("filelink", File(root, "filelink"), null),
                ExportRoot("dangling", File(root, "dangling"), null),
            ),
        )
        assertEquals(listOf("dirlink", "dirlink/precious.txt", "filelink"), paths(chosen))
        assertEquals(listOf(ExportSkip("dangling", SkipReason.LINK)), chosen.skipped)
    }

    @Test
    fun `a bound folder downloads what is bound there, not the placeholder`() {
        // rootfs/var/minis/workspace is an empty placeholder; the files live elsewhere.
        val rootfs = tmp.newFolder("rootfs")
        val minis = File(rootfs, "var/minis")
        File(minis, "workspace").mkdirs()
        write(File(minis, "notes.txt"), "n")
        val session = tmp.newFolder("session-workspace")
        write(File(session, "app/main.py"), "print(1)")

        val resolver: (String) -> File? = { linux ->
            when {
                linux == "/var/minis/workspace" -> session
                linux.startsWith("/var/minis/workspace/") -> File(session, linux.removePrefix("/var/minis/workspace/"))
                else -> File(rootfs, linux.removePrefix("/"))
            }
        }
        val plan = FileExportPlanner.plan(listOf(ExportRoot("minis", minis, "/var/minis")), resolver)
        assertEquals(
            listOf("minis", "minis/notes.txt", "minis/workspace", "minis/workspace/app", "minis/workspace/app/main.py"),
            paths(plan),
        )
        assertEquals(File(session, "app/main.py"), plan.entries.last().source)

        // Chosen directly, the row's own file is the placeholder too.
        val direct = FileExportPlanner.plan(
            listOf(ExportRoot("workspace", File(minis, "workspace"), "/var/minis/workspace")),
            resolver,
        )
        assertEquals(listOf("workspace", "workspace/app", "workspace/app/main.py"), paths(direct))

        // Without a resolver (a host-side browser) the host tree is taken as it is.
        val host = FileExportPlanner.plan(listOf(ExportRoot("minis", minis, null)))
        assertEquals(listOf("minis", "minis/notes.txt", "minis/workspace"), paths(host))
    }

    @Test
    fun `names that would clash on the phone are numbered`() {
        val root = tmp.newFolder("clash")
        write(File(root, "a:b.txt"), "1")
        write(File(root, "a?b.txt"), "2")
        val plan = FileExportPlanner.plan(listOf(ExportRoot("clash", root, null)))
        val names = paths(plan).drop(1).toSet()
        assertEquals(setOf("clash/a_b.txt", "clash/a_b (1).txt"), names)
    }

    @Test
    fun `a missing row is reported, not fatal`() {
        val dir = tmp.newFolder("gone")
        val ok = write(File(dir, "ok.txt"), "ok")
        val plan = FileExportPlanner.plan(
            listOf(ExportRoot("vanished.txt", File(dir, "vanished.txt"), null), ExportRoot("ok.txt", ok, null)),
        )
        assertEquals(listOf("ok.txt"), paths(plan))
        assertEquals(listOf(ExportSkip("vanished.txt", SkipReason.UNREADABLE)), plan.skipped)
    }

    @Test
    fun `nesting stops at the depth limit`() {
        val root = tmp.newFolder("deep")
        var dir = root
        for (i in 0 until FileExportPlanner.MAX_DEPTH + 3) {
            dir = File(dir, "d")
        }
        assertTrue(dir.mkdirs())
        val plan = FileExportPlanner.plan(listOf(ExportRoot("deep", root, null)))
        // The root plus MAX_DEPTH levels under it.
        assertEquals(FileExportPlanner.MAX_DEPTH + 1, plan.entries.size)
        assertEquals(1, plan.skipped.size)
        assertEquals(SkipReason.TOO_DEEP, plan.skipped[0].reason)
    }

    @Test
    fun `planning can be cancelled`() {
        val root = tmp.newFolder("big")
        write(File(root, "a.txt"), "a")
        try {
            FileExportPlanner.plan(listOf(ExportRoot("big", root, null)), null) { true }
            fail("expected a cancel")
        } catch (e: ExportCancelledException) {
            // expected
        }
    }

    // ----------------------------------------------------------------- copy

    @Test
    fun `copy streams every byte and reports them`() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        var reported = 0L
        val n = FileExportIo.copy(ByteArrayInputStream(data), out, ByteArray(4096), { false }) { reported += it }
        assertEquals(data.size.toLong(), n)
        assertEquals(data.size.toLong(), reported)
        assertTrue(data.contentEquals(out.toByteArray()))
    }

    @Test
    fun `copy stops when cancelled`() {
        val data = ByteArray(100_000)
        val out = ByteArrayOutputStream()
        var calls = 0
        try {
            FileExportIo.copy(ByteArrayInputStream(data), out, ByteArray(1000), { calls++ >= 3 }) { }
            fail("expected a cancel")
        } catch (e: ExportCancelledException) {
            // expected
        }
        assertEquals(3000, out.size())
    }

    @Test
    fun `a failed read is a source error, a failed write is not`() {
        val failingIn = object : InputStream() {
            override fun read(): Int = throw IOException("disk gone")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("disk gone")
        }
        try {
            FileExportIo.copy(failingIn, ByteArrayOutputStream(), ByteArray(16), { false }) { }
            fail("expected a source error")
        } catch (e: SourceReadException) {
            assertEquals("disk gone", e.message)
        }

        val failingOut = object : OutputStream() {
            override fun write(b: Int) = throw IOException("no space")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("no space")
        }
        try {
            FileExportIo.copy(ByteArrayInputStream(ByteArray(10)), failingOut, ByteArray(16), { false }) { }
            fail("expected a write error")
        } catch (e: SourceReadException) {
            fail("a write error must not look like a source error")
        } catch (e: IOException) {
            assertEquals("no space", e.message)
        }
    }

    // ------------------------------------------------------------------ zip

    private fun sampleTree(): File {
        val root = tmp.newFolder("zipme")
        write(File(root, "a.txt"), "alpha")
        write(File(root, "sub/b.txt"), "beta beta")
        write(File(root, "sub/c d.txt"), "xin chào")
        File(root, "empty").mkdirs()
        return root
    }

    @Test
    fun `a zip holds the tree with its folders and contents`() {
        val plan = FileExportPlanner.plan(listOf(ExportRoot("zipme", sampleTree(), null)))
        val out = ByteArrayOutputStream()
        var last = ExportProgress()
        val outcome = FileExportIo.writeZip(out, plan, { false }, { p, _ -> last = p })
        assertEquals(3, outcome.filesWritten)
        assertTrue(outcome.failures.isEmpty())
        assertEquals(plan.totalBytes, outcome.bytesWritten)

        val zip = unzip(out.toByteArray())
        assertEquals(
            listOf("zipme/", "zipme/a.txt", "zipme/empty/", "zipme/sub/", "zipme/sub/b.txt", "zipme/sub/c d.txt"),
            zip.keys.toList(),
        )
        assertEquals("alpha", zip["zipme/a.txt"])
        assertEquals("beta beta", zip["zipme/sub/b.txt"])
        assertEquals("xin chào", zip["zipme/sub/c d.txt"])
        // Finished: every file and every byte accounted for.
        assertEquals(3, last.filesDone)
        assertEquals(1.0f, last.fraction(), 0.0001f)
    }

    @Test
    fun `no zip entry can leave the folder it is unpacked into`() {
        val root = tmp.newFolder("evil")
        write(File(root, "a\\..\\b.txt"), "x")
        val plan = FileExportPlanner.plan(listOf(ExportRoot("../../evil", root, null)))
        val out = ByteArrayOutputStream()
        FileExportIo.writeZip(out, plan, { false }, { _, _ -> })
        for (name in unzip(out.toByteArray()).keys) {
            assertFalse(name, name.startsWith("/"))
            assertFalse(name, name.contains("\\"))
            assertFalse(name, name.split("/").any { it == ".." })
        }
    }

    @Test
    fun `a file that vanished is left out and reported, the rest is saved`() {
        val root = sampleTree()
        val plan = FileExportPlanner.plan(listOf(ExportRoot("zipme", root, null)))
        assertTrue(File(root, "a.txt").delete())
        val out = ByteArrayOutputStream()
        val outcome = FileExportIo.writeZip(out, plan, { false }, { _, _ -> })
        assertEquals(2, outcome.filesWritten)
        assertEquals(1, outcome.failures.size)
        assertEquals("zipme/a.txt", outcome.failures[0].path)
        val zip = unzip(out.toByteArray())
        assertNull(zip["zipme/a.txt"])
        assertEquals("beta beta", zip["zipme/sub/b.txt"])
    }

    @Test
    fun `a file that fails half way is reported as incomplete, the rest is saved`() {
        val root = sampleTree()
        val plan = FileExportPlanner.plan(listOf(ExportRoot("zipme", root, null)))
        val out = ByteArrayOutputStream()
        val outcome = FileExportIo.writeZip(
            out,
            plan,
            { false },
            { _, _ -> },
            { file ->
                if (file.name == "a.txt") {
                    object : InputStream() {
                        private var sent = false
                        override fun read(): Int = throw IOException("unused")
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (sent) throw IOException("read error")
                            sent = true
                            b[off] = 'a'.code.toByte()
                            return 1
                        }
                    }
                } else {
                    file.inputStream()
                }
            },
        )
        assertEquals(2, outcome.filesWritten)
        assertEquals(1, outcome.failures.size)
        assertEquals("zipme/a.txt", outcome.failures[0].path)
        assertTrue(outcome.failures[0].message.startsWith("incomplete in the zip"))
        // The zip is still well formed and holds the other files in full.
        val zip = unzip(out.toByteArray())
        assertEquals("a", zip["zipme/a.txt"])
        assertEquals("xin chào", zip["zipme/sub/c d.txt"])
    }

    @Test
    fun `a zip can be cancelled and a failing destination is an error`() {
        val plan = FileExportPlanner.plan(listOf(ExportRoot("zipme", sampleTree(), null)))
        try {
            FileExportIo.writeZip(ByteArrayOutputStream(), plan, { true }, { _, _ -> })
            fail("expected a cancel")
        } catch (e: ExportCancelledException) {
            // expected
        }
        val full = object : OutputStream() {
            override fun write(b: Int) = throw IOException("no space")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("no space")
        }
        try {
            FileExportIo.writeZip(full, plan, { false }, { _, _ -> })
            fail("expected a write error")
        } catch (e: ExportCancelledException) {
            fail("a write error is not a cancel")
        } catch (e: IOException) {
            assertNotNull(e)
        }
    }

    // ------------------------------------------------------ progress, words

    @Test
    fun `progress fraction`() {
        assertEquals(0.0f, ExportProgress().fraction(), 0.0001f)
        assertEquals(0.5f, ExportProgress(1, 4, 50, 100).fraction(), 0.0001f)
        // Empty files only: count the files.
        assertEquals(0.25f, ExportProgress(1, 4, 0, 0).fraction(), 0.0001f)
        // A file that grew while being copied never pushes the bar past the end.
        assertEquals(1.0f, ExportProgress(1, 1, 150, 100).fraction(), 0.0001f)
    }

    @Test
    fun `sizes read like sizes`() {
        assertEquals("0 B", ExportText.bytes(0))
        assertEquals("1023 B", ExportText.bytes(1023))
        assertEquals("1.0 KB", ExportText.bytes(1024))
        assertEquals("1.5 MB", ExportText.bytes(1024L * 1024L * 3L / 2L))
        assertEquals("2.0 GB", ExportText.bytes(2L * 1024L * 1024L * 1024L))
        assertEquals("1 file", ExportText.files(1))
        assertEquals("3 files", ExportText.files(3))
        assertEquals("2 of 5 files · 1.0 KB of 2.0 KB", ExportText.progressLine(ExportProgress(2, 5, 1024, 2048)))
    }

    @Test
    fun `a clean result says what was saved`() {
        val r = ExportResult(ExportKind.ZIP, filesSaved = 3, bytesSaved = 2048)
        assertTrue(r.clean)
        assertEquals("Saved", ExportText.title(r))
        assertEquals("Saved 3 files (2.0 KB) into the zip.", ExportText.summary(r))
    }

    @Test
    fun `failures and skipped items are counted`() {
        val r = ExportResult(
            ExportKind.FOLDER,
            filesSaved = 2,
            bytesSaved = 10,
            failures = listOf(ExportFailure("a/b.txt", "could not be read")),
            skipped = listOf(
                ExportSkip("a/l1", SkipReason.LINK),
                ExportSkip("a/l2", SkipReason.LINK),
                ExportSkip("a/fifo", SkipReason.SPECIAL),
            ),
        )
        assertFalse(r.clean)
        assertEquals("Saved with exceptions", ExportText.title(r))
        assertEquals(
            "Saved 2 files (10 B) to the folder.\n1 file failed.\nLeft out: 2 links, 1 special file.",
            ExportText.summary(r),
        )
        assertEquals(listOf("a/b.txt: could not be read"), ExportText.failureLines(r.failures, 8))
        val many = List(10) { ExportFailure("f$it", "x") }
        assertEquals(listOf("f0: x", "f1: x", "+8 more"), ExportText.failureLines(many, 2))
    }

    @Test
    fun `a cancelled or failed download says what is left behind`() {
        val cancelledZip = ExportResult(ExportKind.ZIP, cancelled = true)
        assertEquals("Cancelled", ExportText.title(cancelledZip))
        assertEquals("Nothing was saved.\nThe unfinished file was removed.", ExportText.summary(cancelledZip))

        val stuck = ExportResult(ExportKind.FILE, fatal = "no space", leftover = true)
        assertEquals("Not saved", ExportText.title(stuck))
        assertEquals(
            "Could not write the file: no space\nAn unfinished file may be left at the destination. Delete it by hand.",
            ExportText.summary(stuck),
        )

        val folder = ExportResult(ExportKind.FOLDER, filesSaved = 4, bytesSaved = 4096, cancelled = true)
        assertEquals(
            "Stopped after 4 files (4.0 KB).\nThe files already copied stay in the folder. The one in progress was removed.",
            ExportText.summary(folder),
        )
        val folderFatal = ExportResult(ExportKind.FOLDER, filesSaved = 1, bytesSaved = 1, fatal = "no space")
        assertEquals("Stopped early", ExportText.title(folderFatal))
    }

    @Test
    fun `bulk delete names what it kept`() {
        assertNull(ExportText.deleteProblems(emptyList(), emptyList()))
        assertEquals(
            "Kept (mount point or read-only folder): skills\nCould not delete: a, b",
            ExportText.deleteProblems(listOf("skills"), listOf("a", "b")),
        )
        assertEquals(
            "Could not delete: 1, 2, 3, 4, 5, +2 more",
            ExportText.deleteProblems(emptyList(), listOf("1", "2", "3", "4", "5", "6", "7")),
        )
    }

    @Test
    fun `how a selection is shared`() {
        assertEquals(ShareRoute.NONE, ShareRoute.of(0, 0))
        assertEquals(ShareRoute.SINGLE, ShareRoute.of(1, 0))
        assertEquals(ShareRoute.MULTIPLE, ShareRoute.of(2, 0))
        assertEquals(ShareRoute.MULTIPLE, ShareRoute.of(ShareRoute.MAX_DIRECT_FILES, 0))
        assertEquals(ShareRoute.ZIP, ShareRoute.of(ShareRoute.MAX_DIRECT_FILES + 1, 0))
        assertEquals(ShareRoute.ZIP, ShareRoute.of(1, 1))
        assertEquals(ShareRoute.ZIP, ShareRoute.of(0, 1))
    }

    // -------------------------------------------------------- source guards

    @Test
    fun `selection closes before the browser on system back`() {
        val src = ProductionSources.read("ui/sandbox/FileBrowserScreen.kt")
        val browserBack = src.indexOf("BackHandler(enabled = true, onBack = handleBack)")
        val selectionBack = src.indexOf("BackHandler(enabled = selection.active) { viewModel.clearSelection() }")
        assertTrue(browserBack >= 0)
        // Later registration wins, so the selection handler must come second.
        assertTrue(selectionBack > browserBack)
    }

    @Test
    fun `every destination removes what it could not finish`() {
        val src = ProductionSources.read("ui/sandbox/FileExporter.kt")
        for (name in listOf("fun saveFile(", "fun saveZip(", "fun saveTree(")) {
            val start = src.indexOf(name)
            assertTrue(name, start >= 0)
            val next = src.indexOf("\n    fun ", start + 1)
            val body = if (next > start) src.substring(start, next) else src.substring(start)
            assertTrue("$name discards an unfinished document", body.contains("discard(resolver, "))
            assertTrue("$name streams", body.contains("FileExportIo.copy(") || body.contains("FileExportIo.writeZip("))
            assertFalse("$name never reads a whole file into memory", body.contains("readBytes()"))
        }
        // No storage permission is added for this: everything goes through the system picker.
        assertFalse(src.contains("WRITE_EXTERNAL_STORAGE"))
        assertFalse(src.contains("MANAGE_EXTERNAL_STORAGE"))
    }

    @Test
    fun `the pickers are launched through the safe launcher`() {
        val src = ProductionSources.read("ui/sandbox/FileBrowserScreen.kt")
        assertTrue(src.contains("saveDocumentLauncher.safeLaunchPicker("))
        assertTrue(src.contains("saveFolderLauncher.safeLaunchPicker("))
        assertFalse(src.contains("saveDocumentLauncher.launch("))
        assertFalse(src.contains("saveFolderLauncher.launch("))
    }
}
