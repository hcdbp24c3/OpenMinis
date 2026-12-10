package com.openminis.app.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** [T-coding-m13-learn] Real temp directories; no Android. */
class LearnedSkillStoreTest {

    private lateinit var root: File
    private lateinit var skills: File
    private lateinit var meta: File
    private var now = 1_800_000_000_000L
    private lateinit var store: LearnedSkillStore

    private val description = "Sign a release APK with apksigner; use when a build must be installable."
    private val body = "## When to use\nA release build.\n\n## Procedure\n1. Build with gradle assembleRelease.\n2. Sign with apksigner.\n\n## Pitfalls\nNone yet.\n\n## Verification\napksigner verify."

    @Before
    fun setUp() {
        root = Files.createTempDirectory("om13-learn").toFile()
        skills = File(root, "minis-global/skills")
        meta = File(root, "minis-global/learned-skills")
        skills.mkdirs()
        store = LearnedSkillStore(skills, meta) { now }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun userSkill(id: String, text: String = "---\nname: $id\ndescription: a user skill\nlicense: MIT\n---\n\nUser body that is long enough to pass the size floor of a skill body, with some more words in it.\n") {
        val dir = File(skills, id)
        dir.mkdirs()
        File(dir, "SKILL.md").writeText(text)
    }

    @Test
    fun createWritesSkillMdWithOriginAndDatesAndARecordOutsideTheMount() {
        val out = store.create("apk-signing", description, body, "task", approvedOverwrite = false)
        assertTrue(out.message, out.ok)
        val file = File(skills, "apk-signing/SKILL.md")
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.contains("origin: agent"))
        assertTrue(text.contains("created: "))
        assertTrue(text.contains("updated: "))
        assertTrue(text.contains("version: 1.0.0"))
        assertTrue(File(meta, "apk-signing/meta.json").isFile)
        assertFalse("the record must not live inside the mounted skills dir", meta.canonicalPath.startsWith(skills.canonicalPath))
        assertTrue(store.isLearned("apk-signing"))
        val m = store.meta("apk-signing")
        assertNotNull(m)
        assertEquals("agent", m?.origin)
        assertEquals(0, m?.revisions)
        assertEquals("task", m?.source)
        assertEquals(1, store.learnedCount())
        assertEquals(0, File(skills, "apk-signing").listFiles { f -> f.name.endsWith(".tmp") }?.size ?: 0)
    }

    @Test
    fun createRejectsBadNamesAndNeverLeavesTheSkillsDirectory() {
        for (bad in listOf("../escape", "a/b", "..", "UPPER", ".hidden", "x")) {
            val out = store.create(bad, description, body, "", approvedOverwrite = true)
            assertFalse(bad, out.ok)
        }
        assertFalse(File(root, "minis-global/escape").exists())
        assertEquals(0, skills.listFiles()?.size ?: -1)
        assertNull(store.confinedDir("../escape"))
        assertNull(store.confinedDir(".."))
        assertNull(store.confinedDir("a/b"))
        assertNotNull(store.confinedDir("fine-name"))
    }

    @Test
    fun aSymlinkedSkillDirectoryOrSkillFileIsRefused() {
        val outside = File(root, "outside")
        outside.mkdirs()
        File(outside, "SKILL.md").writeText("---\nname: outside\ndescription: d\n---\n\nsecret notes that must stay as they are\n")
        try {
            Files.createSymbolicLink(File(skills, "linked").toPath(), outside.toPath())
        } catch (_: Exception) {
            return // the file system cannot make links; nothing to test
        }
        assertNull(store.confinedDir("linked"))
        assertNull(store.read("linked"))
        assertFalse(store.create("linked", description, body, "", approvedOverwrite = true).ok)
        assertFalse(store.patch("linked", null, null, body, null, false, approvedOverwrite = true).ok)
        assertTrue(File(outside, "SKILL.md").readText().contains("secret notes"))

        // A regular skill directory whose SKILL.md is itself a link out.
        val dir = File(skills, "file-link")
        dir.mkdirs()
        Files.createSymbolicLink(File(dir, "SKILL.md").toPath(), File(outside, "SKILL.md").toPath())
        assertNull(store.read("file-link"))
        assertFalse(store.create("file-link", description, body, "", approvedOverwrite = true).ok)
        assertFalse(store.patch("file-link", null, null, body, null, false, approvedOverwrite = true).ok)
        assertFalse(store.restorePrevious("file-link").ok)
        assertTrue(File(outside, "SKILL.md").readText().contains("secret notes"))
    }

    @Test
    fun sizeLimitsAndSecretsAreEnforcedOnCreateAndPatch() {
        assertFalse(store.create("too-big", description, "x".repeat(LearnedSkillRules.BODY_MAX + 1), "", false).ok)
        assertFalse(store.create("too-small", description, "tiny", "", false).ok)
        assertFalse(store.create("no-desc", "", body, "", false).ok)
        val key = "sk-" + "Z9y8X7w6".repeat(4)
        val refused = store.create("leaky", description, body + "\nkey: " + key, "", false)
        assertFalse(refused.ok)
        assertFalse("the secret is not echoed back", refused.message.contains(key))
        assertFalse(File(skills, "leaky").exists())

        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        assertFalse(store.patch("apk-signing", null, null, "x".repeat(LearnedSkillRules.BODY_MAX + 1), null, false, false).ok)
        assertFalse(store.patch("apk-signing", "None yet.", key, null, null, false, false).ok)
        assertFalse(store.patch("apk-signing", null, null, null, null, false, false).ok)
        assertFalse(store.patch("apk-signing", "None yet.", "x", body, null, false, false).ok)
        assertEquals(0, store.historyCount("apk-signing"))
    }

    @Test
    fun createNeverReplacesAnExistingSkillWithoutTheFlag() {
        userSkill("user-made")
        val before = File(skills, "user-made/SKILL.md").readText()
        val refused = store.create("user-made", description, body, "", approvedOverwrite = false)
        assertFalse(refused.ok)
        assertEquals(before, File(skills, "user-made/SKILL.md").readText())

        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        val mine = store.create("apk-signing", description, body + "\nmore", "", approvedOverwrite = false)
        assertFalse(mine.ok)
        assertTrue(mine.message.contains("patch"))

        val approved = store.create("user-made", description, body, "", approvedOverwrite = true)
        assertTrue(approved.message, approved.ok)
        assertEquals(before, store.previousVersion("user-made"))
        assertTrue(store.restorePrevious("user-made").ok)
        assertEquals(before, File(skills, "user-made/SKILL.md").readText())
    }

    @Test
    fun patchingAUserSkillNeedsTheFlagAndKeepsItsFrontmatter() {
        userSkill("user-made")
        val before = File(skills, "user-made/SKILL.md").readText()
        val refused = store.patch("user-made", "User body", "Agent body", null, null, false, approvedOverwrite = false)
        assertFalse(refused.ok)
        assertEquals(before, File(skills, "user-made/SKILL.md").readText())
        assertNull(store.meta("user-made"))

        val ok = store.patch("user-made", "User body", "Agent body", null, null, false, approvedOverwrite = true)
        assertTrue(ok.message, ok.ok)
        val after = File(skills, "user-made/SKILL.md").readText()
        assertTrue(after.contains("Agent body"))
        assertTrue("unknown frontmatter keys survive", after.contains("license: MIT"))
        assertTrue(after.contains("updated: "))
        assertEquals("user", store.meta("user-made")?.origin)
        assertFalse("an approved edit does not make it the agent's skill", store.isLearned("user-made"))
        assertEquals(before, store.previousVersion("user-made"))
        // The next unapproved patch is refused again.
        assertFalse(store.patch("user-made", "Agent body", "Again", null, null, false, approvedOverwrite = false).ok)
    }

    @Test
    fun patchKeepsThePreviousVersionAndRestoreSwapsBackAndForth() {
        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        val v1 = File(skills, "apk-signing/SKILL.md").readText()
        now += 86_400_000L
        val patched = store.patch("apk-signing", "None yet.", "zipalign BEFORE signing.", null, null, false, false)
        assertTrue(patched.message, patched.ok)
        val v2 = File(skills, "apk-signing/SKILL.md").readText()
        assertTrue(v2.contains("zipalign BEFORE signing."))
        assertTrue(v2.contains("version: 1.0.1"))
        assertEquals(1, store.meta("apk-signing")?.revisions)
        assertEquals(1, store.historyCount("apk-signing"))
        assertEquals(v1, store.previousVersion("apk-signing"))
        assertTrue(store.isLearned("apk-signing"))

        assertTrue(store.restorePrevious("apk-signing").ok)
        assertEquals(v1, File(skills, "apk-signing/SKILL.md").readText())
        assertEquals(v2, store.previousVersion("apk-signing"))
        assertTrue("still the agent's own after a restore", store.isLearned("apk-signing"))
        assertTrue(store.restorePrevious("apk-signing").ok)
        assertEquals(v2, File(skills, "apk-signing/SKILL.md").readText())
        assertEquals(1, store.historyCount("apk-signing"))
    }

    @Test
    fun onlyTheNewestVersionsAreKept() {
        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        for (i in 0 until LearnedSkillRules.HISTORY_KEEP + 3) {
            val out = store.patch("apk-signing", null, null, body + "\nrevision " + i, null, false, false)
            assertTrue(out.message, out.ok)
        }
        assertEquals(LearnedSkillRules.HISTORY_KEEP, store.historyCount("apk-signing"))
        val previous = store.previousVersion("apk-signing") ?: ""
        assertTrue(previous.contains("revision " + (LearnedSkillRules.HISTORY_KEEP + 1)))
    }

    @Test
    fun aSkillChangedElsewhereIsNoLongerTheAgentsToPatch() {
        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        val file = File(skills, "apk-signing/SKILL.md")
        file.writeText(file.readText() + "\nA line the user added in the Skills screen.\n")
        assertFalse(store.isLearned("apk-signing"))
        assertTrue(store.entry("apk-signing")?.changedElsewhere == true)
        assertFalse(store.patch("apk-signing", "None yet.", "x y z", null, null, false, approvedOverwrite = false).ok)
        assertTrue(file.readText().contains("A line the user added"))
        assertTrue(store.patch("apk-signing", "None yet.", "x y z", null, null, false, approvedOverwrite = true).ok)
        assertTrue(store.previousVersion("apk-signing")?.contains("A line the user added") == true)
    }

    @Test
    fun aUserEditFromTheScreenKeepsThePreviousVersionAndStaysPatchable() {
        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        val v1 = File(skills, "apk-signing/SKILL.md").readText()
        val edited = v1.replace("None yet.", "Edited by the user.")
        assertTrue(store.saveUserEdit("apk-signing", edited).ok)
        assertEquals(edited, File(skills, "apk-signing/SKILL.md").readText())
        assertEquals(v1, store.previousVersion("apk-signing"))
        assertTrue(store.isLearned("apk-signing"))
        assertFalse(store.saveUserEdit("apk-signing", "no frontmatter").ok)
        assertFalse(store.saveUserEdit("apk-signing", "---\ndescription: x\n---\nbody").ok)
    }

    @Test
    fun usageIsCountedForTrackedSkillsOnly() {
        userSkill("user-made")
        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        store.recordUse("user-made")
        assertNull(store.meta("user-made"))
        now += 5_000L
        store.recordUse("apk-signing")
        store.recordUse("apk-signing")
        assertEquals(2, store.meta("apk-signing")?.useCount)
        assertEquals(now, store.meta("apk-signing")?.lastUsedAt)
        assertTrue("counting a use does not change the skill text", store.isLearned("apk-signing"))
    }

    @Test
    fun theNumberOfLearnedSkillsIsCapped() {
        for (i in 0 until LearnedSkillRules.MAX_LEARNED_SKILLS) {
            assertTrue(store.create("skill-$i", description, body, "", false).ok)
        }
        val over = store.create("one-too-many", description, body, "", false)
        assertFalse(over.ok)
        assertFalse(File(skills, "one-too-many").exists())
        assertTrue("patching is still possible at the cap", store.patch("skill-0", "None yet.", "Something.", null, null, false, false).ok)
    }

    @Test
    fun deleteAndOrphanPruningRemoveTheRecord() {
        assertTrue(store.create("apk-signing", description, body, "", false).ok)
        assertTrue(store.patch("apk-signing", "None yet.", "Something.", null, null, false, false).ok)
        assertTrue(store.delete("apk-signing"))
        assertFalse(File(skills, "apk-signing").exists())
        assertFalse(File(meta, "apk-signing").exists())
        assertFalse(store.delete("../skills"))
        assertTrue(skills.isDirectory)

        assertTrue(store.create("gone-later", description, body, "", false).ok)
        File(skills, "gone-later").deleteRecursively()
        assertEquals(1, store.pruneOrphans())
        assertFalse(File(meta, "gone-later").exists())

        // A deleted skill's leftover record must not lend its history to a new skill of the same name.
        assertTrue(store.create("reborn", description, body, "", false).ok)
        assertTrue(store.patch("reborn", "None yet.", "Something.", null, null, false, false).ok)
        File(skills, "reborn").deleteRecursively()
        assertTrue(store.create("reborn", description, body, "", false).ok)
        assertEquals(0, store.historyCount("reborn"))

        // An unmounted skills directory prunes nothing.
        assertTrue(store.create("kept", description, body, "", false).ok)
        val moved = File(root, "moved")
        assertTrue(skills.renameTo(moved))
        assertEquals(0, store.pruneOrphans())
        assertTrue(File(meta, "kept/meta.json").isFile)
    }
}
