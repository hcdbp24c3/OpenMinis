package com.openminis.app.plugins

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** [T-coding-m14-plugins] Unpacking and copying never write outside the target folder. */
class PluginArchiveTest {

    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("plugin-archive-test").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun zip(entries: List<Pair<String, String>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = ZipOutputStream(bytes)
        for (e in entries) {
            out.putNextEntry(ZipEntry(e.first))
            if (!e.first.endsWith("/")) out.write(e.second.toByteArray(Charsets.UTF_8))
            out.closeEntry()
        }
        out.close()
        return bytes.toByteArray()
    }

    private fun write(rel: String, text: String, base: File = tmp): File {
        val f = File(base, rel)
        f.parentFile?.mkdirs()
        f.writeText(text)
        return f
    }

    @Test
    fun unsafeEntryPathsAreNamed() {
        assertNull(PluginArchive.entryPathError("skills/a/SKILL.md"))
        assertNull(PluginArchive.entryPathError("skills/"))
        assertNull(PluginArchive.entryPathError(".claude-plugin/plugin.json"))
        assertNotNull(PluginArchive.entryPathError(null))
        assertNotNull(PluginArchive.entryPathError(""))
        assertNotNull(PluginArchive.entryPathError("../evil"))
        assertNotNull(PluginArchive.entryPathError("a/../../evil"))
        assertNotNull(PluginArchive.entryPathError("a/./b"))
        assertNotNull(PluginArchive.entryPathError("/etc/passwd"))
        assertNotNull(PluginArchive.entryPathError("C:/x"))
        assertNotNull(PluginArchive.entryPathError("a\\b"))
        assertNotNull(PluginArchive.entryPathError("~/x"))
        assertNotNull(PluginArchive.entryPathError("a//b"))
        assertNotNull(PluginArchive.entryPathError("a/b\u0000c"))
        assertNotNull(PluginArchive.entryPathError("a/b\nc"))
        assertNotNull(PluginArchive.entryPathError("x".repeat(PluginArchive.MAX_SEGMENT_CHARS + 1)))
        val deep = (0..PluginArchive.MAX_DEPTH).joinToString("/") { "d" }
        assertNotNull(PluginArchive.entryPathError(deep))
    }

    @Test
    fun aNormalZipUnpacks() {
        val dest = File(tmp, "out")
        val bytes = zip(
            listOf(
                Pair("repo-main/", ""),
                Pair("repo-main/plugin.json", "{}"),
                Pair("repo-main/skills/a/SKILL.md", "hello"),
                Pair("repo-main/.git/config", "x"),
                Pair("repo-main/node_modules/m/index.js", "x"),
            ),
        )
        val summary = PluginArchive.extractZip(ByteArrayInputStream(bytes), dest)
        assertEquals(2, summary.files)
        assertEquals(2, summary.skipped)
        assertEquals("hello", File(dest, "repo-main/skills/a/SKILL.md").readText())
        assertFalse(File(dest, "repo-main/.git").exists())
        assertFalse(File(dest, "repo-main/node_modules").exists())
    }

    @Test
    fun zipSlipIsRefusedAndNothingLandsOutside() {
        val dest = File(tmp, "out")
        for (name in listOf("../evil.txt", "a/../../evil.txt", "/abs/evil.txt", "a\\..\\evil.txt")) {
            val bytes = zip(listOf(Pair("ok.txt", "fine"), Pair(name, "bad")))
            try {
                PluginArchive.extractZip(ByteArrayInputStream(bytes), dest)
                fail("must refuse $name")
            } catch (e: PluginException) {
                assertTrue(e.message.orEmpty().contains("unsafe path"))
            }
            dest.deleteRecursively()
        }
        assertFalse(File(tmp, "evil.txt").exists())
        assertFalse(File(tmp.parentFile, "evil.txt").exists())
    }

    @Test
    fun anEmptyOrBrokenArchiveIsRefused() {
        try {
            PluginArchive.extractZip(ByteArrayInputStream("this is not a zip".toByteArray()), File(tmp, "a"))
            fail("not a zip")
        } catch (e: PluginException) {
            assertTrue(e.message.orEmpty().contains("not a zip"))
        }
        try {
            PluginArchive.extractZip(ByteArrayInputStream(zip(listOf(Pair("only-dir/", "")))), File(tmp, "b"))
            fail("no files")
        } catch (_: PluginException) {
        }
    }

    @Test
    fun aDuplicateEntryIsRefused() {
        val bytes = zip(listOf(Pair("a/x.txt", "1"), Pair("a/./x.txt", "2")))
        try {
            PluginArchive.extractZip(ByteArrayInputStream(bytes), File(tmp, "out"))
            fail("must refuse")
        } catch (_: PluginException) {
        }
    }

    @Test
    fun copyFolderRefusesSymbolicLinks() {
        val src = File(tmp, "src")
        write("skills/a/SKILL.md", "hello", src)
        val secret = write("secret.txt", "s3cret")
        val link = File(src, "skills/a/link.txt")
        val made = try {
            Files.createSymbolicLink(link.toPath(), secret.toPath())
            true
        } catch (_: Exception) {
            false
        }
        if (!made) return // a file system without links: nothing to prove here
        try {
            PluginArchive.copyFolder(src, File(tmp, "dest"))
            fail("must refuse the link")
        } catch (e: PluginException) {
            assertTrue(e.message.orEmpty().contains("symbolic link"))
        }
    }

    @Test
    fun copyFolderCopiesAndSkipsVcsFolders() {
        val src = File(tmp, "src")
        write("plugin.json", "{}", src)
        write("skills/a/SKILL.md", "hello", src)
        write(".git/HEAD", "ref", src)
        val dest = File(tmp, "dest")
        val summary = PluginArchive.copyFolder(src, dest)
        assertEquals(2, summary.files)
        assertEquals(1, summary.skipped)
        assertTrue(File(dest, "skills/a/SKILL.md").isFile)
        assertFalse(File(dest, ".git").exists())
        assertEquals(listOf("plugin.json", "skills/a/SKILL.md"), PluginArchive.listFiles(dest))
    }

    @Test
    fun locateRootSkipsTheRepositoryWrapper() {
        val unpacked = File(tmp, "x")
        write("repo-main/plugin.json", "{}", unpacked)
        write("repo-main/plugins/inner/SKILL.md", "x", unpacked)
        assertEquals("repo-main", PluginArchive.locateRoot(unpacked, "").name)
        assertEquals("inner", PluginArchive.locateRoot(unpacked, "plugins/inner").name)
        try {
            PluginArchive.locateRoot(unpacked, "missing")
            fail("missing sub-folder")
        } catch (_: PluginException) {
        }
        try {
            PluginArchive.locateRoot(unpacked, "../..")
            fail("escaping sub-folder")
        } catch (_: PluginException) {
        }
        val flat = File(tmp, "flat")
        write("SKILL.md", "x", flat)
        assertEquals(flat.canonicalPath, PluginArchive.locateRoot(flat, "").canonicalPath)
    }

    @Test
    fun contentHashFollowsContentNotLocation() {
        val a = File(tmp, "a")
        val b = File(tmp, "b")
        write("x/1.txt", "one", a)
        write("2.txt", "two", a)
        write("2.txt", "two", b)
        write("x/1.txt", "one", b)
        val ha = PluginArchive.contentHash(a)
        assertEquals(64, ha.length)
        assertEquals(ha, PluginArchive.contentHash(b))
        write("2.txt", "TWO", b)
        assertNotEquals(ha, PluginArchive.contentHash(b))
    }

    @Test
    fun resolveInsideStaysInside() {
        val base = File(tmp, "base")
        base.mkdirs()
        assertTrue(PluginArchive.resolveInside(base, "a/b.txt").path.startsWith(base.canonicalPath))
        try {
            PluginArchive.resolveInside(base, "../x")
            fail("must refuse")
        } catch (_: PluginException) {
        }
    }

    @Test
    fun readTextRefusesBigAndBinaryFiles() {
        val small = write("s.txt", "abc")
        assertEquals("abc", PluginArchive.readText(small, 10L))
        assertNull(PluginArchive.readText(small, 2L))
        val binary = write("b.bin", "a\u0000b")
        assertNull(PluginArchive.readText(binary, 100L))
        assertNull(PluginArchive.readText(File(tmp, "missing"), 100L))
    }
}
