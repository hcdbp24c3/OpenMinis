package com.openminis.app.agent

import com.openminis.app.tools.GitHubTool
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch3-github] Reference parsing, branch naming, the fix prompt, tool rendering. */
class GitHubLoopTest {

    @Test
    fun `parse references`() {
        assertEquals(
            GitHubLoop.Ref("owner/repo", 42, GitHubLoop.Kind.ISSUE),
            GitHubLoop.parseRef("https://github.com/owner/repo/issues/42"),
        )
        assertEquals(
            GitHubLoop.Ref("owner/repo", 7, GitHubLoop.Kind.PULL),
            GitHubLoop.parseRef("github.com/owner/repo/pull/7/files"),
        )
        assertEquals(
            GitHubLoop.Ref("owner/repo", 9, null),
            GitHubLoop.parseRef("owner/repo#9"),
        )
        assertEquals(GitHubLoop.Ref(null, 123, null), GitHubLoop.parseRef("#123"))
        assertEquals(GitHubLoop.Ref(null, 123, null), GitHubLoop.parseRef("123"))
        assertNull(GitHubLoop.parseRef(""))
        assertNull(GitHubLoop.parseRef("fix the thing"))
        assertNull(GitHubLoop.parseRef("#0"))
        assertNull(GitHubLoop.parseRef("https://example.com/owner/repo/issues/1"))
        assertNull(GitHubLoop.parseRef("owner/repo#x"))
    }

    @Test
    fun `branch names are deterministic`() {
        assertEquals(
            "fix/issue-42",
            GitHubLoop.branchFor(GitHubLoop.Ref(null, 42, GitHubLoop.Kind.ISSUE)),
        )
        assertEquals(
            "fix/pr-7-fix-the-crash",
            GitHubLoop.branchFor(GitHubLoop.Ref("o/r", 7, GitHubLoop.Kind.PULL), "Fix the crash!"),
        )
        assertEquals("", GitHubLoop.slugify("!!!"))
        assertTrue(GitHubLoop.slugify("a ".repeat(60)).length <= 40)
    }

    @Test
    fun `fix prompt closes the loop and stops before merge`() {
        val prompt = GitHubLoop.fixPrompt(GitHubLoop.Ref("owner/repo", 42, GitHubLoop.Kind.ISSUE))
        assertTrue(prompt.contains("action=\"issue\""))
        assertTrue(prompt.contains("number=42"))
        assertTrue(prompt.contains("repo=\"owner/repo\""))
        assertTrue(prompt.contains("build_test"))
        assertTrue(prompt.contains("action=\"pr_create\""))
        assertTrue(prompt.contains("Closes owner/repo#42"))
        assertTrue(prompt.contains("Do not merge"))
        assertTrue(prompt.contains("wait for my approval"))
        val prPrompt = GitHubLoop.fixPrompt(GitHubLoop.Ref(null, 7, GitHubLoop.Kind.PULL))
        assertTrue(prPrompt.contains("pr_status"))
        assertTrue(prPrompt.contains("Do not merge"))
    }

    @Test
    fun `pr body skeleton`() {
        val body = GitHubLoop.prBody(
            GitHubLoop.Ref("o/r", 3, GitHubLoop.Kind.ISSUE),
            "Fixed the null check.",
            "./gradlew test — passed",
        )
        assertTrue(body.contains("Fixed the null check."))
        assertTrue(body.contains("## Tests"))
        assertTrue(body.contains("Closes o/r#3"))
    }

    @Test
    fun `tool slug validation`() {
        assertEquals("owner/repo", GitHubTool.slugOf("owner/repo"))
        assertEquals("owner/repo", GitHubTool.slugOf(" owner/repo.git "))
        assertNull(GitHubTool.slugOf("repo"))
        assertNull(GitHubTool.slugOf("a/b/c"))
        assertNull(GitHubTool.slugOf(""))
        assertNull(GitHubTool.slugOf(null))
    }

    @Test
    fun `render issue and pr`() {
        val issue = JSONObject(
            """{"number":42,"state":"open","title":"Crash on save","body":"Steps…",
               "html_url":"https://github.com/o/r/issues/42",
               "labels":[{"name":"bug"}]}""",
        )
        val text = GitHubTool.renderIssue(issue)
        assertTrue(text.startsWith("Issue #42 [open] Crash on save"))
        assertTrue(text.contains("Labels: bug"))
        val pr = JSONObject(
            """{"number":7,"state":"open","title":"Fix","head":{"ref":"fix/issue-42"},
               "base":{"ref":"main"},"mergeable":true,"draft":false}""",
        )
        val prText = GitHubTool.renderIssue(pr)
        assertTrue(prText.startsWith("Pull request #7"))
        assertTrue(prText.contains("Branch: fix/issue-42 -> main"))
        assertTrue(prText.contains("Mergeable: true"))
    }

    @Test
    fun `render checks`() {
        val status = JSONObject("""{"state":"success","total_count":1}""")
        val runs = JSONObject(
            """{"check_runs":[
                 {"name":"build","conclusion":"success"},
                 {"name":"test","conclusion":"failure"},
                 {"name":"lint","conclusion":null}]}""",
        )
        val text = GitHubTool.renderChecks(status, runs)
        assertTrue(text.contains("commit status: success (1)"))
        assertTrue(text.contains("checks: 1 passed, 1 failed, 1 pending"))
        assertTrue(text.contains("failed: test"))
        assertEquals("Checks: none reported yet.", GitHubTool.renderChecks(null, null))
    }

    @Test
    fun `open pr for head is found, closed ignored`() {
        val pulls = JSONArray(
            """[{"number":1,"state":"closed","head":{"ref":"fix/issue-42"}},
                {"number":2,"state":"open","head":{"ref":"other"}},
                {"number":3,"state":"open","head":{"ref":"fix/issue-42"}}]""",
        )
        assertEquals(3, GitHubTool.openPrForHead(pulls, "fix/issue-42")?.optInt("number"))
        assertNull(GitHubTool.openPrForHead(pulls, "nope"))
    }

    @Test
    fun `merge is refused in words`() {
        assertTrue(GitHubTool.mergeRefusal().contains("no merge action"))
        assertTrue(GitHubTool.mergeRefusal().contains("user's approval"))
    }

    @Test
    fun `plan mode refuses pr writes, allows reads`() {
        assertTrue(PlanMode.refusalFor("github", """{"action":"pr_create"}""") != null)
        assertTrue(PlanMode.refusalFor("github", """{"action":"pr_update"}""") != null)
        assertNull(PlanMode.refusalFor("github", """{"action":"issue"}"""))
        assertNull(PlanMode.refusalFor("github", """{"action":"pr_status"}"""))
        assertNull(PlanMode.refusalFor("lsp", """{"action":"definition"}"""))
    }
}
