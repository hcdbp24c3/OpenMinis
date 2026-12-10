package com.openminis.app.plugins

import com.openminis.app.data.repository.SkillRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m14-plugins] What a plugin skill is installed as is read correctly by the app's own SKILL.md reader. */
class PluginSkillRoundTripTest {

    @Test
    fun theInstalledSkillTextIsReadByTheAppsLoader() {
        val record = PluginStore.Record(id = "release-tools", name = "Release: \"Tools\"", version = "1.2.0", hash = "h")
        val skill = PluginBundle.SkillItem(
            slug = "changelog",
            name = "Change log: writer",
            description = "Writes the changelog: from git, with \"quotes\" and # signs",
            version = "",
            whenToUse = "The user asks for release notes",
            relDir = "skills/changelog",
            fileCount = 1,
        )
        val original = "---\nname: whatever\ndescription: >\n  folded\n  text\n---\n# Steps\n\n1. Run git log.\n"
        val text = PluginActivator.installedSkillText(record, skill, original, "release-tools--changelog")
        val parsed = SkillRepository.parseSkillMd(text)
        assertNotNull(parsed)
        assertEquals("Change log: writer", parsed!!.name)
        assertEquals("Writes the changelog: from git, with \"quotes\" and # signs", parsed.description)
        assertEquals("1.2.0", parsed.version)
        assertTrue(parsed.body.trimStart().startsWith("> **Plugin skill.**"))
        assertTrue(parsed.body.contains("1. Run git log."))
    }

    @Test
    fun whenToUseStandsInForAMissingDescription() {
        val parsed = SkillRepository.parseSkillMd("---\nname: pdf\nwhen_to_use: The user has a PDF to read\n---\nbody\n")
        assertEquals("The user has a PDF to read", parsed!!.description)
        val both = SkillRepository.parseSkillMd("---\nname: pdf\ndescription: Reads PDFs\nwhen_to_use: other\n---\nbody\n")
        assertEquals("Reads PDFs", both!!.description)
    }
}
