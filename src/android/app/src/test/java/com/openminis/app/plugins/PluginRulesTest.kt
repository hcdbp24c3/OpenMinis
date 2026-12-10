package com.openminis.app.plugins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m14-plugins] Ids, versions and the SKILL.md metadata reader. */
class PluginRulesTest {

    @Test
    fun idsAreLowerCaseWordsJoinedBySingleDashes() {
        assertNull(PluginRules.idError("release-tools"))
        assertNull(PluginRules.idError("a1"))
        assertNotNull(PluginRules.idError(null))
        assertNotNull(PluginRules.idError(""))
        assertNotNull(PluginRules.idError("a"))
        assertNotNull(PluginRules.idError("Release"))
        assertNotNull(PluginRules.idError("a--b"))
        assertNotNull(PluginRules.idError("-a"))
        assertNotNull(PluginRules.idError("a-"))
        assertNotNull(PluginRules.idError("a/b"))
        assertNotNull(PluginRules.idError("../x"))
        assertNotNull(PluginRules.idError("a.b"))
        assertNotNull(PluginRules.idError("a b"))
        assertNotNull(PluginRules.idError("x".repeat(49)))
        assertNotNull(PluginRules.idError("builtin"))
        assertNotNull(PluginRules.idError("skill-creator"))
    }

    @Test
    fun slugMakesAnIdOutOfAName() {
        assertEquals("my-cool-plugin", PluginRules.slug("My Cool_Plugin!"))
        assertEquals("a-b", PluginRules.slug("--a..b--"))
        assertEquals("", PluginRules.slug("***"))
        assertEquals("", PluginRules.slug(null))
        val long = PluginRules.slug("x".repeat(200))
        assertTrue(long.length <= PluginRules.ID_MAX)
        assertNull(PluginRules.idError(PluginRules.slug("Some Plugin Name")))
    }

    @Test
    fun cleanLineDropsControlCharactersAndCuts() {
        assertEquals("a b c", PluginRules.cleanLine("a\nb\tc", 20))
        assertEquals("ab", PluginRules.cleanLine("a\u0007b", 20))
        assertEquals("", PluginRules.cleanLine(null, 20))
        val cut = PluginRules.cleanLine("abcdefghij", 5)
        assertEquals(5, cut.length)
        assertTrue(cut.endsWith("…"))
    }

    @Test
    fun versionsCompareByParts() {
        assertTrue(PluginRules.compareVersions("1.10.0", "1.9.0") > 0)
        assertTrue(PluginRules.compareVersions("1.9", "1.10") < 0)
        assertEquals(0, PluginRules.compareVersions("1.2", "1.2.0"))
        assertEquals(0, PluginRules.compareVersions("v1.2.0", "1.2.0"))
        assertTrue(PluginRules.compareVersions("2", "1.99.99") > 0)
        assertTrue(PluginRules.compareVersions("1.0.0", "1.0.0-beta") > 0)
        assertEquals(0, PluginRules.compareVersions("1.0.0+build5", "1.0.0"))
        assertEquals(0, PluginRules.compareVersions(null, ""))
        assertTrue(PluginRules.compareVersions("1", null) > 0)
    }

    @Test
    fun versionChangeSaysWhatAnUpdateDoes() {
        assertEquals("1.0.0 → 1.1.0", PluginRules.versionChange("1.0.0", "1.1.0", true))
        assertEquals("1.1.0 → 1.0.0 (older)", PluginRules.versionChange("1.1.0", "1.0.0", true))
        assertEquals("1.0.0 (same version, content changed)", PluginRules.versionChange("1.0.0", "1.0.0", true))
        assertEquals("1.0.0 (no change)", PluginRules.versionChange("1.0.0", "1.0.0", false))
    }

    @Test
    fun minimumAppVersion() {
        assertTrue(PluginRules.appVersionOk("1.15", "1.15"))
        assertTrue(PluginRules.appVersionOk("1.14", "1.15"))
        assertFalse(PluginRules.appVersionOk("1.16", "1.15"))
        assertFalse(PluginRules.appVersionOk("2.0", "1.15"))
        assertTrue(PluginRules.appVersionOk("", "1.15"))
        assertTrue(PluginRules.appVersionOk(null, "1.15"))
        assertTrue(PluginRules.appVersionOk("9.9", null))
    }

    // ------------------------------------------------------ frontmatter

    @Test
    fun readsPlainQuotedAndBlockValues() {
        val text = "---\n" +
            "name: release-notes\n" +
            "description: >-\n" +
            "  Write release notes\n" +
            "  from the git log.\n" +
            "version: \"1.2.0\"\n" +
            "when_to_use: The user asks for a changelog.\n" +
            "---\n" +
            "# Body\n\ntext\n"
        val fm = SkillFrontmatter.parse(text)
        assertTrue(fm.hasFrontmatter)
        assertEquals("release-notes", fm.name)
        assertEquals("Write release notes from the git log.", fm.description)
        assertEquals("1.2.0", fm.version)
        assertEquals("The user asks for a changelog.", fm.whenToUse)
        assertEquals("# Body\n\ntext", fm.body)
    }

    @Test
    fun readsInlineAndDashLists() {
        val text = "---\n" +
            "name: x\n" +
            "triggers: [changelog, \"release notes\", 'ship it']\n" +
            "allowed-tools:\n" +
            "  - file_read\n" +
            "  - shell_execute\n" +
            "metadata:\n" +
            "  nested: value\n" +
            "license: MIT\n" +
            "---\n" +
            "body"
        val fm = SkillFrontmatter.parse(text)
        assertEquals(listOf("changelog", "release notes", "ship it"), fm.list("triggers"))
        assertEquals(listOf("file_read", "shell_execute"), fm.list("allowed-tools"))
        assertEquals("changelog, release notes, ship it", fm.whenToUse)
        assertEquals("", fm.value("metadata"))
        assertEquals("MIT", fm.value("license"))
        assertEquals("", fm.value("nested"))
    }

    @Test
    fun aFileWithoutAClosedBlockIsAllBody() {
        val open = SkillFrontmatter.parse("---\nname: x\nno end")
        assertFalse(open.hasFrontmatter)
        assertEquals("", open.name)
        assertEquals("---\nname: x\nno end", open.body)
        val none = SkillFrontmatter.parse("just text")
        assertFalse(none.hasFrontmatter)
        assertEquals("just text", none.body)
        val empty = SkillFrontmatter.parse(null)
        assertEquals("", empty.body)
    }

    @Test
    fun handlesBomAndWindowsLineEndings() {
        val fm = SkillFrontmatter.parse("\uFEFF---\r\nname: win\r\ndescription: d\r\n---\r\nbody\r\n")
        assertEquals("win", fm.name)
        assertEquals("d", fm.description)
        assertEquals("body", fm.body)
    }

    @Test
    fun composeRoundTripsThroughTheReader() {
        val text = SkillFrontmatter.compose(
            name = "My skill",
            description = "Does: things, with a colon",
            version = "1.0.0",
            extra = listOf(Pair("when_to_use", "Use it: always"), Pair("plugin", "my-plugin"), Pair("empty", "")),
            body = "\n# Title\n\nbody\n",
        )
        val fm = SkillFrontmatter.parse(text)
        assertEquals("My skill", fm.name)
        assertEquals("Does: things, with a colon", fm.description)
        assertEquals("1.0.0", fm.version)
        assertEquals("Use it: always", fm.whenToUse)
        assertEquals("my-plugin", fm.value("plugin"))
        assertFalse(fm.fields.containsKey("empty"))
        assertEquals("# Title\n\nbody", fm.body)
        // The name line is plain: the app's own SKILL.md reader does not strip quotes.
        assertTrue(text.contains("\nname: My skill\n"))
    }

    @Test
    fun firstLineSkipsMarkdownMarkers() {
        assertEquals("Title here", SkillFrontmatter.firstLine("\n\n## Title here\nmore", 50))
        assertEquals("", SkillFrontmatter.firstLine("\n \n", 50))
    }
}
