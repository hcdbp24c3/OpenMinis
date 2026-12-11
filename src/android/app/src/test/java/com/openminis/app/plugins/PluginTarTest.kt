package com.openminis.app.plugins

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

/** [T-coding-m15-plugins] The .tgz reader: what it unpacks and what it refuses. */
class PluginTarTest {

    private lateinit var tmp: File
    private lateinit var outside: File

    @Before
    fun setUp() {
        val base = Files.createTempDirectory("plugintar").toFile()
        tmp = File(base, "dest")
        outside = File(base, "outside.txt")
    }

    @After
    fun tearDown() {
        tmp.parentFile?.deleteRecursively()
    }

    // ------------------------------------------------------ building a tar

    private fun put(header: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        System.arraycopy(bytes, 0, header, offset, bytes.size)
    }

    private fun octal(value: Long, width: Int): String {
        var s = java.lang.Long.toOctalString(value)
        while (s.length < width - 1) s = "0$s"
        return s
    }

    /** One 512-byte header. [name] must fit the 100-byte field unless [prefix] carries the rest. */
    private fun header(name: String, size: Long, type: Char, prefix: String = "", ustar: Boolean = true, link: String = ""): ByteArray {
        val h = ByteArray(512)
        put(h, 0, name)
        put(h, 100, "0000644")
        put(h, 108, "0000000")
        put(h, 116, "0000000")
        put(h, 124, octal(size, 12))
        put(h, 136, "00000000000")
        for (i in 148..155) h[i] = ' '.code.toByte()
        h[156] = type.code.toByte()
        put(h, 157, link)
        if (ustar) {
            put(h, 257, "ustar")
            h[262] = 0
            put(h, 263, "00")
            put(h, 345, prefix)
        }
        var sum = 0
        for (b in h) sum += (b.toInt() and 0xff)
        put(h, 148, octal(sum.toLong(), 7))
        h[154] = 0
        h[155] = ' '.code.toByte()
        return h
    }

    private class Tar {
        val out = ByteArrayOutputStream()
    }

    private fun Tar.entry(header: ByteArray, data: ByteArray = ByteArray(0)) {
        out.write(header)
        out.write(data)
        val pad = (512 - (data.size % 512)) % 512
        out.write(ByteArray(pad))
    }

    private fun Tar.file(name: String, text: String, prefix: String = "", ustar: Boolean = true) {
        val data = text.toByteArray(Charsets.UTF_8)
        entry(header(name, data.size.toLong(), '0', prefix, ustar), data)
    }

    private fun Tar.dir(name: String) {
        entry(header(name, 0, '5'))
    }

    private fun Tar.bytes(): ByteArray {
        val all = ByteArrayOutputStream()
        all.write(out.toByteArray())
        all.write(ByteArray(1024))
        return all.toByteArray()
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(bytes) }
        return bos.toByteArray()
    }

    private fun extract(tar: Tar): PluginArchive.Summary = PluginTar.extractTar(ByteArrayInputStream(tar.bytes()), tmp)

    private fun refused(tar: Tar): String {
        try {
            extract(tar)
        } catch (e: PluginException) {
            return e.message ?: ""
        }
        fail("expected the archive to be refused")
        return ""
    }

    // ------------------------------------------------------------- reading

    @Test
    fun anNpmStyleTarballUnpacks() {
        val tar = Tar()
        tar.dir("package/")
        tar.file("package/package.json", "{\"name\":\"x\"}")
        tar.dir("package/skills/")
        tar.file("package/skills/a/SKILL.md", "hello skill")
        tar.file("package/empty.txt", "")
        val summary = PluginTar.extractTarGz(ByteArrayInputStream(gzip(tar.bytes())), tmp)
        assertEquals(3, summary.files)
        assertEquals("{\"name\":\"x\"}", File(tmp, "package/package.json").readText())
        assertEquals("hello skill", File(tmp, "package/skills/a/SKILL.md").readText())
        assertTrue(File(tmp, "package/empty.txt").isFile)
        assertEquals(0L, File(tmp, "package/empty.txt").length())
        // The single wrapper folder is found like a repository archive's.
        assertEquals("package", PluginArchive.locateRoot(tmp, "").name)
    }

    @Test
    fun aFileSpanningSeveralBlocksKeepsItsBytes() {
        val text = StringBuilder()
        for (i in 0 until 300) text.append("line ").append(i).append('\n')
        val tar = Tar()
        tar.file("package/big.txt", text.toString())
        tar.file("package/after.txt", "after")
        extract(tar)
        assertEquals(text.toString(), File(tmp, "package/big.txt").readText())
        assertEquals("after", File(tmp, "package/after.txt").readText())
    }

    @Test
    fun ustarPrefixOldHeadersAndLeadingDotSlash() {
        val tar = Tar()
        tar.file("deep/file.md", "with prefix", prefix = "package/skills")
        tar.file("./package/old.txt", "old style", ustar = false)
        extract(tar)
        assertEquals("with prefix", File(tmp, "package/skills/deep/file.md").readText())
        assertEquals("old style", File(tmp, "package/old.txt").readText())
    }

    private fun paxRecord(key: String, value: String): String {
        val body = " $key=$value\n"
        var length = body.length + 1
        while ((length.toString() + body).length != length) length = (length.toString() + body).length
        return length.toString() + body
    }

    @Test
    fun paxAndGnuLongNames() {
        val longPath = "package/skills/" + "a-rather-long-folder-name/".repeat(4) + "SKILL.md"
        assertTrue(longPath.length > 100)
        val tar = Tar()
        val pax = paxRecord("path", longPath).toByteArray(Charsets.UTF_8)
        tar.entry(header("PaxHeader/SKILL.md", pax.size.toLong(), 'x'), pax)
        tar.file("package/skills/truncated-name", "pax body")
        val gnuPath = "package/commands/" + "b-rather-long-folder-name/".repeat(4) + "cmd.md"
        val gnu = (gnuPath + "\u0000").toByteArray(Charsets.UTF_8)
        tar.entry(header("././@LongLink", gnu.size.toLong(), 'L'), gnu)
        tar.file("package/commands/truncated", "gnu body")
        tar.file("package/plain.txt", "plain")
        extract(tar)
        assertEquals("pax body", File(tmp, longPath).readText())
        assertEquals("gnu body", File(tmp, gnuPath).readText())
        assertEquals("the override applies to one entry only", "plain", File(tmp, "package/plain.txt").readText())
        assertFalse(File(tmp, "package/skills/truncated-name").exists())
    }

    @Test
    fun nodeModulesAndGitAreSkipped() {
        val tar = Tar()
        tar.file("package/SKILL.md", "skill")
        tar.file("package/node_modules/dep/index.js", "module.exports = 1")
        tar.file("package/.git/config", "[core]")
        val summary = extract(tar)
        assertEquals(1, summary.files)
        assertEquals(2, summary.skipped)
        assertFalse(File(tmp, "package/node_modules").exists())
    }

    // ------------------------------------------------------------ refusing

    @Test
    fun pathsThatLeaveTheFolderAreRefused() {
        for (name in listOf("../outside.txt", "package/../../outside.txt", "/tmp/outside.txt", "package\\evil.txt", "~/x")) {
            tmp.deleteRecursively()
            val tar = Tar()
            tar.file(name, "evil")
            assertTrue(name, refused(tar).contains("unsafe path"))
            assertFalse(outside.exists())
        }
    }

    @Test
    fun aHostilePaxPathIsRefusedToo() {
        val tar = Tar()
        val pax = paxRecord("path", "../outside.txt").toByteArray(Charsets.UTF_8)
        tar.entry(header("PaxHeader/x", pax.size.toLong(), 'x'), pax)
        tar.file("package/innocent.txt", "evil")
        assertTrue(refused(tar).contains("unsafe path"))
        assertFalse(outside.exists())
        assertFalse(File(tmp, "package/innocent.txt").exists())
    }

    @Test
    fun linksDevicesAndUnknownKindsAreRefused() {
        val sym = Tar()
        sym.file("package/ok.txt", "ok")
        sym.entry(header("package/link", 0, '2', link = "/etc/passwd"))
        assertTrue(refused(sym).contains("is a link"))

        tmp.deleteRecursively()
        val hard = Tar()
        hard.entry(header("package/hard", 0, '1', link = "package/ok.txt"))
        assertTrue(refused(hard).contains("is a link"))

        tmp.deleteRecursively()
        val paxLink = Tar()
        val pax = paxRecord("linkpath", "/etc/passwd").toByteArray(Charsets.UTF_8)
        paxLink.entry(header("PaxHeader/x", pax.size.toLong(), 'x'), pax)
        paxLink.file("package/x", "x")
        assertTrue(refused(paxLink).contains("link"))

        tmp.deleteRecursively()
        val device = Tar()
        device.entry(header("package/dev", 0, '3'))
        assertTrue(refused(device).contains("device"))

        tmp.deleteRecursively()
        val odd = Tar()
        odd.entry(header("package/sparse", 0, 'S'))
        assertTrue(refused(odd).contains("unsupported kind"))
    }

    @Test
    fun aLinkIsNeverWrittenThrough() {
        // Even if a link entry were let through, the next entry could not write "through" it:
        // the link entry itself already stops the whole archive, and nothing was created for it.
        val tar = Tar()
        tar.entry(header("package/escape", 0, '2', link = ".."))
        tar.file("package/escape/outside.txt", "evil")
        refused(tar)
        assertFalse(File(tmp, "package/escape").exists())
        assertFalse(outside.exists())
    }

    @Test
    fun duplicatesAreRefused() {
        val tar = Tar()
        tar.file("package/a.txt", "one")
        tar.file("package/a.txt", "two")
        assertTrue(refused(tar).contains("appears twice"))
    }

    @Test
    fun sizeLimitsUseTheDeclaredSizeBeforeWriting() {
        val tar = Tar()
        // Declares more than the per-file limit; no such data follows.
        tar.entry(header("package/huge.bin", PluginArchive.MAX_FILE_BYTES + 1, '0'))
        assertTrue(refused(tar).contains("larger than"))
        assertFalse(File(tmp, "package/huge.bin").exists())
    }

    @Test
    fun tooManyFilesAreRefused() {
        val tar = Tar()
        for (i in 0..PluginArchive.MAX_FILES) tar.file("package/f$i.txt", "")
        assertTrue(refused(tar).contains("more than ${PluginArchive.MAX_FILES} files"))
    }

    @Test
    fun garbageTruncationAndEmptyArchives() {
        try {
            PluginTar.extractTarGz(ByteArrayInputStream("this is not gzip at all".toByteArray()), tmp)
            fail("not gzip")
        } catch (e: PluginException) {
            assertTrue(e.message.orEmpty().contains("not a gzip"))
        }

        tmp.deleteRecursively()
        try {
            PluginTar.extractTarGz(ByteArrayInputStream(gzip(ByteArray(2048) { 7 })), tmp)
            fail("not tar")
        } catch (e: PluginException) {
            assertTrue(e.message.orEmpty().contains("not a package archive"))
        }

        tmp.deleteRecursively()
        val cut = Tar()
        cut.file("package/a.txt", "some text that will be cut")
        val whole = cut.out.toByteArray()
        val shortened = whole.copyOf(512 + 5)
        try {
            PluginTar.extractTarGz(ByteArrayInputStream(gzip(shortened)), tmp)
            fail("cut short")
        } catch (e: PluginException) {
            assertTrue(e.message.orEmpty().contains("cut short"))
        }

        tmp.deleteRecursively()
        val onlyFolders = Tar()
        onlyFolders.dir("package/")
        assertTrue(refused(onlyFolders).contains("empty"))
    }
}
