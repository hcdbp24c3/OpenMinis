package com.openminis.app.tools

import com.openminis.app.agent.ShellJobRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** [T-coding-m14-jobs] Limits, the wrapper script, log slicing and the tool contract. */
class ShellJobToolTest {

    @Test
    fun limitsRefuseWithAReasonTheModelCanActOn() {
        assertNull(ShellJobRules.startRefusal(0, 0))
        assertNull(ShellJobRules.startRefusal(ShellJobRules.MAX_RUNNING_PER_SESSION - 1, ShellJobRules.MAX_RUNNING_TOTAL - 1))
        val perSession = ShellJobRules.startRefusal(ShellJobRules.MAX_RUNNING_PER_SESSION, ShellJobRules.MAX_RUNNING_PER_SESSION)
        assertTrue(perSession!!.contains("kill"))
        assertTrue(perSession.contains("nothing was started"))
        val total = ShellJobRules.startRefusal(0, ShellJobRules.MAX_RUNNING_TOTAL)
        assertTrue(total!!.contains("Nothing was started"))
    }

    @Test
    fun timeoutsAndReadSizesAreClamped() {
        assertEquals(ShellJobRules.DEFAULT_TIMEOUT_S, ShellJobRules.clampTimeout(0))
        assertEquals(ShellJobRules.DEFAULT_TIMEOUT_S, ShellJobRules.clampTimeout(-5))
        assertEquals(5, ShellJobRules.clampTimeout(1))
        assertEquals(600, ShellJobRules.clampTimeout(600))
        assertEquals(ShellJobRules.MAX_TIMEOUT_S, ShellJobRules.clampTimeout(999_999))
        assertEquals(ShellJobRules.DEFAULT_READ_CHARS, ShellJobRules.clampReadChars(0))
        assertEquals(ShellJobRules.MAX_READ_CHARS, ShellJobRules.clampReadChars(1_000_000))
    }

    @Test
    fun theWrapperSendsAllOutputToTheLogAndKeepsTheSessionId() {
        val script = ShellJobRules.wrap("npm run dev\n# comment", "/var/minis/workspace/app", "/var/minis/offloads/jobs/job-1-5.log", "abc-123")
        val lines = script.split("\n")
        assertEquals("export MINIS_CHAT_SESSION_ID='abc-123'", lines[0])
        assertEquals("cd '/var/minis/workspace/app' || exit 97", lines[1])
        assertEquals("(", lines[2])
        assertEquals("npm run dev", lines[3])
        assertEquals("# comment", lines[4])
        assertEquals(") > '/var/minis/offloads/jobs/job-1-5.log' 2>&1", lines[5])
    }

    @Test
    fun readSliceReturnsNewOutputAndTheNextOffset() {
        val file = File.createTempFile("job", ".log")
        try {
            file.writeText("line one\nline two\n")
            val first = ShellJobRules.readSlice(file, 0L, 1000)
            assertEquals("line one\nline two\n", first.text)
            assertEquals(0L, first.from)
            assertEquals(18L, first.next)
            assertEquals(0L, first.skipped)

            val none = ShellJobRules.readSlice(file, first.next, 1000)
            assertEquals("", none.text)
            assertEquals(18L, none.next)

            file.appendText("line three\n")
            val more = ShellJobRules.readSlice(file, first.next, 1000)
            assertEquals("line three\n", more.text)
            assertEquals(29L, more.next)

            val beyond = ShellJobRules.readSlice(file, 5_000L, 1000)
            assertEquals("an offset past the end is clamped", "", beyond.text)
            assertEquals(29L, beyond.from)
            val negative = ShellJobRules.readSlice(file, -4L, 1000)
            assertEquals(0L, negative.from)
        } finally {
            file.delete()
        }
    }

    @Test
    fun readSliceKeepsTheNewestPartWhenThereIsTooMuch() {
        val file = File.createTempFile("job", ".log")
        try {
            val sb = StringBuilder()
            for (i in 0 until 400) sb.append("row ").append(i).append('\n')
            file.writeText(sb.toString())
            val slice = ShellJobRules.readSlice(file, 0L, 300)
            assertTrue(slice.text.length <= 300)
            assertTrue(slice.text.endsWith("row 399\n"))
            assertTrue("starts on a whole line", slice.text.startsWith("row "))
            assertTrue(slice.skipped > 0)
            assertEquals(file.length(), slice.next)
            assertEquals(file.length(), slice.skipped + slice.text.toByteArray(Charsets.UTF_8).size.toLong())
        } finally {
            file.delete()
        }
    }

    @Test
    fun aMissingLogReadsAsEmpty() {
        val slice = ShellJobRules.readSlice(File("/nonexistent/dir/job.log"), 0L, 100)
        assertEquals("", slice.text)
        assertEquals(0L, slice.size)
    }

    @Test
    fun statusAndAgeReadNaturally() {
        assertEquals("running", ShellJobRules.statusText(ShellJobRules.Status.RUNNING, null, null))
        assertEquals("exited with code 2", ShellJobRules.statusText(ShellJobRules.Status.EXITED, 2, null))
        assertEquals("stopped (stopped by the agent)", ShellJobRules.statusText(ShellJobRules.Status.KILLED, 137, "stopped by the agent"))
        assertEquals("stopped at its time limit", ShellJobRules.statusText(ShellJobRules.Status.TIMED_OUT, 124, null))
        assertEquals("42s", ShellJobRules.age(42_000))
        assertEquals("2m 5s", ShellJobRules.age(125_000))
        assertEquals("1h 1m", ShellJobRules.age(3_660_000))
        assertEquals("abc…", ShellJobRules.oneLine("abc\ndef", 3))
    }

    @Test
    fun theToolContract() {
        val def = ShellJobTool.definition()
        assertEquals("shell_job", def.name)
        assertEquals(listOf("tool_title", "action"), def.required)
        assertEquals(listOf("start", "list", "output", "kill"), def.parameters["action"]!!.enumValues)
        for (key in listOf("tool_title", "action", "command", "job_id", "timeout", "offset")) {
            assertTrue(key, def.parameters.containsKey(key))
        }
        assertTrue(def.description.length < 1200)
        assertFalse(def.description.contains("$"))
        assertTrue(ShellJobTool.unknownAction("pause").contains("start, list, output, kill"))
        assertTrue(ShellJobTool.unknownJob("job-9", listOf("job-1")).contains("job-1"))
        assertTrue(ShellJobTool.unknownJob("job-9", emptyList()).contains("no jobs"))
    }

    @Test
    fun offeredOnlyToTheMainAgentAndOnlyWhenSwitchedOn() {
        val off = AgentTools.makeAgentTools().map { it.name }
        assertFalse("off by default so every other caller is unchanged", off.contains(ShellJobTool.NAME))
        val on = AgentTools.makeAgentTools(shellJobEnabled = true).map { it.name }
        assertTrue(on.contains(ShellJobTool.NAME))
        val helper = AgentTools.makeAgentTools(isHelper = true, shellJobEnabled = true).map { it.name }
        assertFalse(helper.contains(ShellJobTool.NAME))
    }

    @Test
    fun startIsGatedLikeShellExecuteAndJobsEndWithTheConversation() {
        val tool = com.openminis.app.ProductionSources.read("tools/ShellJobTool.kt")
        val start = tool.substringAfter("private suspend fun start(")
        val plan = start.indexOf("PlanMode.refusal(context, fsSessionId, \"shell_execute\", argsJson)")
        val approval = start.indexOf("ShellApproval.check(")
        val run = start.indexOf("ShellJobs.start(")
        assertTrue(plan in 0 until approval)
        assertTrue(approval < run)
        assertTrue(tool.contains("if (isSubAgent) return ToolExecutionResult(SUB_AGENT_REFUSAL"))
        assertTrue(tool.contains("HarnessOutput.forModel(context, clean)"))

        val vm = com.openminis.app.ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("com.openminis.app.tools.ShellJobTool.execute(argsJson, context, activeSessionId, fsSessionId, isSubAgent = helperConfig != null)"))
        assertTrue(vm.contains("shellJobEnabled = com.openminis.app.agent.ShellJobs.isEnabled(context)"))
        val cleared = vm.substringAfter("override fun onCleared()")
        assertTrue(cleared.substringBefore("ExecutionCoordinator.sessionDidTerminate(activeSessionId)").contains("ShellJobs.killSession("))
    }

    @Test
    fun thePromptMentionsTheToolInTheStaticText() {
        val playbook = com.openminis.app.agent.CodingPrompt.TOOL_PLAYBOOK
        assertTrue(playbook.contains("shell_job"))
        assertTrue(playbook.length < 1900)
        assertTrue(com.openminis.app.agent.CodingPrompt.BASE_SECTION.length < 6000)
    }
}
