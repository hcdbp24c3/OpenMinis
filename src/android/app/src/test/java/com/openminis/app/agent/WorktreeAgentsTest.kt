package com.openminis.app.agent

import com.openminis.app.agent.jobs.HelperRunner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch4-worktree] Naming, arg remapping, script shape, outcome parsing. */
class WorktreeAgentsTest {

    private val info = WorktreeAgents.Info(
        jobId = "job12345", childSessionId = "child", parentSessionId = "parent",
        projectDir = "/var/minis/workspace/repo/app",
        repoRoot = "/var/minis/workspace/repo",
        worktreeRoot = "/root/.cache/minis-worktrees/parent/job12345",
        childDir = "/root/.cache/minis-worktrees/parent/job12345/app",
        branch = "minis/fix-thing-job12345",
        baseCommit = "abc123",
        status = WorktreeAgents.Status.RUNNING,
    )

    @Test
    fun `slug and branch are deterministic and safe`() {
        assertEquals("fix-the-thing", WorktreeAgents.slug("Fix the thing!"))
        assertEquals("agent", WorktreeAgents.slug("!!!"))
        assertTrue(WorktreeAgents.slug("a ".repeat(60)).length <= 32)
        assertEquals(
            "minis/fix-thing-abcdef12",
            WorktreeAgents.branchName("Fix thing", "abcdef12-3456"),
        )
        assertEquals(
            "/root/.cache/minis-worktrees/p_1/j_2",
            WorktreeAgents.worktreeRoot("p/1", "j/2"),
        )
    }

    @Test
    fun `isolation parses only worktree as isolated`() {
        assertTrue(HelperRunner.parseArgs("""{"task":"x","isolation":"worktree"}""").worktreeIsolated)
        assertTrue(HelperRunner.parseArgs("""{"task":"x","isolation":" Worktree "}""").worktreeIsolated)
        assertFalse(HelperRunner.parseArgs("""{"task":"x"}""").worktreeIsolated)
        assertFalse(HelperRunner.parseArgs("""{"task":"x","isolation":"shared"}""").worktreeIsolated)
        assertFalse(HelperRunner.parseArgs("""{"task":"x","isolation":"banana"}""").worktreeIsolated)
    }

    @Test
    fun `paths under the parent project remap into the worktree`() {
        assertEquals(info.childDir, WorktreeAgents.remapPath(info.projectDir, info))
        assertEquals(
            info.childDir + "/src/Main.kt",
            WorktreeAgents.remapPath(info.projectDir + "/src/Main.kt", info),
        )
        assertEquals(
            info.worktreeRoot + "/README.md",
            WorktreeAgents.remapPath(info.repoRoot + "/README.md", info),
        )
        assertEquals("/etc/hosts", WorktreeAgents.remapPath("/etc/hosts", info))
        // A sibling sharing a prefix is not inside the project.
        assertEquals(
            "/var/minis/workspace/repo2/x",
            WorktreeAgents.remapPath("/var/minis/workspace/repo2/x", info),
        )
    }

    @Test
    fun `tool arguments are redirected`() {
        val file = JSONObject(
            WorktreeAgents.remapArgs(
                "file_edit",
                """{"path":"${info.projectDir}/src/A.kt","old_string":"x"}""",
                info,
            )
        )
        assertEquals(info.childDir + "/src/A.kt", file.optString("path"))

        val grep = JSONObject(WorktreeAgents.remapArgs("grep", """{"pattern":"x"}""", info))
        assertEquals(info.childDir, grep.optString("path"))
        val grepRel = JSONObject(
            WorktreeAgents.remapArgs("grep", """{"pattern":"x","path":"src"}""", info)
        )
        assertEquals(info.childDir + "/src", grepRel.optString("path"))

        val shell = JSONObject(
            WorktreeAgents.remapArgs(
                "shell_execute",
                """{"command":"cd ${info.projectDir} && ls ${info.repoRoot}"}""",
                info,
            )
        )
        assertEquals("cd ${info.childDir} && ls ${info.worktreeRoot}", shell.optString("command"))

        val job = JSONObject(WorktreeAgents.remapArgs("shell_job", """{"command":"make"}""", info))
        assertEquals(info.childDir, job.optString("cwd"))

        // Unrelated args pass through byte-identical.
        val untouched = """{"pattern":"x","path":"/etc"}"""
        assertEquals(untouched, WorktreeAgents.remapArgs("grep", untouched, info))
        assertEquals("not json", WorktreeAgents.remapArgs("grep", "not json", info))
    }

    @Test
    fun `create script carries dirty state and pins a baseline`() {
        val script = WorktreeAgents.createScript(info.projectDir, info.worktreeRoot, info.branch)
        assertTrue(script.contains("worktree add"))
        assertTrue(script.contains("diff --binary HEAD"))
        assertTrue(script.contains("ls-files --others --exclude-standard"))
        assertTrue(script.contains("minis worktree baseline"))
        assertTrue(script.contains(WorktreeAgents.MARK_READY))
        assertTrue(script.contains(WorktreeAgents.MARK_NOT_REPO))
        assertTrue(script.contains(WorktreeAgents.MARK_NO_HEAD))
    }

    @Test
    fun `create outcomes parse`() {
        val ok = WorktreeAgents.parseCreate(
            "MINIS_WT_REL app\nMINIS_WT_READY abc123 /var/minis/workspace/repo\n",
            info.projectDir,
        )
        assertTrue(ok.ok)
        assertEquals("abc123", ok.baseCommit)
        assertEquals("/var/minis/workspace/repo", ok.repoRoot)
        assertEquals("app", ok.rel)

        assertFalse(WorktreeAgents.parseCreate("MINIS_WT_NOT_REPO\n", info.projectDir).ok)
        assertTrue(
            WorktreeAgents.parseCreate("MINIS_WT_NOT_REPO\n", info.projectDir)
                .refusal.contains("not inside a git repository")
        )
        assertTrue(
            WorktreeAgents.parseCreate("MINIS_WT_NO_HEAD\n", info.projectDir)
                .refusal.contains("no commit yet")
        )
        assertFalse(WorktreeAgents.parseCreate("", info.projectDir).ok)
    }

    @Test
    fun `merge script checks before applying and cleans only on success`() {
        val script = WorktreeAgents.mergeScript(info)
        val checkAt = script.indexOf("apply --check")
        val applyAt = script.indexOf("apply --binary")
        assertTrue(checkAt in 0 until applyAt)
        assertTrue(script.contains(WorktreeAgents.MARK_CONFLICT))
        assertTrue(script.contains("worktree remove --force"))
        assertTrue(script.contains("branch -D"))
    }

    @Test
    fun `merge outcomes parse`() {
        val merged = WorktreeAgents.parseMerge(
            "MINIS_WT_MERGED\nMINIS_WT_FILES\nsrc/A.kt\nsrc/B.kt\nMINIS_WT_CLEANED\n"
        )
        assertEquals(WorktreeAgents.Status.MERGED, merged.status)
        assertEquals(listOf("src/A.kt", "src/B.kt"), merged.files)

        val conflict = WorktreeAgents.parseMerge(
            "MINIS_WT_CONFLICT\nMINIS_WT_FILES\nsrc/A.kt\nMINIS_WT_DETAIL\nerror: patch failed\n"
        )
        assertEquals(WorktreeAgents.Status.CONFLICT, conflict.status)
        assertEquals(listOf("src/A.kt"), conflict.files)
        assertTrue(conflict.detail.contains("patch failed"))

        assertEquals(
            WorktreeAgents.Status.NO_CHANGES,
            WorktreeAgents.parseMerge("MINIS_WT_NO_CHANGES\nMINIS_WT_CLEANED\n").status,
        )
        assertEquals(
            WorktreeAgents.Status.FAILED,
            WorktreeAgents.parseMerge("MINIS_WT_GONE\n").status,
        )
    }

    @Test
    fun `info round trips through json and reports`() {
        val back = WorktreeAgents.Info.fromJson(info.toJson())
        assertEquals(info.copy(updatedAtMs = back!!.updatedAtMs), back)
        assertTrue(info.reportLine().contains(info.childDir))
        val conflict = info.copy(
            status = WorktreeAgents.Status.CONFLICT,
            files = listOf("src/A.kt"),
            detail = "error: patch failed",
        )
        assertTrue(conflict.reportLine().contains("NOTHING was merged"))
        assertTrue(conflict.reportLine().contains(info.branch))
    }
}
