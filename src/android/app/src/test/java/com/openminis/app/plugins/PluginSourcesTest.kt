package com.openminis.app.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** [T-coding-m14-plugins] What the Install box accepts, and the archive links it turns into. */
class PluginSourcesTest {

    private fun refused(input: String?) {
        try {
            PluginSources.parse(input)
            fail("must refuse: $input")
        } catch (_: PluginException) {
        }
    }

    @Test
    fun githubShorthand() {
        val r = PluginSources.parse("owner/repo")
        assertEquals("https://github.com/owner/repo", r.label)
        assertEquals(listOf("https://codeload.github.com/owner/repo/zip/HEAD"), r.candidates)
        assertEquals("", r.subdir)
        assertEquals("repo", r.fallbackName)

        val withRef = PluginSources.parse("owner/repo@v1.2.0")
        assertEquals("https://github.com/owner/repo@v1.2.0", withRef.label)
        assertEquals(listOf("https://codeload.github.com/owner/repo/zip/v1.2.0"), withRef.candidates)

        val withSub = PluginSources.parse("owner/repo/plugins/one")
        assertEquals("plugins/one", withSub.subdir)
        assertEquals("https://github.com/owner/repo", withSub.label)
    }

    @Test
    fun githubLinks() {
        val plain = PluginSources.parse("https://github.com/Owner/Repo.git")
        assertEquals("https://github.com/Owner/Repo", plain.label)
        assertEquals(listOf("https://codeload.github.com/Owner/Repo/zip/HEAD"), plain.candidates)

        val tree = PluginSources.parse("https://github.com/o/r/tree/dev/plugins/x?tab=readme")
        assertEquals("https://github.com/o/r@dev", tree.label)
        assertEquals(listOf("https://codeload.github.com/o/r/zip/dev"), tree.candidates)
        assertEquals("plugins/x", tree.subdir)

        val hash = PluginSources.parse("https://github.com/o/r#sub/dir")
        assertEquals("sub/dir", hash.subdir)
    }

    @Test
    fun aStoredLabelParsesBackToTheSameSource() {
        for (input in listOf("owner/repo", "owner/repo@dev", "https://github.com/o/r/tree/dev/plugins/x", "https://gitlab.com/g/sub/p", "https://codeberg.org/o/r")) {
            val first = PluginSources.parse(input)
            val again = PluginSources.parse(PluginSources.updateInput(first.label, first.subdir))
            assertEquals(input, first.label, again.label)
            assertEquals(input, first.candidates, again.candidates)
            assertEquals(input, first.subdir, again.subdir)
        }
    }

    @Test
    fun gitlabAndGiteaLinks() {
        val gl = PluginSources.parse("https://gitlab.com/group/sub/project")
        assertEquals(listOf("https://gitlab.com/group/sub/project/-/archive/HEAD/project-HEAD.zip"), gl.candidates)
        val glTree = PluginSources.parse("https://gitlab.com/g/p/-/tree/main/dir")
        assertEquals(listOf("https://gitlab.com/g/p/-/archive/main/p-main.zip"), glTree.candidates)
        assertEquals("dir", glTree.subdir)

        val gitea = PluginSources.parse("https://codeberg.org/o/r")
        assertEquals(
            listOf("https://codeberg.org/o/r/archive/main.zip", "https://codeberg.org/o/r/archive/master.zip"),
            gitea.candidates,
        )
        val giteaBranch = PluginSources.parse("https://git.example.org:3000/o/r/src/branch/dev/sub")
        assertEquals(listOf("https://git.example.org:3000/o/r/archive/dev.zip"), giteaBranch.candidates)
        assertEquals("sub", giteaBranch.subdir)
    }

    @Test
    fun directZipLink() {
        val r = PluginSources.parse("https://example.org/files/My-Plugin.zip")
        assertEquals(listOf("https://example.org/files/My-Plugin.zip"), r.candidates)
        assertEquals("My-Plugin", r.fallbackName)
    }

    @Test
    fun unsafeOrUnsupportedInputIsRefused() {
        refused(null)
        refused("")
        refused("   ")
        refused("justoneword")
        refused("http://github.com/o/r")
        refused("ftp://example.org/x.zip")
        refused("file:///sdcard/x.zip")
        refused("git@github.com:o/r.git")
        refused("https://user:token@github.com/o/r")
        refused("https://token@example.org/x.zip")
        refused("https://github.com/o")
        refused("https://localhost/o/r")
        refused("https://github.com/o/r/tree/../../x")
        refused("owner/repo@../x")
        refused("owner/repo#../../etc")
        refused("https://example.org/a b.zip")
        refused("o/r x")
        refused("https://example.org:99999/o/r")
        refused("x".repeat(600))
    }

    @Test
    fun everyCandidateIsHttps() {
        for (input in listOf("o/r", "https://gitlab.com/g/p", "https://codeberg.org/o/r", "https://example.org/x.zip")) {
            for (url in PluginSources.parse(input).candidates) assertTrue(url, url.startsWith("https://"))
        }
    }
}
