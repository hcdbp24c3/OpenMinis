package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m14-verify] The change / check classification and the once-per-turn reminder. */
class VerificationTrackerTest {

    private fun shell(command: String): String = org.json.JSONObject().put("command", command).toString()

    private fun file(path: String): String = org.json.JSONObject().put("path", path).toString()

    @Test
    fun commandsThatRunSomethingAreChecks() {
        val checks = listOf(
            "npm test",
            "npm run build",
            "./gradlew :app:testDebugUnitTest",
            "cd app && pytest -k parser",
            "python3 main.py",
            "node index.js",
            "make",
            "cargo build --release",
            "go test ./...",
            "sh scripts/check.sh",
            "timeout 60 make test",
            "CI=1 npm test",
            "git diff",
            "curl -s http://localhost:8080/health",
        )
        for (c in checks) assertTrue(c, VerificationRules.looksLikeCheck(c))
    }

    @Test
    fun ordinaryCommandsAreNotChecks() {
        val others = listOf("ls -la", "cat README.md", "npm install", "git add -A", "git commit -m msg", "mkdir -p out", "echo done", "")
        for (c in others) assertFalse(c, VerificationRules.looksLikeCheck(c))
    }

    @Test
    fun shellFileChangesAreRecognisedConservatively() {
        assertTrue(VerificationRules.looksLikeFileChange("sed -i 's/a/b/' src/main.c"))
        assertTrue(VerificationRules.looksLikeFileChange("echo hello > notes.txt"))
        assertTrue(VerificationRules.looksLikeFileChange("printf x >> src/a.txt"))
        assertTrue(VerificationRules.looksLikeFileChange("git apply fix.patch"))
        assertFalse(VerificationRules.looksLikeFileChange("ls > /dev/null"))
        assertFalse(VerificationRules.looksLikeFileChange("ls > /tmp/list.txt"))
        assertFalse(VerificationRules.looksLikeFileChange("make 2>&1"))
        assertFalse(VerificationRules.looksLikeFileChange("git status"))
        assertFalse(VerificationRules.looksLikeFileChange("mkdir build"))
    }

    @Test
    fun noChangeMeansNoReminder() {
        val t = VerificationTracker()
        t.onTool("file_read", file("/p/a.kt"), true, "text")
        t.onTool("shell_execute", shell("ls"), true, "a")
        assertFalse(t.takeReminder())
    }

    @Test
    fun aChangeWithoutACheckIsRemindedOnce() {
        val t = VerificationTracker()
        t.onTool("file_edit", file("/p/a.kt"), true, "ok")
        assertEquals(1, t.changesSinceCheck())
        assertEquals(listOf("/p/a.kt"), t.pendingPaths())
        assertTrue(t.takeReminder())
        assertFalse("never twice in one turn", t.takeReminder())
        t.onTool("file_edit", file("/p/b.kt"), true, "ok")
        assertFalse("still never twice", t.takeReminder())
    }

    @Test
    fun aCheckAfterTheChangeClearsIt() {
        val t = VerificationTracker()
        t.onTool("file_write", file("/p/a.kt"), true, "ok")
        t.onTool("shell_execute", shell("./gradlew test"), false, "FAILED (exit code: 1)")
        assertEquals(0, t.changesSinceCheck())
        assertFalse(t.takeReminder())
    }

    @Test
    fun aChangeAfterTheCheckCountsAgain() {
        val t = VerificationTracker()
        t.onTool("file_write", file("/p/a.kt"), true, "ok")
        t.onTool("shell_execute", shell("npm test"), true, "ok")
        t.onTool("file_edit", file("/p/a.kt"), true, "ok")
        assertTrue(t.takeReminder())
    }

    @Test
    fun aFailedEditIsNotAChangeAndARefusedCommandIsNotACheck() {
        val t = VerificationTracker()
        t.onTool("file_edit", file("/p/a.kt"), false, "Error: old_string not found")
        assertFalse(t.takeReminder())
        val u = VerificationTracker()
        u.onTool("file_edit", file("/p/a.kt"), true, "ok")
        u.onTool("shell_execute", shell("npm test"), false, "Error: the user declined this command. It was NOT run.")
        assertEquals(1, u.changesSinceCheck())
        u.onTool("shell_execute", shell("npm test"), false, "Refused: plan mode is on, and this command is not read-only.")
        assertTrue(u.takeReminder())
    }

    @Test
    fun reReadingEveryChangedFileCounts() {
        val t = VerificationTracker()
        t.onTool("file_edit", file("/p/a.kt"), true, "ok")
        t.onTool("file_edit", file("/p/b.kt"), true, "ok")
        t.onTool("file_read", file("/p/a.kt"), true, "text")
        assertEquals(2, t.changesSinceCheck())
        t.onTool("file_read", file("/p/b.kt"), true, "text")
        assertEquals(0, t.changesSinceCheck())
        assertFalse(t.takeReminder())
    }

    @Test
    fun reviewingTheDiffOrReadingTheFileInTheShellCounts() {
        val t = VerificationTracker()
        t.onTool("file_edit", file("/p/main.py"), true, "ok")
        t.onTool("turn_changes", "{}", true, "diff")
        assertFalse(t.takeReminder())
        val u = VerificationTracker()
        u.onTool("file_edit", file("/p/main.py"), true, "ok")
        u.onTool("shell_execute", shell("cat /p/main.py"), true, "text")
        assertFalse(u.takeReminder())
    }

    @Test
    fun aShellRewriteIsAChangeWithoutAPath() {
        val t = VerificationTracker()
        t.onTool("shell_execute", shell("sed -i 's/a/b/' src/x.c"), true, "(no output)")
        assertEquals(listOf(VerificationRules.SHELL_CHANGE), t.pendingPaths())
        assertTrue(t.takeReminder())
    }

    @Test
    fun resetStartsANewTurn() {
        val t = VerificationTracker()
        t.onTool("file_edit", file("/p/a.kt"), true, "ok")
        assertTrue(t.takeReminder())
        t.reset()
        assertFalse(t.takeReminder())
        t.onTool("file_edit", file("/p/a.kt"), true, "ok")
        assertTrue(t.takeReminder())
    }

    @Test
    fun markCheckedClearsWhatIsPending() {
        val t = VerificationTracker()
        t.onTool("file_edit", file("/p/a.kt"), true, "ok")
        t.markChecked()
        assertFalse(t.takeReminder())
    }

    @Test
    fun theTextNamesTheFilesAndIsAHiddenReminder() {
        val text = VerificationReminder.text(listOf("/p/a.kt", VerificationRules.SHELL_CHANGE))
        assertTrue(text.startsWith("<system-reminder>"))
        assertTrue(text.endsWith("</system-reminder>"))
        assertTrue(text.contains("/p/a.kt"))
        assertTrue(text.contains("unverified"))
        val shellOnly = VerificationReminder.text(listOf(VerificationRules.SHELL_CHANGE))
        assertTrue(shellOnly.contains("shell command"))
    }

    @Test
    fun theLoopAsksOnlyWhenTheTurnWouldEndCleanly() {
        val vm = com.openminis.app.ProductionSources.read("ui/chat/ChatViewModel.kt")
        val at = vm.indexOf("com.openminis.app.agent.HarnessM14.turnEndReminder(")
        assertTrue(at > 0)
        val gate = vm.substring(maxOf(0, at - 400), at)
        assertTrue(gate.contains("!isEmptyTurn && cleanStop && !userPromptWaiting"))
        // Placed after the scheduled-resume nudge and before the loop's normal exit.
        val loop = vm.substring(vm.indexOf("for (turn in 0 until turnCap)"))
        val mine = loop.indexOf("HarnessM14.turnEndReminder(")
        val exit = loop.indexOf("stopDiagExit = if (isEmptyTurn) \"empty-turn\" else \"no-tool-calls\"")
        assertTrue(mine in 1 until exit)
    }
}
