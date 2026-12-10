package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-learn] */
class LearnedSkillRulesTest {

    @Test
    fun aNewNameIsALowercaseSlugOfBoundedLength() {
        assertNull(LearnedSkillRules.nameError("flutter-release-build"))
        assertNull(LearnedSkillRules.nameError("abc"))
        assertNull(LearnedSkillRules.nameError("k8s-2"))
        assertNotNull(LearnedSkillRules.nameError(null))
        assertNotNull(LearnedSkillRules.nameError(""))
        assertNotNull(LearnedSkillRules.nameError("ab"))
        assertNotNull(LearnedSkillRules.nameError("a".repeat(LearnedSkillRules.NAME_MAX + 1)))
        assertNull(LearnedSkillRules.nameError("a".repeat(LearnedSkillRules.NAME_MAX)))
        for (bad in listOf(
            "Flutter", "my skill", "my_skill", "../etc", "a/b", "a\\b", ".hidden", "-lead", "trail-",
            "double--hyphen", "dot.name", "name\n", "caf\u00e9", "a b", "..", "skill/../x",
        )) {
            assertNotNull(bad, LearnedSkillRules.nameError(bad))
        }
    }

    @Test
    fun anExistingIdIsOneDirectoryNameThatCannotClimb() {
        assertNull(LearnedSkillRules.existingIdError("qbt_hub"))
        assertNull(LearnedSkillRules.existingIdError("Skill.v2"))
        assertNull(LearnedSkillRules.existingIdError("skill-creator"))
        for (bad in listOf("", "..", "a/b", "a\\b", ".git", "a..b", "a b", "x\u0000y", "a".repeat(LearnedSkillRules.EXISTING_ID_MAX + 1))) {
            assertNotNull(bad, LearnedSkillRules.existingIdError(bad))
        }
        assertNotNull(LearnedSkillRules.existingIdError(null))
    }

    @Test
    fun descriptionIsOneBoundedLine() {
        assertNull(LearnedSkillRules.descriptionError("Build and sign a release APK with Gradle on this phone."))
        assertNotNull(LearnedSkillRules.descriptionError(null))
        assertNotNull(LearnedSkillRules.descriptionError("   "))
        assertNotNull(LearnedSkillRules.descriptionError("too short"))
        assertNotNull(LearnedSkillRules.descriptionError("line one of the description\nline two of the description"))
        assertNotNull(LearnedSkillRules.descriptionError("x".repeat(LearnedSkillRules.DESCRIPTION_MAX + 1)))
        assertNull(LearnedSkillRules.descriptionError("x".repeat(LearnedSkillRules.DESCRIPTION_MAX)))
        assertNotNull(LearnedSkillRules.descriptionError("> folded block scalar is not plain text here"))
    }

    @Test
    fun bodyHasAFloorACeilingAndNoFrontmatter() {
        val ok = "## When to use\n" + "x".repeat(LearnedSkillRules.BODY_MIN)
        assertNull(LearnedSkillRules.bodyError(ok))
        assertNotNull(LearnedSkillRules.bodyError(null))
        assertNotNull(LearnedSkillRules.bodyError("short"))
        assertNotNull(LearnedSkillRules.bodyError("---\nname: x\n---\n" + "x".repeat(200)))
        assertNull(LearnedSkillRules.bodyError("x".repeat(LearnedSkillRules.BODY_MAX)))
        assertNotNull(LearnedSkillRules.bodyError("x".repeat(LearnedSkillRules.BODY_MAX + 1)))
        assertNotNull(LearnedSkillRules.bodyError("x".repeat(100) + "\u0000"))
    }

    @Test
    fun aSecretIsNamedByKindAndNeverEchoed() {
        assertNull(LearnedSkillRules.secretFinding("export the key from \$OPENAI_API_KEY and run the script"))
        val key = "sk-" + "A1b2C3d4".repeat(4)
        val found = LearnedSkillRules.secretFinding("use $key here")
        assertNotNull(found)
        assertFalse((found ?: "").contains(key))
        assertNotNull(LearnedSkillRules.secretFinding("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertNotNull(LearnedSkillRules.secretFinding("token ghp_" + "a".repeat(36)))
        assertNotNull(LearnedSkillRules.secretFinding("AKIA" + "ABCDEFGHIJKLMNOP"))
    }

    @Test
    fun composeThenSplitRoundTrips() {
        val text = LearnedSkillRules.compose(
            name = "apk-signing",
            description = "Sign an APK: use when a release build must be installable.",
            body = "## Procedure\n1. run it\n",
            version = "1.0.0",
            createdDay = "2026-12-10",
            updatedDay = "2026-12-10",
        )
        assertTrue(text.startsWith("---\nname: apk-signing\n"))
        val split = LearnedSkillRules.split(text)
        assertNotNull(split)
        val s = split ?: return
        assertEquals("apk-signing", LearnedSkillRules.frontValue(s.front, "name"))
        assertEquals("Sign an APK: use when a release build must be installable.", LearnedSkillRules.frontValue(s.front, "description"))
        assertEquals("agent", LearnedSkillRules.frontValue(s.front, "origin"))
        assertEquals("2026-12-10", LearnedSkillRules.frontValue(s.front, "created"))
        assertEquals("## Procedure\n1. run it", s.body)
        assertNull(LearnedSkillRules.split("no frontmatter"))
        assertNull(LearnedSkillRules.split("---\nname: x\nnever closed"))
    }

    @Test
    fun settingAFrontValueReplacesInPlaceAndDropsBlockContinuations() {
        val front = listOf("name: x", "description: >-", "  folded one", "  folded two", "license: MIT")
        val out = LearnedSkillRules.setFrontValue(front, "description", "plain text")
        assertEquals(listOf("name: x", "description: plain text", "license: MIT"), out)
        val added = LearnedSkillRules.setFrontValue(out, "updated", "2026-12-10")
        assertEquals(listOf("name: x", "description: plain text", "license: MIT", "updated: 2026-12-10"), added)
        assertNull("a block scalar has no one-line value", LearnedSkillRules.frontValue(front, "description"))
    }

    @Test
    fun versionBumpsOnlyAThreePartNumber() {
        assertEquals("1.0.1", LearnedSkillRules.bumpVersion("1.0.0"))
        assertEquals("2.3.10", LearnedSkillRules.bumpVersion("2.3.9"))
        assertEquals("v2", LearnedSkillRules.bumpVersion("v2"))
        assertEquals("1.0", LearnedSkillRules.bumpVersion("1.0"))
        assertEquals("1.0.0", LearnedSkillRules.bumpVersion(null))
    }

    @Test
    fun aTargetedEditMustBeUniqueUnlessReplaceAll() {
        val body = "step one\nstep two\nstep one again"
        assertEquals("step 1\nstep two\nstep 1 again", LearnedSkillRules.replaceIn(body, "step one", "step 1", true).text)
        val ambiguous = LearnedSkillRules.replaceIn(body, "step one", "step 1", false)
        assertNull(ambiguous.text)
        assertEquals(2, ambiguous.count)
        assertEquals("step one\nstep 2\nstep one again", LearnedSkillRules.replaceIn(body, "step two", "step 2", false).text)
        assertNull(LearnedSkillRules.replaceIn(body, "missing", "x", false).text)
        assertNull(LearnedSkillRules.replaceIn(body, "", "x", false).text)
        assertNull(LearnedSkillRules.replaceIn(body, "step two", "step two", false).text)
    }
}
