package com.openminis.app.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

/** [T-coding-m15-plugins] npm names, versions, ranges, the registry document and the checksum. */
class PluginNpmTest {

    private fun refused(block: () -> Unit): String {
        try {
            block()
        } catch (e: PluginException) {
            return e.message ?: ""
        }
        fail("expected a PluginException")
        return ""
    }

    // ---------------------------------------------------------------- spec

    @Test
    fun plainAndScopedNames() {
        val a = PluginNpm.parseSpec("my-plugin")
        assertEquals("my-plugin", a.name)
        assertEquals("", a.wanted)
        assertEquals("my-plugin", a.label)

        val b = PluginNpm.parseSpec("  @acme/tools@1.2.3 ")
        assertEquals("@acme/tools", b.name)
        assertEquals("1.2.3", b.wanted)
        assertEquals("@acme/tools@1.2.3", b.label)
        assertEquals("tools", b.bareName)

        val c = PluginNpm.parseSpec("@acme/tools")
        assertEquals("@acme/tools", c.name)
        assertEquals("", c.wanted)

        assertEquals("beta", PluginNpm.parseSpec("my-plugin@beta").wanted)
        assertEquals("^1.2", PluginNpm.parseSpec("my-plugin@^1.2").wanted)
        assertEquals(">=1 <3", PluginNpm.parseSpec("my-plugin@>=1 <3").wanted)
        assertEquals("latest means no pin", "", PluginNpm.parseSpec("my-plugin@latest").wanted)
    }

    @Test
    fun npmPrefixAndWebsiteLinks() {
        assertEquals("my-plugin", PluginNpm.parseSpec("npm:my-plugin").name)
        val a = PluginNpm.parseSpec("https://www.npmjs.com/package/@acme/tools")
        assertEquals("@acme/tools", a.name)
        val b = PluginNpm.parseSpec("https://www.npmjs.com/package/my-plugin/v/2.0.1")
        assertEquals("my-plugin", b.name)
        assertEquals("2.0.1", b.wanted)
    }

    @Test
    fun badSpecsAreRefused() {
        refused { PluginNpm.parseSpec("") }
        refused { PluginNpm.parseSpec("My-Plugin") }
        refused { PluginNpm.parseSpec("my plugin") }
        refused { PluginNpm.parseSpec("../evil") }
        refused { PluginNpm.parseSpec("/etc/passwd") }
        refused { PluginNpm.parseSpec("git@github.com:owner/repo.git") }
        refused { PluginNpm.parseSpec("https://example.com/pkg.tgz") }
        refused { PluginNpm.parseSpec("file:../pkg") }
        refused { PluginNpm.parseSpec("@acme") }
        refused { PluginNpm.parseSpec("@acme/") }
        refused { PluginNpm.parseSpec("my-plugin@1.0.0;rm") }
        refused { PluginNpm.parseSpec("my-plugin@\$(id)") }
    }

    @Test
    fun registryAddress() {
        assertEquals(PluginNpm.DEFAULT_REGISTRY, PluginNpm.registryOrDefault(""))
        assertEquals(PluginNpm.DEFAULT_REGISTRY, PluginNpm.registryOrDefault(null))
        assertEquals("https://npm.example.com/base", PluginNpm.registryOrDefault("https://npm.example.com/base/"))
        refused { PluginNpm.registryOrDefault("http://npm.example.com") }
        refused { PluginNpm.registryOrDefault("https://user:secret@npm.example.com") }
        refused { PluginNpm.registryOrDefault("https://localhost") }
        refused { PluginNpm.registryOrDefault("https://10.0.0.1") }
        assertEquals("https://registry.npmjs.org/my-plugin", PluginNpm.metadataUrl(PluginNpm.DEFAULT_REGISTRY, "my-plugin"))
        assertEquals("https://registry.npmjs.org/@acme%2Ftools", PluginNpm.metadataUrl("https://registry.npmjs.org/", "@acme/tools"))
    }

    // -------------------------------------------------------------- semver

    private fun v(text: String): PluginNpm.Version {
        val parsed = PluginNpm.parseVersion(text)
        assertNotNull("version $text should parse", parsed)
        return parsed!!
    }

    @Test
    fun versionsParse() {
        assertEquals("1.2.3", v("1.2.3").toString())
        assertEquals("1.2.3", v("v1.2.3").toString())
        assertEquals("1.2.3-beta.1", v("1.2.3-beta.1+build.5").toString())
        assertNull(PluginNpm.parseVersion("1.2"))
        assertNull(PluginNpm.parseVersion("1.2.x"))
        assertNull(PluginNpm.parseVersion("latest"))
        assertNull(PluginNpm.parseVersion("1.2.3-"))
        assertNull(PluginNpm.parseVersion(""))
    }

    @Test
    fun versionsOrderLikeSemver() {
        val ordered = listOf(
            "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta", "1.0.0-beta.2", "1.0.0-beta.11",
            "1.0.0-rc.1", "1.0.0", "1.0.1", "1.2.0", "1.10.0", "2.0.0",
        )
        for (i in 0 until ordered.size - 1) {
            assertTrue(ordered[i] + " < " + ordered[i + 1], v(ordered[i]) < v(ordered[i + 1]))
            assertTrue(ordered[i + 1] + " > " + ordered[i], v(ordered[i + 1]) > v(ordered[i]))
        }
        assertEquals(0, v("1.2.3").compareTo(v("1.2.3+other")))
    }

    private fun inRange(version: String, range: String): Boolean = PluginNpm.satisfies(v(version), range)

    @Test
    fun caretTildeAndComparators() {
        assertTrue(inRange("1.2.3", "^1.2.3"))
        assertTrue(inRange("1.9.0", "^1.2.3"))
        assertFalse(inRange("2.0.0", "^1.2.3"))
        assertFalse(inRange("1.2.2", "^1.2.3"))
        assertTrue(inRange("0.2.9", "^0.2.3"))
        assertFalse(inRange("0.3.0", "^0.2.3"))
        assertTrue(inRange("0.0.3", "^0.0.3"))
        assertFalse(inRange("0.0.4", "^0.0.3"))
        assertTrue(inRange("1.5.0", "^1"))
        assertTrue(inRange("0.9.0", "^0"))
        assertFalse(inRange("1.0.0", "^0"))

        assertTrue(inRange("1.2.9", "~1.2.3"))
        assertFalse(inRange("1.3.0", "~1.2.3"))
        assertTrue(inRange("1.9.9", "~1"))
        assertFalse(inRange("2.0.0", "~1"))

        assertTrue(inRange("2.0.0", ">=1.2.3"))
        assertFalse(inRange("1.2.3", ">1.2.3"))
        assertTrue(inRange("1.2.4", ">1.2.3"))
        assertTrue(inRange("1.2.3", "<=1.2.3"))
        assertFalse(inRange("1.2.3", "<1.2.3"))
        assertTrue(inRange("1.5.0", ">=1.2.0 <2.0.0"))
        assertFalse(inRange("2.0.0", ">=1.2.0 <2.0.0"))
        assertTrue(inRange("1.5.0", ">= 1.2.0 < 2.0.0"))
        assertTrue(inRange("1.2.3", "=1.2.3"))
        assertTrue(inRange("1.2.3", "1.2.3"))
        assertFalse(inRange("1.2.4", "1.2.3"))
    }

    @Test
    fun wildcardsHyphensAndAlternatives() {
        assertTrue(inRange("1.4.2", "1.x"))
        assertFalse(inRange("2.0.0", "1.x"))
        assertTrue(inRange("1.2.7", "1.2.x"))
        assertFalse(inRange("1.3.0", "1.2.x"))
        assertTrue(inRange("1.2.7", "1.2"))
        assertTrue(inRange("9.9.9", "*"))
        assertTrue(inRange("9.9.9", ""))
        assertTrue(inRange("1.5.0", "1.2.3 - 2.3.4"))
        assertTrue(inRange("2.3.4", "1.2.3 - 2.3.4"))
        assertFalse(inRange("2.3.5", "1.2.3 - 2.3.4"))
        assertTrue(inRange("2.3.9", "1.2.3 - 2.3"))
        assertTrue(inRange("3.1.0", "^1.0.0 || ^3.0.0"))
        assertFalse(inRange("2.1.0", "^1.0.0 || ^3.0.0"))
        assertFalse(PluginNpm.isRange("not a range!"))
        assertFalse(PluginNpm.isRange("beta"))
        assertTrue(PluginNpm.isRange("^1.2"))
    }

    @Test
    fun prereleasesOnlyCountWhenTheRangeNamesThem() {
        assertFalse(inRange("1.3.0-beta.1", "^1.2.3"))
        assertFalse(inRange("2.0.0-rc.1", ">=1.0.0"))
        assertTrue(inRange("1.2.3-beta.2", ">=1.2.3-beta.1"))
        assertTrue(inRange("1.2.3-beta.2", "^1.2.3-beta.1"))
        assertFalse(inRange("1.2.4-beta.2", "^1.2.3-beta.1"))
    }

    // ---------------------------------------------------------- version pick

    private val versions = listOf("0.9.0", "1.0.0", "1.1.0", "1.2.0", "2.0.0-beta.1", "2.0.0", "3.0.0-rc.1")
    private val tags = mapOf("latest" to "1.2.0", "next" to "2.0.0", "canary" to "3.0.0-rc.1")

    @Test
    fun noPinMeansTheLatestTagNotTheHighestNumber() {
        assertEquals("1.2.0", PluginNpm.pickVersion(versions, tags, ""))
        assertEquals("highest stable when there is no latest tag", "2.0.0", PluginNpm.pickVersion(versions, emptyMap(), ""))
        assertEquals("only prereleases", "1.0.0-beta.2", PluginNpm.pickVersion(listOf("1.0.0-beta.1", "1.0.0-beta.2"), emptyMap(), ""))
    }

    @Test
    fun exactVersionsAndTags() {
        assertEquals("1.1.0", PluginNpm.pickVersion(versions, tags, "1.1.0"))
        assertEquals("1.1.0", PluginNpm.pickVersion(versions, tags, "v1.1.0"))
        assertEquals("2.0.0", PluginNpm.pickVersion(versions, tags, "next"))
        assertEquals("3.0.0-rc.1", PluginNpm.pickVersion(versions, tags, "canary"))
        assertTrue(refused { PluginNpm.pickVersion(versions, tags, "1.1.5") }.contains("does not exist"))
        assertTrue(refused { PluginNpm.pickVersion(versions, tags, "nightly") }.contains("nightly"))
        refused { PluginNpm.pickVersion(emptyList(), tags, "") }
    }

    @Test
    fun rangesPreferLatestThenTheHighestMatch() {
        assertEquals("latest is inside the range", "1.2.0", PluginNpm.pickVersion(versions, tags, ">=1.0.0"))
        assertEquals("1.2.0", PluginNpm.pickVersion(versions, tags, "^1.0.0"))
        assertEquals("2.0.0", PluginNpm.pickVersion(versions, tags, "^2.0.0"))
        assertEquals("0.9.0", PluginNpm.pickVersion(versions, tags, "<1.0.0"))
        assertEquals("1.1.0", PluginNpm.pickVersion(versions, tags, "~1.1.0"))
        assertEquals("a prerelease is never picked by a plain range", "2.0.0", PluginNpm.pickVersion(versions, tags, ">=2.0.0"))
        assertTrue(refused { PluginNpm.pickVersion(versions, tags, "^5.0.0") }.contains("^5.0.0"))
    }

    // ------------------------------------------------------- registry document

    private fun document(tarball: String): String = """
        {
          "name": "@acme/tools",
          "dist-tags": { "latest": "1.1.0", "beta": "2.0.0-beta.1" },
          "versions": {
            "1.0.0": { "name": "@acme/tools", "version": "1.0.0",
              "dist": { "tarball": "https://registry.example.com/@acme/tools/-/tools-1.0.0.tgz", "shasum": "da39a3ee5e6b4b0d3255bfef95601890afd80709" } },
            "1.1.0": { "name": "@acme/tools", "version": "1.1.0", "deprecated": "use 2.x",
              "dist": { "tarball": "$tarball", "integrity": "sha512-AAAA", "shasum": "da39a3ee5e6b4b0d3255bfef95601890afd80709" } },
            "2.0.0-beta.1": { "name": "@acme/tools", "version": "2.0.0-beta.1",
              "dist": { "tarball": "https://registry.example.com/@acme/tools/-/tools-2.0.0-beta.1.tgz" } }
          }
        }
    """.trimIndent()

    @Test
    fun theRegistryDocumentIsRead() {
        val good = document("https://registry.example.com/@acme/tools/-/tools-1.1.0.tgz")
        val latest = PluginNpm.resolve(good, PluginNpm.parseSpec("@acme/tools"))
        assertEquals("1.1.0", latest.version)
        assertEquals("https://registry.example.com/@acme/tools/-/tools-1.1.0.tgz", latest.tarball)
        assertEquals("sha512-AAAA", latest.integrity)
        assertEquals("use 2.x", latest.deprecated)

        assertEquals("1.0.0", PluginNpm.resolve(good, PluginNpm.parseSpec("@acme/tools@1.0.0")).version)
        assertEquals("2.0.0-beta.1", PluginNpm.resolve(good, PluginNpm.parseSpec("@acme/tools@beta")).version)
        assertEquals("1.1.0", PluginNpm.resolve(good, PluginNpm.parseSpec("@acme/tools@^1.0.0")).version)
    }

    @Test
    fun aBadRegistryAnswerIsRefused() {
        val good = document("https://registry.example.com/@acme/tools/-/tools-1.1.0.tgz")
        assertTrue(refused { PluginNpm.resolve(good, PluginNpm.parseSpec("other-package")) }.contains("different package"))
        refused { PluginNpm.resolve("<html>", PluginNpm.parseSpec("@acme/tools")) }
        refused { PluginNpm.resolve("{}", PluginNpm.parseSpec("@acme/tools")) }
        // The download link must be a plain https link.
        refused { PluginNpm.resolve(document("http://registry.example.com/t.tgz"), PluginNpm.parseSpec("@acme/tools")) }
        refused { PluginNpm.resolve(document("https://user:token@registry.example.com/t.tgz"), PluginNpm.parseSpec("@acme/tools")) }
        refused { PluginNpm.resolve(document("file:///data/t.tgz"), PluginNpm.parseSpec("@acme/tools")) }
        refused { PluginNpm.resolve(document("https://localhost/t.tgz"), PluginNpm.parseSpec("@acme/tools")) }
    }

    // ------------------------------------------------------------- checksum

    private fun tempFile(bytes: ByteArray): File {
        val f = Files.createTempFile("npm", ".tgz").toFile()
        f.writeBytes(bytes)
        f.deleteOnExit()
        return f
    }

    private fun sri(algorithm: String, name: String, bytes: ByteArray): String =
        name + "-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance(algorithm).digest(bytes))

    private fun sha1Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-1").digest(bytes)
        val sb = StringBuilder()
        for (b in d) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    @Test
    fun aMatchingIntegrityPasses() {
        val bytes = "package bytes".toByteArray()
        val f = tempFile(bytes)
        assertEquals("SHA-512", PluginNpm.verify(f, sri("SHA-512", "sha512", bytes), ""))
        assertEquals("SHA-256", PluginNpm.verify(f, sri("SHA-256", "sha256", bytes), ""))
        assertEquals("SHA-1", PluginNpm.verify(f, "", sha1Hex(bytes)))
        assertEquals("SHA-1", PluginNpm.verify(f, null, sha1Hex(bytes).uppercase()))
    }

    @Test
    fun theStrongestHashDecides() {
        val bytes = "package bytes".toByteArray()
        val other = "something else".toByteArray()
        val f = tempFile(bytes)
        // sha512 is right, the weaker ones are wrong: only sha512 is looked at.
        assertEquals("SHA-512", PluginNpm.verify(f, sri("SHA-1", "sha1", other) + " " + sri("SHA-512", "sha512", bytes), sha1Hex(other)))
        // sha512 is wrong, sha1 is right: it must still fail.
        assertTrue(refused { PluginNpm.verify(f, sri("SHA-512", "sha512", other), sha1Hex(bytes)) }.contains("does not match"))
        // Two sha512 values: either may match.
        assertEquals("SHA-512", PluginNpm.verify(f, sri("SHA-512", "sha512", other) + " " + sri("SHA-512", "sha512", bytes), ""))
    }

    @Test
    fun aWrongOrMissingChecksumFails() {
        val bytes = "package bytes".toByteArray()
        val f = tempFile(bytes)
        assertTrue(refused { PluginNpm.verify(f, sri("SHA-512", "sha512", "tampered".toByteArray()), "") }.contains("does not match"))
        assertTrue(refused { PluginNpm.verify(f, "", sha1Hex("tampered".toByteArray())) }.contains("does not match"))
        assertTrue(refused { PluginNpm.verify(f, "", "") }.contains("no checksum"))
        assertTrue(refused { PluginNpm.verify(f, "md5-AAAA", "xyz") }.contains("no checksum"))
        // A truncated sha512 is not a sha512: with nothing else to check against, the download is refused.
        assertTrue(refused { PluginNpm.verify(f, "sha512-AAAA", "") }.contains("no checksum"))
        assertNull(PluginNpm.checksum("sha512-!!!not-base64!!!", null))
    }

    // --------------------------------------------------------- package.json

    @Test
    fun packageJsonIsOnlyReadAsData() {
        val info = PluginNpm.packageInfo(
            """{ "name": "@acme/tools", "version": "1.4.0", "description": "Release helpers",
                 "author": "Ada Example <ada@example.com> (https://example.com)", "homepage": "https://example.com/tools",
                 "dependencies": { "left-pad": "^1.0.0", "chalk": "5" },
                 "scripts": { "postinstall": "node setup.js", "test": "jest", "preinstall": "echo hi" } }""",
        )
        assertNotNull(info)
        assertEquals("@acme/tools", info!!.name)
        assertEquals("1.4.0", info.version)
        assertEquals("Ada Example", info.author)
        assertEquals(2, info.dependencies)
        assertEquals(listOf("preinstall", "postinstall"), info.installScripts)
        assertNull(PluginNpm.packageInfo("not json"))
        assertNull(PluginNpm.packageInfo(null))
    }

    private fun tempDir(): File = Files.createTempDirectory("npmbundle").toFile()

    @Test
    fun anNpmPackageWithoutAManifestIsNamedByItsPackageJson() {
        val dir = tempDir()
        try {
            File(dir, "package.json").writeText(
                """{ "name": "@acme/release-tools", "version": "1.4.0", "description": "Release helpers", "author": {"name": "Ada"},
                     "dependencies": {"left-pad": "1"}, "scripts": {"postinstall": "node x.js"} }""",
            )
            File(dir, "skills/changelog").mkdirs()
            File(dir, "skills/changelog/SKILL.md").writeText("---\nname: changelog\ndescription: Write a changelog\n---\nDo the thing.\n")

            val npm = PluginBundle.read(dir, "release-tools", true)
            assertEquals("acme-release-tools", npm.manifest.id)
            assertEquals("@acme/release-tools", npm.manifest.name)
            assertEquals("1.4.0", npm.manifest.version)
            assertEquals("Release helpers", npm.manifest.description)
            assertEquals("Ada", npm.manifest.author)
            assertEquals(1, npm.skills.size)
            assertTrue(npm.notes.any { it.contains("not installed") })
            assertTrue(npm.notes.any { it.contains("never run") && it.contains("postinstall") })

            // The same folder from a repository keeps the name it always had; only the gaps are filled.
            val repo = PluginBundle.read(dir, "release-tools")
            assertEquals("release-tools", repo.manifest.id)
            assertEquals("1.4.0", repo.manifest.version)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aPluginManifestStillWinsOverPackageJson() {
        val dir = tempDir()
        try {
            File(dir, "package.json").writeText("""{ "name": "@acme/release-tools", "version": "9.9.9", "description": "from package.json" }""")
            File(dir, "plugin.json").writeText("""{ "id": "release-tools", "name": "Release Tools", "version": "1.0.0" }""")
            File(dir, "skills/changelog").mkdirs()
            File(dir, "skills/changelog/SKILL.md").writeText("---\nname: changelog\ndescription: Write a changelog\n---\nDo the thing.\n")
            val c = PluginBundle.read(dir, "x", true)
            assertEquals("release-tools", c.manifest.id)
            assertEquals("Release Tools", c.manifest.name)
            assertEquals("1.0.0", c.manifest.version)
            assertEquals("from package.json", c.manifest.description)
        } finally {
            dir.deleteRecursively()
        }
    }
}
