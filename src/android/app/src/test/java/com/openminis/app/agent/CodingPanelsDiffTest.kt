package com.openminis.app.agent

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m10-diff] The script builders and parsers behind the upgraded
 * "Review changes" and Git screens, plus source guards for the safety rules
 * the screens keep.
 */
class CodingPanelsDiffTest {

    // ------------------------------------------------------------ shadow git

    @Test
    fun `one file is put back from the snapshot, quoted and literal`() {
        val script = ShadowGit.revertFileScript("s1", "/root/my app", "dir with space/it's.kt").orEmpty()
        assertTrue(script.startsWith(ShadowGit.preamble("s1", "/root/my app")))
        assertTrue(script.contains("p='dir with space/it'\\''s.kt'\n"))
        assertTrue(script.contains("git cat-file -e \"" + ShadowGit.REF + ":\$p\""))
        assertTrue(script.contains("git --literal-pathspecs checkout -q " + ShadowGit.REF + " -- \"\$p\""))
        assertTrue(script.contains("--diff-filter=A " + ShadowGit.REF + " -- \"\$p\""))
        assertTrue(script.contains("rm -f -- \"\$p\""))
        assertTrue(script.contains(ShadowGit.MARK_FILE_REVERTED))
        assertTrue(script.contains(ShadowGit.MARK_FILE_UNCHANGED))
        assertFalse("no bash-only syntax", script.contains("[[") || script.contains("<<<"))
        assertFalse(script.contains("rm -rf"))
        assertFalse("the per-file marker must not read as the revert-all marker", ShadowGit.MARK_FILE_REVERTED.contains(ShadowGit.MARK_REVERTED))
    }

    @Test
    fun `paths that could leave the project never reach a script`() {
        for (bad in listOf("", "/etc/passwd", "../x", "a/../../b", "a\nb", "a\rb", "a\u0000b")) {
            assertFalse(bad, ShadowGit.pathOk(bad))
            assertNull(bad, ShadowGit.revertFileScript("s", "/root/p", bad))
            assertNull(bad, ShadowGit.fileDiffScript("s", "/root/p", bad))
        }
        for (good in listOf("a.kt", "dir/a b.kt", "-rf", "..hidden", "a..b/c", "*.txt")) {
            assertTrue(good, ShadowGit.pathOk(good))
            assertNotNull(good, ShadowGit.revertFileScript("s", "/root/p", good))
        }
    }

    @Test
    fun `snapshot diffs list real paths and pin the prefixes`() {
        val diff = ShadowGit.diffScript("s", "/root/p")
        assertTrue(diff.contains("git diff --cached --numstat --no-renames " + ShadowGit.REF))
        assertTrue(diff.contains("git diff --cached --no-color --no-renames --src-prefix=a/ --dst-prefix=b/ " + ShadowGit.REF))
        assertTrue(ShadowGit.revertScript("s", "/root/p").contains("--no-renames --name-only --diff-filter=A"))
        val one = ShadowGit.fileDiffScript("s", "/root/p", "a b.kt").orEmpty()
        assertTrue(one.contains(ShadowGit.REF + " -- 'a b.kt' | head -c " + (ShadowGit.PATCH_MAX_BYTES + 1)))
        assertTrue(one.contains("--literal-pathspecs"))
    }

    @Test
    fun `one file's diff output is cut at the cap`() {
        assertNull(ShadowGit.parseFileDiff(ShadowGit.MARK_NONE + "\n"))
        val small = ShadowGit.parseFileDiff("noise\n" + ShadowGit.MARK_PATCH + "\ndiff --git a/a b/a\n")
        assertNotNull(small)
        assertEquals("diff --git a/a b/a\n", small!!.first)
        assertFalse(small.second)
        val big = ShadowGit.parseFileDiff(ShadowGit.MARK_PATCH + "\n" + "x".repeat(ShadowGit.PATCH_MAX_BYTES + 1))
        assertTrue(big!!.second)
        assertEquals(ShadowGit.PATCH_MAX_BYTES, big.first.length)
    }

    @Test
    fun `the file list is joined with the parsed patch, files past the cut have no diff`() {
        val changes = ShadowGit.Changes(
            files = listOf(
                ShadowGit.FileChange("a.kt", 1, 1, false),
                ShadowGit.FileChange("img.png", 0, 0, true),
                ShadowGit.FileChange("late.kt", 40, 2, false),
            ),
            patch = "diff --git a/a.kt b/a.kt\n--- a/a.kt\n+++ b/a.kt\n@@ -1 +1 @@\n-x\n+y\n" +
                "diff --git a/img.png b/img.png\nBinary files a/img.png and b/img.png differ\n",
            truncated = true,
        )
        val files = ShadowGit.reviewFiles(changes)
        assertEquals(listOf("a.kt", "img.png", "late.kt"), files.map { it.path })
        assertNotNull(files[0].diff)
        assertEquals(1, files[0].diff!!.added)
        assertTrue(files[1].binary)
        assertTrue(files[1].diff!!.incomplete)
        assertNull(files[2].diff)
        assertEquals(40, files[2].added)
    }

    @Test
    fun `numstat names git quoted are read back`() {
        val files = ShadowGit.parseNumstat("1\t0\t\"we\\\"ird.txt\"\n")
        assertEquals(listOf(ShadowGit.FileChange("we\"ird.txt", 1, 0, false)), files)
    }

    @Test
    fun `the review screen knows why there is nothing to show`() {
        assertEquals(ShadowGit.SnapshotState.NOT_YET, ShadowGit.snapshotState(null))
        assertEquals(ShadowGit.SnapshotState.NOT_YET, ShadowGit.snapshotState(ShadowGit.Turn(pending = true)))
        assertEquals(ShadowGit.SnapshotState.UNAVAILABLE, ShadowGit.snapshotState(ShadowGit.Turn(pending = false, dir = null)))
        assertEquals(ShadowGit.SnapshotState.READY, ShadowGit.snapshotState(ShadowGit.Turn(pending = false, dir = "/root/p")))
    }

    // ------------------------------------------------------------- git panel

    @Test
    fun `status reads the upstream and how far ahead and behind the branch is`() {
        val out = GitPanel.MARK_TRACK + "\norigin/main\n2\t1\n" + GitPanel.MARK_BRANCH + "\nmain\n" + GitPanel.MARK_REMOTE + "\n" +
            GitPanel.MARK_BASE + "\n" + GitPanel.MARK_BRANCHES + "\nmain\n" + GitPanel.MARK_STATUS + "\n" + GitPanel.MARK_DIFF + "\n"
        val s = GitPanel.parseStatus(out)
        assertTrue(s.isRepo)
        assertEquals("main", s.branch)
        assertEquals("origin/main", s.upstream)
        assertEquals(2, s.ahead)
        assertEquals(1, s.behind)
        assertEquals("↑2 ↓1", GitPanel.aheadBehindLabel(s))
        assertEquals("", GitPanel.aheadBehindLabel(s.copy(ahead = 0, behind = 0)))
        assertEquals("↓3", GitPanel.aheadBehindLabel(s.copy(ahead = 0, behind = 3)))
    }

    @Test
    fun `a branch with no upstream or a repository with no commits parses to unknown`() {
        val none = GitPanel.MARK_TRACK + "\n" + GitPanel.MARK_BRANCH + "\nmain\n" + GitPanel.MARK_REMOTE + "\n" +
            GitPanel.MARK_BASE + "\n" + GitPanel.MARK_BRANCHES + "\n" + GitPanel.MARK_STATUS + "\n?? a.txt\n" + GitPanel.MARK_DIFF + "\n"
        val s = GitPanel.parseStatus(none)
        assertTrue(s.isRepo)
        assertEquals("main", s.branch)
        assertEquals("", s.upstream)
        assertEquals(-1, s.ahead)
        assertEquals(-1, s.behind)
        assertEquals("", GitPanel.aheadBehindLabel(s))
        assertEquals(1, s.files.size)
        // Output from before the track section existed still parses.
        val old = GitPanel.MARK_BRANCH + "\ndev\n" + GitPanel.MARK_REMOTE + "\n" + GitPanel.MARK_BASE + "\n" +
            GitPanel.MARK_BRANCHES + "\ndev\n" + GitPanel.MARK_STATUS + "\n" + GitPanel.MARK_DIFF + "\n"
        assertEquals("", GitPanel.parseStatus(old).upstream)
        assertEquals("dev", GitPanel.parseStatus(old).branch)
    }

    @Test
    fun `the status script asks for the upstream before the branch and cannot fail on it`() {
        val script = GitPanel.statusScript("/root/p")
        val track = script.indexOf("echo " + GitPanel.MARK_TRACK)
        val branch = script.indexOf("echo " + GitPanel.MARK_BRANCH)
        assertTrue(track in 1 until branch)
        assertTrue(script.contains("git rev-parse --abbrev-ref --symbolic-full-name '@{upstream}' 2>/dev/null\n"))
        assertTrue(script.contains("git rev-list --left-right --count 'HEAD...@{upstream}' 2>/dev/null\n"))
        assertTrue(script.contains("--src-prefix=a/ --dst-prefix=b/ HEAD"))
    }

    @Test
    fun `files are grouped into staged, changes and untracked`() {
        val files = listOf(
            GitPanel.FileStatus("M ", "staged.kt"),
            GitPanel.FileStatus(" M", "changed.kt"),
            GitPanel.FileStatus("MM", "both.kt"),
            GitPanel.FileStatus("??", "new.txt"),
            GitPanel.FileStatus("A ", "added.kt"),
            GitPanel.FileStatus(" D", "gone.kt"),
            GitPanel.FileStatus("R ", "moved.kt"),
            GitPanel.FileStatus("UU", "conflict.kt"),
            GitPanel.FileStatus("!!", "ignored.log"),
            GitPanel.FileStatus("", "broken"),
        )
        val g = GitPanel.groups(files)
        assertEquals(listOf("staged.kt", "both.kt", "added.kt", "moved.kt"), g.staged.map { it.path })
        assertEquals(listOf('M', 'M', 'A', 'R'), g.staged.map { it.letter })
        assertEquals(listOf("changed.kt", "both.kt", "gone.kt", "conflict.kt"), g.changes.map { it.path })
        assertEquals(listOf('M', 'M', 'D', 'U'), g.changes.map { it.letter })
        assertEquals(listOf("new.txt"), g.untracked.map { it.path })
        assertEquals(9, g.total)
        assertEquals("STAGED:both.kt", g.staged[1].key)
        assertEquals("CHANGES:both.kt", g.changes[1].key)
        val empty = GitPanel.groups(emptyList())
        assertEquals(0, empty.total)
    }

    @Test
    fun `stage all and unstage all never touch the work tree`() {
        val stage = GitPanel.stageAllScript("/root/my app")
        assertTrue(stage.contains("cd '/root/my app' || exit 97"))
        assertTrue(stage.contains("git add -A 2>&1"))
        val unstage = GitPanel.unstageAllScript("/root/p")
        assertTrue(unstage.contains("git reset -q 2>&1"))
        assertTrue(unstage.contains("git rm -q --cached -r -- . 2>&1"))
        assertFalse(unstage.contains("--hard"))
        assertFalse(unstage.contains("checkout"))
        assertFalse(unstage.contains("clean"))
    }

    @Test
    fun `one file's diff follows the group it is listed in`() {
        val staged = GitPanel.fileDiffScript("/root/p", "a b.kt", GitPanel.Group.STAGED).orEmpty()
        assertTrue(staged.contains("diff --cached --no-color --src-prefix=a/ --dst-prefix=b/ -- 'a b.kt'"))
        val changes = GitPanel.fileDiffScript("/root/p", "a b.kt", GitPanel.Group.CHANGES).orEmpty()
        assertTrue(changes.contains("git --literal-pathspecs diff --no-color --src-prefix=a/ --dst-prefix=b/ -- 'a b.kt'"))
        assertFalse(changes.contains("--cached"))
        val untracked = GitPanel.fileDiffScript("/root/p", "it's new.txt", GitPanel.Group.UNTRACKED).orEmpty()
        assertTrue(untracked.contains("--no-index --src-prefix=a/ --dst-prefix=b/ -- /dev/null 'it'\\''s new.txt'"))
        for (s in listOf(staged, changes, untracked)) {
            assertTrue(s.contains("echo " + GitPanel.MARK_FILE_DIFF))
            assertTrue(s.contains("| head -c " + (GitPanel.DIFF_MAX_BYTES + 1)))
        }
        assertNull(GitPanel.fileDiffScript("/root/p", "a\nb", GitPanel.Group.CHANGES))
        val parsed = GitPanel.parseFileDiff("x\n" + GitPanel.MARK_FILE_DIFF + "\ndiff --git a/a b/a\n+x\n")
        assertEquals("diff --git a/a b/a\n+x", parsed.first)
        assertFalse(parsed.second)
        val cut = GitPanel.parseFileDiff(GitPanel.MARK_FILE_DIFF + "\n" + "y".repeat(GitPanel.DIFF_MAX_BYTES + 5))
        assertTrue(cut.second)
        assertEquals(GitPanel.DIFF_MAX_BYTES, cut.first.length)
    }

    // ---------------------------------------------------------- source guards

    @Test
    fun `no git panel command forces, resets hard, cleans or discards`() {
        val src = ProductionSources.read("agent/GitPanel.kt")
        for (banned in listOf("--force", "push -f", "+HEAD", "--hard", "git clean", "git checkout", "git restore", "git stash", "branch -D")) {
            assertFalse("GitPanel.kt must not contain: $banned", src.contains(banned))
        }
        val ui = ProductionSources.read("ui/chat/GitPanelUi.kt")
        for (banned in listOf("--force", "--hard", "git clean", "tokenFor", "ExecutionCoordinator")) {
            assertFalse("GitPanelUi.kt must not contain: $banned", ui.contains(banned))
        }
        assertTrue("git init runs only from the confirm dialog", ui.contains("confirmInit"))
        assertEquals("git init is started in exactly one place", 1, Regex("GitPanel\\.init\\(").findAll(ui).count())
    }

    @Test
    fun `reverting asks first, for everything and for one file`() {
        val ui = ProductionSources.read("ui/chat/ReviewChangesUi.kt")
        assertEquals("revert-all is started in exactly one place", 1, Regex("ShadowGit\\.revert\\(").findAll(ui).count())
        assertEquals("one-file revert is started in exactly one place", 1, Regex("ShadowGit\\.revertFile\\(").findAll(ui).count())
        val confirmAll = ui.indexOf("if (confirmRevertAll)")
        val revertAll = ui.indexOf("ShadowGit.revert(")
        val confirmOne = ui.indexOf("if (pendingRevertPath != null)")
        val revertOne = ui.indexOf("ShadowGit.revertFile(")
        assertTrue("revert-all sits inside its confirm dialog", confirmAll in 1 until revertAll)
        assertTrue("one-file revert sits inside its confirm dialog", confirmOne in 1 until revertOne)
        assertTrue(ui.contains("confirmRevertAll = true"))
        assertTrue(ui.contains("confirmRevertPath = "))
    }

    @Test
    fun `the coding bar opens panels on request and no longer hides when there is nothing else`() {
        val bar = ProductionSources.read("ui/chat/CodingBarUi.kt")
        assertTrue(bar.contains("CodingPanels.request.collectAsState()"))
        assertTrue(bar.contains("CodingPanels.touched.collectAsState()"))
        assertTrue(bar.contains("CodingPanels.consume("))
        assertTrue(bar.contains("CodingPanels.CHANGES"))
        assertTrue(bar.contains("CodingPanels.GIT"))
        assertFalse("the early return made the panels unreachable", bar.contains("projectDir == null) return"))
        assertTrue(bar.contains("SessionProject.DEFAULT_DIR"))
        assertTrue(bar.contains("internal fun SessionCodingBar(\n    sessionId: () -> String,\n    modifier: Modifier = Modifier,\n)"))
    }
}
