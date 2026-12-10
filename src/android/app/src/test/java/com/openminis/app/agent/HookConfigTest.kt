package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m14-hooks] The hook file parser, the matcher and the texts the model reads. */
class HookConfigTest {

    private val sample = """
        {"version":1,"source":"project","extra":true,"hooks":[
          {"event":"pre_tool","matcher":"file_*","command":"sh .minis/guard.sh","timeout_s":5,"note":"ignored"},
          {"event":"post_tool","matcher":"shell_execute","command":"echo done"},
          {"event":"user_prompt","command":"cat NOTES.md"},
          {"event":"turn_end","matcher":"*","command":"npm test","timeout_s":900}
        ]}
    """.trimIndent()

    @Test
    fun parsesTheContractFormat() {
        val specs = HookConfig.parse(sample)
        assertEquals(4, specs.size)
        assertEquals(HookSpec("pre_tool", "file_*", "sh .minis/guard.sh", 5, "project"), specs[0])
        assertEquals("shell_execute", specs[1].matcher)
        assertEquals(HookConfig.DEFAULT_TIMEOUT_S, specs[1].timeoutSeconds)
        assertEquals("*", specs[2].matcher)
        assertEquals("the timeout is clamped", HookConfig.MAX_TIMEOUT_S, specs[3].timeoutSeconds)
        assertEquals("project", HookConfig.sourceOf(sample))
    }

    @Test
    fun invalidEntriesAreSkippedNotRepaired() {
        val text = """
            {"version":1,"hooks":[
              {"event":"before_tool","command":"echo a"},
              {"event":"pre_tool"},
              {"event":"pre_tool","command":"   "},
              {"event":"pre_tool","command":42},
              "not an object",
              {"event":"post_tool","command":"echo ok","timeout_s":"soon"}
            ]}
        """.trimIndent()
        val specs = HookConfig.parse(text)
        assertEquals(1, specs.size)
        assertEquals("post_tool", specs[0].event)
        assertEquals(HookConfig.DEFAULT_TIMEOUT_S, specs[0].timeoutSeconds)
        assertEquals("", specs[0].source)
    }

    @Test
    fun anythingThatIsNotAVersionOneFileIsEmpty() {
        assertTrue(HookConfig.parse("").isEmpty())
        assertTrue(HookConfig.parse("not json").isEmpty())
        assertTrue(HookConfig.parse("[]").isEmpty())
        assertTrue(HookConfig.parse("""{"hooks":[{"event":"pre_tool","command":"echo a"}]}""").isEmpty())
        assertTrue(HookConfig.parse("""{"version":2,"hooks":[{"event":"pre_tool","command":"echo a"}]}""").isEmpty())
        assertTrue(HookConfig.parse("""{"version":1,"hooks":{}}""").isEmpty())
        assertTrue(HookConfig.parse("""{"version":1}""").isEmpty())
        val big = """{"version":1,"hooks":[{"event":"pre_tool","command":"echo ${"a".repeat(HookConfig.MAX_FILE_CHARS)}"}]}"""
        assertTrue(HookConfig.parse(big).isEmpty())
    }

    @Test
    fun theNumberOfHooksAndTheCommandLengthAreCapped() {
        val many = StringBuilder("""{"version":1,"hooks":[""")
        for (i in 0 until 30) {
            if (i > 0) many.append(',')
            many.append("""{"event":"post_tool","command":"echo $i"}""")
        }
        many.append("]}")
        assertEquals(HookConfig.MAX_HOOKS_PER_FILE, HookConfig.parse(many.toString()).size)
        val long = """{"version":1,"hooks":[{"event":"pre_tool","command":"${"x".repeat(HookConfig.MAX_COMMAND_CHARS + 1)}"}]}"""
        assertTrue(HookConfig.parse(long).isEmpty())
    }

    @Test
    fun matcherIsANameAGlobOrAStar() {
        assertTrue(HookConfig.matches("*", "file_edit"))
        assertTrue(HookConfig.matches("", "anything"))
        assertTrue(HookConfig.matches("file_edit", "file_edit"))
        assertFalse(HookConfig.matches("file_edit", "file_write"))
        assertTrue(HookConfig.matches("file_*", "file_write"))
        assertFalse(HookConfig.matches("file_*", "shell_execute"))
        assertTrue(HookConfig.matches("*_execute", "shell_execute"))
        assertTrue(HookConfig.matches("f?le_*", "file_read"))
        assertFalse("whole name, not a substring", HookConfig.matches("file", "file_read"))
        assertFalse("case-sensitive", HookConfig.matches("File_*", "file_read"))
        assertTrue(HookConfig.matches("file_write|file_edit", "file_edit"))
        assertFalse(HookConfig.matches("file_write|file_edit", "file_read"))
        assertTrue(HookConfig.matches("mcp__*__*", "mcp__github__create_issue"))
    }

    @Test
    fun selectFiltersByEventAndTool() {
        val specs = HookConfig.parse(sample)
        assertEquals(1, HookConfig.select(specs, HookConfig.PRE_TOOL, "file_edit").size)
        assertEquals(0, HookConfig.select(specs, HookConfig.PRE_TOOL, "shell_execute").size)
        assertEquals(1, HookConfig.select(specs, HookConfig.POST_TOOL, "shell_execute").size)
        assertEquals(0, HookConfig.select(specs, HookConfig.POST_TOOL, null).size)
        assertEquals(1, HookConfig.select(specs, HookConfig.USER_PROMPT, null).size)
        assertEquals(1, HookConfig.select(specs, HookConfig.TURN_END, null).size)
    }

    @Test
    fun theHashPinsTheExactText() {
        val a = HookConfig.contentHash(sample)
        assertEquals(64, a.length)
        assertEquals(a, HookConfig.contentHash(sample))
        assertNotEquals(a, HookConfig.contentHash(sample + " "))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", HookConfig.contentHash(""))
    }

    @Test
    fun outputIsCappedKeepingHeadAndTail() {
        assertEquals("short", HookConfig.capOutput("  short \n", 100))
        val long = "A".repeat(500) + "B".repeat(500)
        val capped = HookConfig.capOutput(long, 300)
        assertTrue(capped.startsWith("A"))
        assertTrue(capped.endsWith("B"))
        assertTrue(capped.contains("700 characters of hook output omitted"))
        assertTrue(capped.length < 400)
    }

    @Test
    fun theScriptExportsTheEventAndQuotesEverything() {
        val spec = HookSpec("pre_tool", "*", "sh check.sh", 20, "project")
        val script = HookEngine.script(spec, "file_edit", "/var/minis/workspace/it's", "/var/minis/offloads/hooks/input-1.json")
        assertTrue(script.contains("export MINIS_HOOK_EVENT='pre_tool'\n"))
        assertTrue(script.contains("export MINIS_HOOK_TOOL='file_edit'\n"))
        assertTrue(script.contains("export MINIS_HOOK_INPUT='/var/minis/offloads/hooks/input-1.json'\n"))
        assertTrue(script.contains("cd '/var/minis/workspace/it'\\''s' 2>/dev/null || cd /root\n"))
        assertTrue(script.endsWith("sh check.sh"))
    }

    @Test
    fun theMessagesSayWhoseRuleItIs() {
        val spec = HookSpec("pre_tool", "*", "sh check.sh", 20, "plugin:lint")
        val blocked = HookMessages.blocked(spec, "file_write", 2, "no writes to /etc\n")
        assertTrue(blocked.startsWith("Blocked by"))
        assertTrue(blocked.contains("plugin:lint"))
        assertTrue(blocked.contains("file_write was NOT run"))
        assertTrue(blocked.contains("no writes to /etc"))
        assertTrue(blocked.contains("exit code 2"))
        assertTrue("the tracker must not count a blocked call as run", VerificationRules.wasNotRun(blocked))

        assertNull(HookMessages.postNote(spec, 0, false, "  "))
        val note = HookMessages.postNote(spec, 0, false, "formatted 2 files")
        assertTrue(note!!.startsWith("<system-reminder>"))
        assertTrue(note.endsWith("</system-reminder>"))
        assertTrue(note.contains("formatted 2 files"))
        assertTrue(HookMessages.postNote(spec, 3, false, "")!!.contains("exit code 3"))
        assertTrue(HookMessages.postNote(spec, 124, true, "")!!.contains("timed out"))

        assertNull(HookMessages.promptNote(emptyList()))
        assertNull(HookMessages.promptNote(listOf(spec to "")))
        assertTrue(HookMessages.promptNote(listOf(spec to "branch: main"))!!.contains("branch: main"))

        assertNull(HookMessages.turnEndNote(emptyList()))
        val end = HookMessages.turnEndNote(listOf(Triple(spec, 1, "2 tests failed")))
        assertTrue(end!!.contains("2 tests failed"))
        assertTrue(end.contains("will not be run again"))
    }

    @Test
    fun theEngineIsGatedAndProjectFilesNeedApproval() {
        val engine = com.openminis.app.ProductionSources.read("agent/HookEngine.kt")
        val mayRun = engine.substringAfter("fun mayRun(").substringBefore("\n    }\n")
        assertTrue(mayRun.contains("if (isSubAgent || fsSessionId.isEmpty()) return false"))
        assertTrue(mayRun.contains("if (!isEnabled(context)) return false"))
        assertTrue(mayRun.contains("if (PlanMode.isOn(context, fsSessionId)) return false"))
        val project = engine.substringAfter("fun projectSource(").substringBefore("\n    }\n")
        assertTrue(project.contains("active = projectState(context, dir, hash) == ProjectState.APPROVED"))
        assertTrue(engine.contains("File(context.applicationContext.filesDir, USER_DIR_NAME)"))
        assertEquals("hooks.d", HookEngine.USER_DIR_NAME)
        assertEquals(".minis/hooks.json", HookEngine.PROJECT_FILE)
    }

    @Test
    fun theViewModelCallsTheHarnessAroundEveryTool() {
        val vm = com.openminis.app.ProductionSources.read("ui/chat/ChatViewModel.kt")
        val exec = vm.substringAfter("private suspend fun executeTool(").substringBefore("return when (name) {")
        val plan = exec.indexOf("PlanMode.refusal(context, fsSessionId, name, argsJson)")
        val pre = exec.indexOf("HarnessM14.preTool(")
        assertTrue("the app's own refusals come first", plan in 0 until pre)
        assertTrue(vm.contains("com.openminis.app.agent.HarnessM14.afterTool("))
        assertTrue(vm.contains("com.openminis.app.agent.HarnessM14.onLoopStart("))
    }
}
