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
 * [batch4-worktree] [batch4-rewind] Runs the real create/merge/restore
 * scripts with the machine's own `sh` and `git`: dirty state is carried
 * into the worktree, a clean child diff merges back and cleans up, a
 * conflicting one merges nothing and keeps the branch, and a rewind
 * restore puts files back after pinning a safety snapshot.
 *
 * Skipped (not failed) where there is no usable `sh` + `git`.
 */
class WorktreeRewindHostTest {

    private var root: File? = null
    private var repo: File? = null

    private class Run(val code: Int, val out: String)

    private fun sh(script: String, dir: File? = null): Run {
        val home = root ?: error("no temp dir")
        val pb = ProcessBuilder("sh", "-c", script)
        pb.redirectErrorStream(true)
        if (dir != null) pb.directory(dir)
        val env = pb.environment()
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

    private fun git(vararg args: String, dir: File = repo!!): Run =
        sh("git " + args.joinToString(" ") { SessionProject.shellQuote(it) }, dir)

    private fun write(base: File, rel: String, text: String) {
        val f = File(base, rel)
        f.parentFile?.mkdirs()
        f.writeText(text)
    }

    @Before
    fun setUp() {
        Assume.assumeFalse(System.getProperty("os.name").orEmpty().lowercase().contains("win"))
        val tmp = File.createTempFile("minis-batch4", "")
        tmp.delete()
        Assume.assumeTrue(tmp.mkdirs())
        root = tmp
        val r = File(tmp, "repo")
        Assume.assumeTrue(r.mkdirs())
        repo = r
        Assume.assumeTrue(sh("command -v git >/dev/null && command -v sh >/dev/null").code == 0)
        git("init", "-q")
        git("config", "user.email", "t@t")
        git("config", "user.name", "t")
        write(r, "a.txt", "one\n")
        write(r, "sub/b.txt", "bee\n")
        write(r, ".gitignore", "ignored/\n")
        git("add", "-A", ".")
        git("commit", "-q", "-m", "init")
    }

    @After
    fun tearDown() {
        root?.deleteRecursively()
    }

    private fun createWorktree(job: String): WorktreeAgents.Info {
        val wtRoot = File(root, "wt-$job").absolutePath
        val branch = "minis/test-$job"
        val out = sh(WorktreeAgents.createScript(repo!!.absolutePath, wtRoot, branch))
        val outcome = WorktreeAgents.parseCreate(out.out, repo!!.absolutePath)
        assertTrue("create failed: ${out.out}", outcome.ok)
        return WorktreeAgents.Info(
            jobId = job, childSessionId = "child-$job", parentSessionId = "parent",
            projectDir = repo!!.absolutePath, repoRoot = outcome.repoRoot,
            worktreeRoot = wtRoot, childDir = wtRoot, branch = branch,
            baseCommit = outcome.baseCommit, status = WorktreeAgents.Status.RUNNING,
        )
    }

    @Test
    fun `dirty and untracked state is carried in, ignored is not`() {
        write(repo!!, "a.txt", "one\ndirty\n")
        write(repo!!, "new.txt", "untracked\n")
        write(repo!!, "ignored/x.txt", "secret\n")
        val info = createWorktree("carry")
        val wt = File(info.worktreeRoot)
        assertEquals("one\ndirty\n", File(wt, "a.txt").readText())
        assertEquals("untracked\n", File(wt, "new.txt").readText())
        assertFalse(File(wt, "ignored/x.txt").exists())
        // The parent is untouched by creation.
        assertEquals("one\ndirty\n", File(repo, "a.txt").readText())
    }

    @Test
    fun `clean child diff merges back and cleans up`() {
        write(repo!!, "a.txt", "one\ndirty\n")
        val info = createWorktree("merge")
        val wt = File(info.worktreeRoot)
        write(wt, "sub/b.txt", "bee\nchild\n")
        write(wt, "child.txt", "made by child\n")
        File(wt, "a.txt").delete()

        val out = sh(WorktreeAgents.mergeScript(info))
        val outcome = WorktreeAgents.parseMerge(out.out)
        assertEquals("merge out: ${out.out}", WorktreeAgents.Status.MERGED, outcome.status)
        assertEquals(setOf("a.txt", "child.txt", "sub/b.txt"), outcome.files.toSet())
        // Parent: child changes applied, parent's dirty edit to a.txt was
        // part of the baseline, so the child's deletion wins; nothing committed.
        assertFalse(File(repo, "a.txt").exists())
        assertEquals("bee\nchild\n", File(repo, "sub/b.txt").readText())
        assertEquals("made by child\n", File(repo, "child.txt").readText())
        assertFalse(wt.exists())
        assertTrue(git("branch", "--list", info.branch).out.isBlank())
        assertEquals("init", git("log", "-1", "--format=%s").out.trim())
    }

    @Test
    fun `no changes cleans up`() {
        val info = createWorktree("noop")
        val outcome = WorktreeAgents.parseMerge(sh(WorktreeAgents.mergeScript(info)).out)
        assertEquals(WorktreeAgents.Status.NO_CHANGES, outcome.status)
        assertFalse(File(info.worktreeRoot).exists())
        assertTrue(git("branch", "--list", info.branch).out.isBlank())
    }

    @Test
    fun `conflict merges nothing and keeps the worktree`() {
        val info = createWorktree("conflict")
        val wt = File(info.worktreeRoot)
        write(wt, "a.txt", "child version\n")
        // The parent moves the same line while the child works.
        write(repo!!, "a.txt", "parent version\n")

        val outcome = WorktreeAgents.parseMerge(sh(WorktreeAgents.mergeScript(info)).out)
        assertEquals(WorktreeAgents.Status.CONFLICT, outcome.status)
        assertEquals(listOf("a.txt"), outcome.files)
        assertEquals("parent version\n", File(repo, "a.txt").readText())
        assertTrue(wt.exists())
        assertEquals("child version\n", File(wt, "a.txt").readText())
        assertTrue(git("branch", "--list", info.branch).out.isNotBlank())
    }

    @Test
    fun `non repo and empty repo are refused`() {
        val plain = File(root, "plain").apply { mkdirs() }
        val out = sh(
            WorktreeAgents.createScript(
                plain.absolutePath, File(root, "wt-plain").absolutePath, "minis/x",
            )
        )
        assertFalse(WorktreeAgents.parseCreate(out.out, plain.absolutePath).ok)

        val empty = File(root, "empty").apply { mkdirs() }
        sh("git init -q", empty)
        val out2 = sh(
            WorktreeAgents.createScript(
                empty.absolutePath, File(root, "wt-empty").absolutePath, "minis/y",
            )
        )
        val outcome2 = WorktreeAgents.parseCreate(out2.out, empty.absolutePath)
        assertFalse(outcome2.ok)
        assertTrue(outcome2.refusal.contains("no commit"))
    }

    @Test
    fun `rewind restore puts files back and pins safety`() {
        val session = "host-rewind"
        fun local(script: String): String =
            script.replace(ShadowGit.ROOT, File(root, "shadow").absolutePath)

        // Turn snapshot with checkpoint, as ShadowGit.beforeTool takes it.
        val ref = MessageRewind.checkpointRef("msg-1")
        val snap = sh(local(ShadowGit.snapshotScript(session, repo!!.absolutePath, ref)))
        assertTrue(snap.out, snap.out.contains(ShadowGit.MARK_SNAPSHOT))

        // The turn (and later ones) change files.
        write(repo!!, "a.txt", "changed\n")
        write(repo!!, "added.txt", "new\n")
        File(repo, "sub/b.txt").delete()

        val safety = MessageRewind.safetyRef(42)
        val out = sh(local(MessageRewind.restoreScript(session, repo!!.absolutePath, ref, safety)))
        val outcome = MessageRewind.parseRestore(out.out)
        assertTrue(out.out, outcome.restored)
        assertEquals(safety, outcome.safetyRef)
        assertEquals("one\n", File(repo, "a.txt").readText())
        assertEquals("bee\n", File(repo, "sub/b.txt").readText())
        assertFalse(File(repo, "added.txt").exists())

        // The safety snapshot holds the pre-restore state.
        val shadowDir = File(root, "shadow/$session").absolutePath
        val safetyTree = sh(
            "GIT_DIR=${SessionProject.shellQuote(shadowDir)} git ls-tree -r --name-only " +
                SessionProject.shellQuote(safety)
        )
        assertTrue(safetyTree.out, safetyTree.out.contains("added.txt"))
    }
}
