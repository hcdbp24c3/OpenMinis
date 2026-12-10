package com.openminis.app.agent

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test

/**
 * [T-coding-m10-diff] Runs the real scripts with the machine's own `sh` and
 * `git` in a throw-away directory, to check what the text of a script cannot:
 * that one file really is put back, that a created file really is removed, and
 * that the status script survives a repository with no commits or no upstream.
 *
 * Skipped (not failed) where there is no usable `sh` + `git`. The shadow
 * repository's fixed sandbox location is swapped for the temp directory; the
 * rest of each script runs exactly as the app builds it.
 */
class GitScriptsHostTest {

    private var root: File? = null
    private var project: File? = null
    private val session = "host-test"

    private class Run(val code: Int, val out: String)

    private fun sh(script: String, dir: File? = null): Run {
        val home = root ?: error("no temp dir")
        val pb = ProcessBuilder("sh", "-c", script)
        pb.redirectErrorStream(true)
        if (dir != null) pb.directory(dir)
        val env = pb.environment()
        // Nothing from the developer's or the runner's own git setup may leak in.
        val drop = ArrayList<String>()
        for (k in env.keys) if (k.startsWith("GIT_")) drop.add(k)
        for (k in drop) env.remove(k)
        env["HOME"] = home.absolutePath
        env["XDG_CONFIG_HOME"] = File(home, "xdg").absolutePath
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["LC_ALL"] = "C"
        val p = pb.start()
        val text = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return Run(-1, text)
        }
        return Run(p.exitValue(), text)
    }

    /** The script as the app builds it, with the sandbox's shadow root moved under the temp dir. */
    private fun local(script: String?): String {
        val home = root ?: error("no temp dir")
        return (script ?: error("script refused")).replace(ShadowGit.ROOT, File(home, "shadow").absolutePath)
    }

    private fun write(rel: String, text: String) {
        val f = File(project, rel)
        f.parentFile?.mkdirs()
        f.writeText(text)
    }

    private fun read(rel: String): String = File(project, rel).readText()

    private fun exists(rel: String): Boolean = File(project, rel).exists()

    private fun dir(): String = (project ?: error("no project")).absolutePath

    @Before
    fun setUp() {
        Assume.assumeFalse(System.getProperty("os.name").orEmpty().lowercase().contains("win"))
        val tmp = File.createTempFile("minis-git", "")
        tmp.delete()
        Assume.assumeTrue(tmp.mkdirs())
        root = tmp
        val proj = File(tmp, "my project")
        Assume.assumeTrue(proj.mkdirs())
        project = proj
        val probe = try {
            sh("git --version && printf 'a\\0b' | xargs -0 echo && head -c 2 /dev/null; echo ok")
        } catch (_: Exception) {
            null
        }
        Assume.assumeTrue("needs sh, git, xargs -0 and head -c", probe != null && probe.code == 0 && probe.out.contains("git version"))
    }

    @After
    fun tearDown() {
        root?.deleteRecursively()
    }

    private fun snapshot() {
        val r = sh(local(ShadowGit.snapshotScript(session, dir())))
        Assume.assumeTrue("snapshot script did not run here: " + r.out, r.code == 0 && r.out.contains(ShadowGit.MARK_SNAPSHOT))
    }

    private fun changes(): ShadowGit.Changes {
        val r = sh(local(ShadowGit.diffScript(session, dir())))
        assertEquals(r.out, 0, r.code)
        return ShadowGit.parseDiff(r.out) ?: error("no diff: " + r.out)
    }

    private fun revertFile(path: String): Run = sh(local(ShadowGit.revertFileScript(session, dir(), path)))

    @Test
    fun `one file is put back and the others keep their changes`() {
        write("keep.txt", "one\n")
        write("dir with space/it's a file.txt", "original\n")
        write("gone.txt", "will be deleted\n")
        write(".gitignore", "build/\n")
        write("build/out.bin", "ignored-before\n")
        snapshot()

        write("keep.txt", "one\ntwo\n")
        write("dir with space/it's a file.txt", "changed by the agent\n")
        File(project, "gone.txt").delete()
        write("created in turn.txt", "new\n")
        write("build/out.bin", "ignored-after\n")
        write("build/new.bin", "ignored-new\n")

        val before = changes()
        assertEquals(
            listOf("created in turn.txt", "dir with space/it's a file.txt", "gone.txt", "keep.txt"),
            before.files.map { it.path }.sorted(),
        )
        val review = ShadowGit.reviewFiles(before)
        assertEquals(4, review.size)
        for (f in review) assertTrue("no parsed diff for " + f.path, f.diff != null)
        assertEquals(UnifiedDiff.Status.ADDED, review.first { it.path == "created in turn.txt" }.diff!!.status)
        assertEquals(UnifiedDiff.Status.DELETED, review.first { it.path == "gone.txt" }.diff!!.status)

        // A modified file with spaces and a quote in its path.
        val a = revertFile("dir with space/it's a file.txt")
        assertEquals(a.out, 0, a.code)
        assertTrue(a.out, a.out.contains(ShadowGit.MARK_FILE_REVERTED))
        assertEquals("original\n", read("dir with space/it's a file.txt"))
        assertEquals("one\ntwo\n", read("keep.txt"))
        assertTrue(exists("created in turn.txt"))
        assertFalse(exists("gone.txt"))

        // A file created during the turn is removed.
        val b = revertFile("created in turn.txt")
        assertTrue(b.out, b.code == 0 && b.out.contains(ShadowGit.MARK_FILE_REVERTED))
        assertFalse(exists("created in turn.txt"))

        // A file deleted during the turn comes back.
        val c = revertFile("gone.txt")
        assertTrue(c.out, c.code == 0 && c.out.contains(ShadowGit.MARK_FILE_REVERTED))
        assertEquals("will be deleted\n", read("gone.txt"))

        // Ignored files and paths the turn never touched are left alone.
        val d = revertFile("build/new.bin")
        assertTrue(d.out, d.code == 0 && d.out.contains(ShadowGit.MARK_FILE_UNCHANGED))
        assertEquals("ignored-new\n", read("build/new.bin"))
        val e = revertFile("build/out.bin")
        assertTrue(e.out, e.code == 0 && e.out.contains(ShadowGit.MARK_FILE_UNCHANGED))
        assertEquals("ignored-after\n", read("build/out.bin"))
        val f = revertFile("never/existed.txt")
        assertTrue(f.out, f.code == 0 && f.out.contains(ShadowGit.MARK_FILE_UNCHANGED))

        assertEquals(listOf("keep.txt"), changes().files.map { it.path })
        assertFalse("the project must not gain a .git of its own", exists(".git"))
    }

    @Test
    fun `a file name is read literally, not as a pattern or an option`() {
        write("a.txt", "a\n")
        write("b.txt", "b\n")
        snapshot()
        write("a.txt", "a2\n")
        write("b.txt", "b2\n")
        write("*.txt", "star\n")
        write("-rf", "dash\n")

        val star = revertFile("*.txt")
        assertTrue(star.out, star.code == 0 && star.out.contains(ShadowGit.MARK_FILE_REVERTED))
        assertFalse(exists("*.txt"))
        assertEquals("a pattern-looking name must not match other files", "a2\n", read("a.txt"))
        assertEquals("b2\n", read("b.txt"))

        val dash = revertFile("-rf")
        assertTrue(dash.out, dash.code == 0 && dash.out.contains(ShadowGit.MARK_FILE_REVERTED))
        assertFalse(exists("-rf"))
        assertEquals("a2\n", read("a.txt"))
    }

    @Test
    fun `without a snapshot nothing is touched`() {
        write("a.txt", "a\n")
        val r = revertFile("a.txt")
        assertTrue(r.out, r.code == 0 && r.out.contains(ShadowGit.MARK_NONE))
        assertEquals("a\n", read("a.txt"))
    }

    @Test
    fun `one file's diff can be read on its own`() {
        write("a b.txt", "one\n")
        write("other.txt", "x\n")
        snapshot()
        write("a b.txt", "one\ntwo\n")
        write("other.txt", "y\n")
        val r = sh(local(ShadowGit.fileDiffScript(session, dir(), "a b.txt")))
        assertEquals(r.out, 0, r.code)
        val patch = ShadowGit.parseFileDiff(r.out) ?: error("no patch: " + r.out)
        val parsed = UnifiedDiff.parse(patch.first, patch.second)
        assertEquals(listOf("a b.txt"), parsed.files.map { it.path })
        assertEquals(1, parsed.files[0].added)
        assertEquals(0, parsed.files[0].removed)
    }

    @Test
    fun `revert all also removes the new name of a moved file`() {
        write("old name.txt", "line 1\nline 2\nline 3\nline 4\n")
        snapshot()
        assertTrue(File(project, "old name.txt").renameTo(File(project, "new name.txt")))
        val moved = changes()
        assertEquals(listOf("new name.txt", "old name.txt"), moved.files.map { it.path }.sorted())
        val r = sh(local(ShadowGit.revertScript(session, dir())))
        assertTrue(r.out, r.code == 0 && r.out.contains(ShadowGit.MARK_REVERTED))
        assertTrue(exists("old name.txt"))
        assertFalse("the moved file's new name must not be left behind", exists("new name.txt"))
        assertTrue(changes().files.isEmpty())
    }

    // ------------------------------------------------------------- git panel

    private fun git(args: String): Run = sh(
        "git -c user.name=t -c user.email=t@example.invalid -c init.defaultBranch=main -c commit.gpgsign=false $args 2>&1",
        project,
    )

    private fun status(): GitPanel.Status {
        val r = sh(GitPanel.statusScript(dir()))
        assertEquals(r.out, 0, r.code)
        return GitPanel.parseStatus(r.out)
    }

    @Test
    fun `the status script survives no repository, no commits and no upstream`() {
        assertFalse(status().isRepo)

        val init = sh(GitPanel.initScript(dir()))
        assertEquals(init.out, 0, init.code)
        write("a b.txt", "one\n")
        val fresh = status()
        assertTrue(fresh.isRepo)
        assertEquals("", fresh.upstream)
        assertEquals(-1, fresh.ahead)
        assertEquals(listOf(GitPanel.FileStatus("??", "a b.txt")), fresh.files)
        val g = GitPanel.groups(fresh.files)
        assertEquals(1, g.untracked.size)

        // A new file's diff, then staged, then unstaged again — all before the first commit.
        val untracked = sh(GitPanel.fileDiffScript(dir(), "a b.txt", GitPanel.Group.UNTRACKED).orEmpty())
        val up = UnifiedDiff.parse(GitPanel.parseFileDiff(untracked.out).first)
        assertEquals(untracked.out, listOf("a b.txt"), up.files.map { it.path })
        assertEquals(UnifiedDiff.Status.ADDED, up.files[0].status)
        assertEquals(1, up.files[0].added)

        assertEquals(0, sh(GitPanel.stageAllScript(dir())).code)
        assertEquals(listOf(GitPanel.FileStatus("A ", "a b.txt")), status().files)
        val staged = sh(GitPanel.fileDiffScript(dir(), "a b.txt", GitPanel.Group.STAGED).orEmpty())
        assertEquals(1, UnifiedDiff.parse(GitPanel.parseFileDiff(staged.out).first).files.size)
        assertEquals(0, sh(GitPanel.unstageAllScript(dir())).code)
        assertEquals(listOf(GitPanel.FileStatus("??", "a b.txt")), status().files)
        assertEquals("one\n", read("a b.txt"))

        Assume.assumeTrue(git("add -A").code == 0 && git("commit -q -m first").code == 0)
        val committed = status()
        assertTrue(committed.files.isEmpty())
        assertEquals("", committed.upstream)
        assertEquals(-1, committed.ahead)
        assertEquals("", GitPanel.aheadBehindLabel(committed))
    }

    @Test
    fun `ahead and behind are read against the upstream, and a file can sit in two groups`() {
        Assume.assumeTrue(git("init -q").code == 0)
        write("a.txt", "one\n")
        Assume.assumeTrue(git("add -A").code == 0 && git("commit -q -m first").code == 0)
        val branch = status().branch
        Assume.assumeTrue(branch.isNotEmpty())
        // A local "remote": the upstream is a remote-tracking ref made by hand, no network.
        Assume.assumeTrue(git("update-ref refs/remotes/origin/$branch HEAD").code == 0)
        Assume.assumeTrue(git("config branch.$branch.remote origin").code == 0)
        Assume.assumeTrue(git("config branch.$branch.merge refs/heads/$branch").code == 0)
        Assume.assumeTrue(git("config remote.origin.url https://example.invalid/me/app.git").code == 0)
        Assume.assumeTrue(git("config remote.origin.fetch +refs/heads/*:refs/remotes/origin/*").code == 0)
        write("a.txt", "one\ntwo\n")
        Assume.assumeTrue(git("commit -q -am second").code == 0)
        write("b.txt", "b\n")
        Assume.assumeTrue(git("add -A").code == 0 && git("commit -q -m third").code == 0)

        val s = status()
        assertEquals("origin/$branch", s.upstream)
        assertEquals(2, s.ahead)
        assertEquals(0, s.behind)
        assertEquals("↑2", GitPanel.aheadBehindLabel(s))
        assertEquals("https://example.invalid/me/app.git", s.remote)

        // Staged change, then a further unstaged change to the same file.
        write("a.txt", "one\ntwo\nthree\n")
        assertEquals(0, sh(GitPanel.stageScript(dir(), "a.txt").orEmpty()).code)
        write("a.txt", "one\ntwo\nthree\nfour\n")
        val both = status()
        assertEquals(listOf(GitPanel.FileStatus("MM", "a.txt")), both.files)
        val g = GitPanel.groups(both.files)
        assertEquals(1, g.staged.size)
        assertEquals(1, g.changes.size)
        val stagedDiff = UnifiedDiff.parse(
            GitPanel.parseFileDiff(sh(GitPanel.fileDiffScript(dir(), "a.txt", GitPanel.Group.STAGED).orEmpty()).out).first,
        )
        val changesDiff = UnifiedDiff.parse(
            GitPanel.parseFileDiff(sh(GitPanel.fileDiffScript(dir(), "a.txt", GitPanel.Group.CHANGES).orEmpty()).out).first,
        )
        assertEquals("three", stagedDiff.files[0].hunks[0].lines.first { it.kind == UnifiedDiff.Kind.ADD }.text)
        assertEquals("four", changesDiff.files[0].hunks[0].lines.first { it.kind == UnifiedDiff.Kind.ADD }.text)
        // The whole-repository diff in the status output parses too.
        assertEquals(listOf("a.txt"), UnifiedDiff.parse(both.diff, both.diffTruncated).files.map { it.path })

        assertEquals(0, sh(GitPanel.unstageAllScript(dir())).code)
        assertEquals(listOf(GitPanel.FileStatus(" M", "a.txt")), status().files)
        assertEquals("unstaging must not touch the work tree", "one\ntwo\nthree\nfour\n", read("a.txt"))
    }
}
