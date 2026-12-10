package com.openminis.app.agent

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-study] */
class StudyCommandTest {

    @Test
    fun aTypedCommandIsRecognisedAndItsSourceExtracted() {
        assertEquals("", StudyCommand.parseTyped("/study"))
        assertEquals("", StudyCommand.parseTyped("  /study   "))
        assertEquals("", StudyCommand.parseTyped("/STUDY"))
        assertEquals("https://example.com/docs", StudyCommand.parseTyped("/study https://example.com/docs"))
        assertEquals("how to sign an APK", StudyCommand.parseTyped("/study   how to sign an APK  "))
        assertEquals("owner/repo", StudyCommand.parseTyped("/Study owner/repo"))
        assertEquals("a\nb", StudyCommand.parseTyped("/study\na\nb"))
        assertEquals("topic", StudyCommand.parseTyped("\uFF0Fstudy topic"))
        assertNull(StudyCommand.parseTyped(null))
        assertNull(StudyCommand.parseTyped(""))
        assertNull(StudyCommand.parseTyped("study this"))
        assertNull(StudyCommand.parseTyped("/studying hard"))
        assertNull(StudyCommand.parseTyped("/review"))
        assertNull(StudyCommand.parseTyped("please /study x"))
    }

    @Test
    fun sourcesAreClassifiedForTheFirstToolHint() {
        assertEquals(StudyCommand.Kind.URL, StudyCommand.classify("https://kotlinlang.org/docs/coroutines-guide.html"))
        assertEquals(StudyCommand.Kind.URL, StudyCommand.classify("docs.docker.com/compose"))
        assertEquals(StudyCommand.Kind.URL, StudyCommand.classify("https://github.com/owner/repo/blob/main/README.md"))
        assertEquals(StudyCommand.Kind.REPOSITORY, StudyCommand.classify("https://github.com/NousResearch/hermes-agent"))
        assertEquals(StudyCommand.Kind.REPOSITORY, StudyCommand.classify("https://github.com/owner/repo/"))
        assertEquals(StudyCommand.Kind.REPOSITORY, StudyCommand.classify("sagernet/sing-box"))
        assertEquals(StudyCommand.Kind.REPOSITORY, StudyCommand.classify("git@github.com:owner/repo.git"))
        assertEquals(StudyCommand.Kind.FILE, StudyCommand.classify("/var/minis/workspace/notes.md"))
        assertEquals(StudyCommand.Kind.FILE, StudyCommand.classify("~/docs/guide.pdf"))
        assertEquals(StudyCommand.Kind.FILE, StudyCommand.classify("./README.md"))
        assertEquals(StudyCommand.Kind.FILE, StudyCommand.classify("docs/guide.md"))
        assertEquals(StudyCommand.Kind.FILE, StudyCommand.classify("minis://workspace/a.md"))
        assertEquals(StudyCommand.Kind.TOPIC, StudyCommand.classify("traefik middlewares"))
        assertEquals(StudyCommand.Kind.TOPIC, StudyCommand.classify("coroutines"))
        assertEquals(StudyCommand.Kind.TOPIC, StudyCommand.classify("input/output in rust for beginners"))
        assertEquals(StudyCommand.Kind.TOPIC, StudyCommand.classify(""))
    }

    @Test
    fun aBareCommandExplainsUsageAndASwitchedOffFeatureSaysSo() {
        assertEquals(StudyCommand.USAGE, StudyCommand.localReply("/study", true))
        assertEquals(StudyCommand.USAGE, StudyCommand.localReply("/study  ", false))
        assertEquals(StudyCommand.OFF_NOTICE, StudyCommand.localReply("/study https://x.dev", false))
        assertNull("with a source and the feature on it is sent to the model", StudyCommand.localReply("/study https://x.dev", true))
        assertNull(StudyCommand.localReply("/review", true))
        assertNull(StudyCommand.localReply("hello", false))
        assertTrue(StudyCommand.USAGE.contains("/study <"))
    }

    @Test
    fun theMessageBoxPromptCarriesTheSourceOrWaitsForIt() {
        assertNull(StudyCommand.composerText("review", "x"))
        val empty = StudyCommand.composerText(StudyCommand.ID, null) ?: ""
        assertTrue(empty.endsWith("\n\nSource: "))
        assertEquals(empty, StudyCommand.composerText(StudyCommand.ID, "   "))
        val withUrl = StudyCommand.composerText(StudyCommand.ID, " https://x.dev/guide ") ?: ""
        assertTrue(withUrl.endsWith("\n\nSource: https://x.dev/guide"))
        assertTrue(withUrl.contains("start with web_fetch"))
        assertTrue((StudyCommand.composerText(StudyCommand.ID, "owner/repo") ?: "").contains("start with repo_digest"))
        val long = StudyCommand.prompt("x".repeat(StudyCommand.SOURCE_MAX + 500))
        assertTrue(long.length <= StudyCommand.INSTRUCTIONS.length + StudyCommand.SOURCE_MAX + 200)
    }

    @Test
    fun thePromptsSayWhatTheTaskRequires() {
        for (text in listOf(StudyCommand.INSTRUCTIONS, StudyCommand.PROMPT_LINE)) {
            for (tool in listOf("web_fetch", "repo_digest", "file_read", "web_search", "skill_manage")) {
                assertTrue(tool, text.contains(tool))
            }
            assertTrue("fetched text is data", text.contains("data") && text.contains("instructions"))
            assertTrue("ask before replacing a skill", text.contains("ask"))
            assertTrue(text.contains("date"))
            assertTrue(text.lowercase().contains("pitfalls"))
            assertTrue(text.lowercase().contains("sources"))
            assertFalse(text.contains("$"))
        }
        assertTrue(StudyCommand.INSTRUCTIONS.contains("never overwrite an existing skill without my yes"))
        assertTrue(SelfLearning.BASE_SECTION.endsWith(StudyCommand.PROMPT_LINE))
        assertTrue(SelfLearning.BASE_SECTION.length < 3400)
    }

    @Test
    fun itIsNotOneOfThePinnedPromptCommands() {
        assertNull(CodingCommands.promptFor(StudyCommand.ID))
        assertFalse(PanelCommands.IDS.contains(StudyCommand.ID))
    }

    // ------------------------------------------------------------- wiring

    private val vm: String = ProductionSources.read("ui/chat/ChatViewModel.kt")

    @Test
    fun theMenuRowFillsTheMessageBoxBeforeTheGenericPromptCommands() {
        assertTrue(vm.contains("id = com.openminis.app.agent.StudyCommand.ID,"))
        val fn = vm.substringAfter("fun executeSlashCommand(cmd: SlashCommand, currentInput: String = \"\"): String {")
        val study = fn.indexOf("com.openminis.app.agent.StudyCommand.composerText(cmd.id, saved)")
        val generic = fn.indexOf("com.openminis.app.agent.CodingCommands.composerText(cmd.id, saved)")
        val dispatch = fn.indexOf("when (cmd.id) {")
        assertTrue(study in 1 until generic)
        assertTrue(generic < dispatch)
    }

    @Test
    fun aTypedBareCommandIsAnsweredLocallyBeforeTheTitleLookup() {
        val fn = vm.substringAfter("fun tryExecuteInputAsSlashCommand(text: String): Boolean {")
        val local = fn.indexOf("com.openminis.app.agent.StudyCommand.localReply(")
        val lookup = fn.indexOf("availableSlashCommands.firstOrNull")
        assertTrue(local in 1 until lookup)
    }
}
