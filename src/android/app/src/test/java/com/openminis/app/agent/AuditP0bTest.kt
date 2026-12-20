package com.openminis.app.agent

import com.openminis.app.ProductionSources
import com.openminis.app.tools.ApplyPatchTool
import com.openminis.app.tools.FileJournal
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test

/**
 * [audit-p0b] Adversarial tests for findings 8-13 of the 49142 audit
 * (data loss: worktree / rewind / apply_patch). The host tests run the
 * real create/merge/restore scripts with the machine's `sh` + `git`,
 * like WorktreeRewindHostTest; skipped where there is no usable pair.
 */
class AuditP0bTest {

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
        env["LC_ALL"] = "C.UTF-8"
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
        val tmp = File.createTempFile("minis-p0b", "")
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
        write(r, ".gitignore", "ignored/\n.env\n*.log\n")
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
            notCarried = outcome.notCarried,
        )
    }

    private fun merge(info: WorktreeAgents.Info): WorktreeAgents.MergeOutcome {
        val out = sh(WorktreeAgents.mergeScript(info))
        return WorktreeAgents.parseMerge(out.out)
    }

    // ---------------------------------------------------------- finding 8

    @Test
    fun `finding 8 - ignored file the child created is preserved in the parent`() {
        val info = createWorktree("ign1")
        val wt = File(info.worktreeRoot)
        write(wt, "sub/b.txt", "bee\nchild\n")
        write(wt, ".env", "SECRET=child\n")

        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.MERGED, outcome.status)
        assertEquals(listOf(".env"), outcome.ignoredFiles)
        assertFalse(outcome.keptWorktree)
        assertEquals("SECRET=child\n", File(repo, ".env").readText())
        assertEquals("bee\nchild\n", File(repo, "sub/b.txt").readText())
        assertFalse(wt.exists())
    }

    @Test
    fun `finding 8 - ignored-only output is not reported as changed no files`() {
        val info = createWorktree("ign2")
        write(File(info.worktreeRoot), ".env", "ONLY=output\n")

        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.NO_CHANGES, outcome.status)
        assertEquals(listOf(".env"), outcome.ignoredFiles)
        assertEquals("ONLY=output\n", File(repo, ".env").readText())
        val settled = info.copy(
            status = outcome.status, ignoredFiles = outcome.ignoredFiles,
            keptWorktree = outcome.keptWorktree,
        )
        assertTrue(settled.reportLine(), settled.reportLine().contains("preserved"))
        assertFalse(settled.reportLine().contains("changed no files;"))
    }

    @Test
    fun `finding 8 - parent ignored file is never overwritten, worktree kept`() {
        write(repo!!, ".env", "PARENT=1\n")
        val info = createWorktree("ign3")
        val wt = File(info.worktreeRoot)
        // The parent's .env was not carried in; the child made its own.
        assertFalse(File(wt, ".env").exists())
        write(wt, ".env", "CHILD=2\n")
        write(wt, "a.txt", "one\nchild\n")

        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.MERGED, outcome.status)
        assertTrue(outcome.keptWorktree)
        assertEquals("PARENT=1\n", File(repo, ".env").readText())
        assertEquals("one\nchild\n", File(repo, "a.txt").readText())
        assertTrue("worktree kept with the child's .env", wt.exists())
        assertEquals("CHILD=2\n", File(wt, ".env").readText())
        val settled = info.copy(
            status = outcome.status, files = outcome.files,
            ignoredFiles = outcome.ignoredFiles, keptWorktree = true,
            detail = outcome.detail,
        )
        assertTrue(settled.reportLine(), settled.reportLine().contains("KEPT"))
        assertTrue(settled.reportLine().contains(".env"))
    }

    @Test
    fun `finding 8 - tracked file renamed to an ignored name survives the merge`() {
        val info = createWorktree("ign4")
        val wt = File(info.worktreeRoot)
        assertTrue(File(wt, "a.txt").renameTo(File(wt, "a.log")))

        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.MERGED, outcome.status)
        assertFalse(File(repo, "a.txt").exists())
        assertEquals("one\n", File(repo, "a.log").readText())
    }

    @Test
    fun `finding 8 - ignored symlink keeps the worktree instead of dangling`() {
        val info = createWorktree("ign5")
        val wt = File(info.worktreeRoot)
        Files.createSymbolicLink(File(wt, "link.log").toPath(), File(wt, "a.txt").toPath())
        write(wt, "sub/b.txt", "bee\nchild\n")

        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.MERGED, outcome.status)
        assertTrue(outcome.keptWorktree)
        assertTrue(wt.exists())
        assertTrue(Files.isSymbolicLink(File(wt, "link.log").toPath()))
    }

    // ---------------------------------------------------------- finding 13 (create)

    @Test
    fun `finding 13 - non-ASCII and newline untracked names are carried`() {
        write(repo!!, "báo cáo.txt", "report\n")
        write(repo!!, "line\nbreak.txt", "newline\n")
        val info = createWorktree("names")
        val wt = File(info.worktreeRoot)
        assertEquals("report\n", File(wt, "báo cáo.txt").readText())
        assertEquals("newline\n", File(wt, "line\nbreak.txt").readText())

        // And the merge file list prints the non-ASCII name as itself.
        write(wt, "báo cáo.txt", "report\nchild\n")
        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.MERGED, outcome.status)
        assertTrue(outcome.files.toString(), outcome.files.contains("báo cáo.txt"))
        assertEquals("report\nchild\n", File(repo, "báo cáo.txt").readText())
    }

    @Test
    fun `finding 13 - carried symlink cannot be written through into the parent`() {
        Files.createSymbolicLink(
            File(repo, "link.txt").toPath(), File(repo, "a.txt").toPath(),
        )
        val info = createWorktree("symcarry")
        val wt = File(info.worktreeRoot)
        val carried = File(wt, "link.txt")
        assertFalse("carried as a copy, not a link", Files.isSymbolicLink(carried.toPath()))
        assertEquals("one\n", carried.readText())

        carried.writeText("child through link\n")
        assertEquals("parent untouched", "one\n", File(repo, "a.txt").readText())

        // Merging the edited copy back over the parent's symlink does
        // not apply cleanly: kept and reported, parent still untouched.
        val outcome = merge(info)
        assertEquals(WorktreeAgents.Status.CONFLICT, outcome.status)
        assertEquals("one\n", File(repo, "a.txt").readText())
        assertTrue(wt.exists())
    }

    @Test
    fun `finding 13 - broken symlink is reported not carried, brief names it`() {
        Files.createSymbolicLink(
            File(repo, "dangling.txt").toPath(), File(repo, "nope.txt").toPath(),
        )
        val info = createWorktree("dangling")
        assertEquals(listOf("dangling.txt"), info.notCarried)
        assertFalse(File(info.worktreeRoot, "dangling.txt").exists())
        assertTrue(WorktreeAgents.childBrief(info).contains("dangling.txt"))
        assertTrue(WorktreeAgents.childBrief(info).contains("NOT carried"))
    }

    @Test
    fun `finding 13 - create script has no swallowed carry errors`() {
        val script = WorktreeAgents.createScript("/repo", "/wt", "minis/x")
        assertTrue(script.contains("ls-files --others --exclude-standard -z"))
        assertFalse(script.contains("|| true"))
        assertTrue(script.contains("could not carry untracked files"))
    }

    // ---------------------------------------------------------- finding 13 (merge/resume/undo)

    @Test
    fun `finding 13 - partial merge is reported as partial, never as nothing merged`() {
        val outcome = WorktreeAgents.parseMerge(
            "MINIS_WT_PARTIAL\nMINIS_WT_FILES\na.txt\nsub/b.txt\n" +
                "MINIS_WT_IGNORED\n.env\nMINIS_WT_DETAIL\nerror: a.txt: patch does not apply\n" +
                "MINIS_WT_KEPT_WORKTREE\n",
        )
        assertEquals(WorktreeAgents.Status.CONFLICT, outcome.status)
        assertTrue(outcome.partialMerge)
        assertTrue(outcome.keptWorktree)
        val info = WorktreeAgents.Info(
            jobId = "j", childSessionId = "c", parentSessionId = "p",
            projectDir = "/repo", repoRoot = "/repo", worktreeRoot = "/wt",
            childDir = "/wt", branch = "minis/x", baseCommit = "abc",
            status = outcome.status, files = outcome.files,
            ignoredFiles = outcome.ignoredFiles, keptWorktree = true,
            partialMerge = true, detail = outcome.detail,
        )
        assertTrue(info.reportLine(), info.reportLine().contains("PARTIAL MERGE"))
        assertFalse(info.reportLine().contains("NOTHING was merged"))

        // Rolled-back apply failure may say nothing was merged.
        val rolled = WorktreeAgents.parseMerge(
            "MINIS_WT_APPLY_FAILED\nMINIS_WT_FILES\na.txt\nMINIS_WT_KEPT_WORKTREE\n",
        )
        assertFalse(rolled.partialMerge)
        assertTrue(rolled.detail.contains("nothing was merged"))
        // The merge script attempts the rollback before claiming either.
        val script = WorktreeAgents.mergeScript(info)
        assertTrue(script.contains("apply -R --binary"))
        assertTrue(script.indexOf("apply --check") < script.indexOf("apply -R"))
    }

    @Test
    fun `finding 13 - resume reattaches kept and conflict worktrees only`() {
        fun info(status: WorktreeAgents.Status) = WorktreeAgents.Info(
            jobId = "old", childSessionId = "c", parentSessionId = "p",
            projectDir = "/repo", repoRoot = "/repo", worktreeRoot = "/wt",
            childDir = "/wt", branch = "minis/x", baseCommit = "abc", status = status,
        )
        for (status in listOf(
            WorktreeAgents.Status.RUNNING,
            WorktreeAgents.Status.KEPT,
            WorktreeAgents.Status.CONFLICT,
        )) {
            val resumed = WorktreeAgents.resumeInfo(info(status), "newjob")
            assertEquals("$status resumes isolated", WorktreeAgents.Status.RUNNING, resumed?.status)
            assertEquals("newjob", resumed?.jobId)
            assertEquals("/wt", resumed?.worktreeRoot)
        }
        for (status in listOf(
            WorktreeAgents.Status.MERGED,
            WorktreeAgents.Status.NO_CHANGES,
            WorktreeAgents.Status.FAILED,
            WorktreeAgents.Status.CREATING,
        )) {
            assertNull("$status is done", WorktreeAgents.resumeInfo(info(status), "newjob"))
        }
        assertNull(WorktreeAgents.resumeInfo(null, "newjob"))
        // The view model actually uses it on the resume path.
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("WorktreeAgents.resumeInfo("))
    }

    @Test
    fun `finding 13 - file_undo journals are per tree`() {
        val parentJournal = File(root, "journal-parent")
        val childJournal = File(root, "journal-child")
        val parentFile = File(root, "parent.txt").apply { writeText("parent v1\n") }
        val childFile = File(root, "child.txt").apply { writeText("child v1\n") }
        FileJournal.record(parentJournal, "/repo/parent.txt", parentFile)
        parentFile.writeText("parent v2\n")
        FileJournal.record(childJournal, "/wt/child.txt", childFile)
        childFile.writeText("child v2\n")

        // The child's no-path undo takes back the child's change only.
        assertTrue(FileJournal.undo(childJournal, null).success)
        assertEquals("child v1\n", childFile.readText())
        assertEquals("parent v2\n", parentFile.readText())
        // And the parent's journal still holds the parent's change.
        assertTrue(FileJournal.undo(parentJournal, null).success)
        assertEquals("parent v1\n", parentFile.readText())

        val info = WorktreeAgents.Info(
            jobId = "j", childSessionId = "child1", parentSessionId = "parent1",
            projectDir = "/repo", repoRoot = "/repo", worktreeRoot = "/wt",
            childDir = "/wt", branch = "minis/x",
        )
        assertTrue(WorktreeAgents.journalKey(info) != "parent1")
        assertTrue(WorktreeAgents.journalKey(info).contains("child1"))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("WorktreeAgents.journalKey(it)"))
    }

    // ---------------------------------------------------------- finding 9

    private fun cp(id: String) = MessageRewind.Checkpoint(
        userMessageId = id, dir = "/repo", commit = "c-$id",
        ref = MessageRewind.checkpointRef(id), atMs = 0L,
    )

    @Test
    fun `finding 9 - pruned checkpoint is unknown, not the oldest kept`() {
        val indexed = listOf(50 to cp("m50"), 60 to cp("m60"))
        val res = MessageRewind.resolve(
            targetIndex = 10, indexed = indexed,
            coverageIndex = 0, prunedThroughIndex = 40,
        )
        assertTrue(res is MessageRewind.Resolution.Unknown)
        assertTrue((res as MessageRewind.Resolution.Unknown).reason.contains("pruned"))
        // Exact checkpoints still restore, pruned or not.
        assertTrue(
            MessageRewind.resolve(50, indexed, coverageIndex = 0, prunedThroughIndex = 40)
                is MessageRewind.Resolution.Exact,
        )
        // Pruning entirely before the target does not block inference.
        assertTrue(
            MessageRewind.resolve(55, indexed, coverageIndex = 0, prunedThroughIndex = 40)
                is MessageRewind.Resolution.Next,
        )
    }

    @Test
    fun `finding 9 - failed, off, and merge-only turns are gaps, not no-change`() {
        val indexed = listOf(2 to cp("m2"), 8 to cp("m8"))
        for (reason in listOf(
            "a turn's file snapshot failed, so its start state is unknown",
            "file snapshots were off during a turn that changed files",
            "a worktree merge changed files without a checkpoint",
        )) {
            val res = MessageRewind.resolve(
                targetIndex = 4, indexed = indexed,
                gaps = listOf(4 to reason), coverageIndex = 0,
            )
            assertTrue(reason, res is MessageRewind.Resolution.Unknown)
            assertEquals(reason, (res as MessageRewind.Resolution.Unknown).reason)
        }
        // A gap after the next checkpoint does not block Next.
        assertTrue(
            MessageRewind.resolve(
                4, indexed, gaps = listOf(9 to "later gap"), coverageIndex = 0,
            ) is MessageRewind.Resolution.Next,
        )
        // A gap after the target blocks Current.
        assertTrue(
            MessageRewind.resolve(
                9, indexed, gaps = listOf(9 to "gap"), coverageIndex = 0,
            ) is MessageRewind.Resolution.Unknown,
        )
        // An unplaceable gap blocks inference.
        assertTrue(
            MessageRewind.resolve(
                4, indexed, gaps = listOf(-2 to "gap"), coverageIndex = 0,
            ) is MessageRewind.Resolution.Unknown,
        )
        // Delegation, background shell and builds snapshot like file tools,
        // so a merge-only turn has a checkpoint to begin with.
        assertTrue(ShadowGit.isMutating("subagent_task", """{"action":"delegate"}"""))
        assertTrue(ShadowGit.isMutating("subagent_task", """{"action":"resume"}"""))
        assertFalse(ShadowGit.isMutating("subagent_task", """{"action":"status"}"""))
        assertTrue(ShadowGit.isMutating("delegate_task", "{}"))
        assertTrue(
            ShadowGit.isMutating(
                "shell_job", """{"action":"start","command":"make install"}""",
            ),
        )
        assertFalse(
            ShadowGit.isMutating("shell_job", """{"action":"output","job_id":"x"}"""),
        )
        assertTrue(ShadowGit.isMutating("build_test", """{"action":"run"}"""))
    }

    @Test
    fun `finding 9 - coverage meta round trips`() {
        val meta = MessageRewind.Meta(
            coverageFrom = "m1", prunedThrough = "m0",
            gaps = listOf(MessageRewind.Gap("m3", "snapshot failed", 7L)),
            safeties = listOf(
                MessageRewind.Safety("refs/minis/rewind-safety/9", "/repo", 9L),
            ),
        )
        val back = MessageRewind.decodeMeta(
            org.json.JSONObject(MessageRewind.encodeMeta(meta)),
        )
        assertEquals(meta, back)
    }

    // ---------------------------------------------------------- finding 10

    @Test
    fun `finding 10 - queueing a message does not reset the running turn snapshot`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        // The public send (which may only queue) must not re-arm the
        // snapshot; the funnel claim, the drain and the mid-loop
        // injection are the turn starts that do.
        val publicSend = vm.indexOf("fun sendMessage(text: String) {")
        val funnel = vm.indexOf("private fun sendMessage(", publicSend)
        assertTrue(publicSend >= 0 && funnel > publicSend)
        assertFalse(
            "queued send overwrites the running turn's checkpoint",
            vm.substring(publicSend, funnel).contains("ShadowGit.onUserTurn(activeSessionId)"),
        )
        val claim = vm.indexOf("send _isStreaming=true (sync")
        assertTrue(claim >= 0)
        assertTrue(
            vm.substring(claim, claim + 900).contains("ShadowGit.onUserTurn(activeSessionId)"),
        )
        val drain = vm.indexOf("private suspend fun drainQueuedPrompts(")
        assertTrue(drain >= 0)
        assertTrue(
            vm.substring(drain, drain + 1600).contains("ShadowGit.onUserTurn(activeSessionId)"),
        )
        val inject = vm.indexOf("private suspend fun injectQueuedPromptsAsNewTurn(")
        assertTrue(inject >= 0)
        assertTrue(
            vm.substring(inject, vm.indexOf("private suspend fun drainQueuedPrompts(", inject))
                .contains("ShadowGit.onUserTurn(activeSessionId)"),
        )
    }

    // ---------------------------------------------------------- finding 11

    @Test
    fun `finding 11 - restore failure is surfaced with its safety snapshot`() {
        val session = "host-p0b-restore"
        fun local(script: String): String =
            script.replace(ShadowGit.ROOT, File(root, "shadow").absolutePath)
        val ref = MessageRewind.checkpointRef("msg-1")
        val snap = sh(local(ShadowGit.snapshotScript(session, repo!!.absolutePath, ref)))
        assertTrue(snap.out, snap.out.contains(ShadowGit.MARK_SNAPSHOT))

        // A file added since the checkpoint that cannot be removed
        // (its directory is read-only): the restore must fail loudly,
        // not report a clean restore with the file left behind.
        Assume.assumeTrue(System.getProperty("user.name") != "root")
        write(repo!!, "added.txt", "added\n")
        write(repo!!, "a.txt", "changed\n")
        val safety = MessageRewind.safetyRef(123)
        val repoPath = repo!!.toPath()
        val writable = Files.getPosixFilePermissions(repoPath)
        Files.setPosixFilePermissions(
            repoPath,
            setOf(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        val out = try {
            sh(local(MessageRewind.restoreScript(session, repo!!.absolutePath, ref, safety)))
        } finally {
            Files.setPosixFilePermissions(repoPath, writable)
        }
        val outcome = MessageRewind.parseRestore(out.out)
        assertFalse(out.out, outcome.restored)
        assertEquals(safety, outcome.safetyRef)
        assertTrue(outcome.detail, outcome.detail.contains("could not remove"))
        assertTrue(outcome.detail.contains(safety))

        // The safety snapshot holds the pre-restore state and is
        // reachable by ref (the fork copies the shadow repo after the
        // restore pins it, and the prompts sheet offers it).
        val shadowDir = File(root, "shadow/$session").absolutePath
        val tree = sh(
            "GIT_DIR=${SessionProject.shellQuote(shadowDir)} git ls-tree -r --name-only " +
                SessionProject.shellQuote(safety),
        )
        assertTrue(tree.out, tree.out.contains("added.txt"))
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val restoreAt = vm.indexOf("MessageRewind.restore(")
        val copyAt = vm.indexOf("MessageRewind.copyShadow(", restoreAt)
        assertTrue("shadow copied after restore pins safety", restoreAt in 0 until copyAt)
        assertTrue(vm.contains("fun restoreRewindSafety("))
        assertTrue(vm.contains("recordSafety("))
    }

    @Test
    fun `finding 11 - snapshot and revert scripts check every step`() {
        assertTrue(
            ShadowGit.snapshotScript("s", "/repo")
                .contains("git add -A . >/dev/null 2>&1 || exit 95"),
        )
        val revert = ShadowGit.revertScript("s", "/repo")
        assertTrue(revert.contains("xargs -0 rm -f"))
        assertTrue(revert.contains("|| exit 95"))
        assertTrue(revert.contains("diff --cached --quiet"))
        val restore = MessageRewind.restoreScript(
            "s", "/repo", "refs/minis/checkpoints/m", "refs/minis/rewind-safety/1",
        )
        assertTrue(restore.contains("could not stage"))
        assertTrue(restore.contains("diff --cached --quiet"))
        assertTrue(
            restore.indexOf("rewind-safety/1") < restore.indexOf("checkout-index"),
        )
    }

    // ---------------------------------------------------------- finding 12

    private fun patchApply(patch: String, dir: File, beforeWrite: (String, File) -> Unit = { _, _ -> }) =
        ApplyPatchTool.apply(ApplyPatchTool.parse(patch), { path ->
            File(dir, path.removePrefix("/work/"))
        }, beforeWrite)

    @Test
    fun `finding 12 - symlink and hard link aliases dedupe by inode`() {
        val dir = File(root, "patch-alias").apply { mkdirs() }
        File(dir, "a.txt").writeText("one\n")
        Files.createSymbolicLink(File(dir, "link.txt").toPath(), File(dir, "a.txt").toPath())
        val viaLink = patchApply(
            "*** Begin Patch\n" +
                "*** Update File: /work/a.txt\n@@\n-one\n+ONE\n" +
                "*** Delete File: /work/link.txt\n*** End Patch",
            dir,
        )
        assertFalse(viaLink.output, viaLink.success)
        assertTrue(viaLink.output.contains("same file"))
        assertEquals("one\n", File(dir, "a.txt").readText())
        assertTrue(Files.isSymbolicLink(File(dir, "link.txt").toPath()))

        val hard = File(dir, "hard.txt")
        val madeHard = runCatching {
            Files.createLink(hard.toPath(), File(dir, "a.txt").toPath())
        }.isSuccess
        if (madeHard) {
            val viaHard = patchApply(
                "*** Begin Patch\n" +
                    "*** Update File: /work/a.txt\n@@\n-one\n+ONE\n" +
                    "*** Update File: /work/hard.txt\n@@\n-one\n+TWO\n*** End Patch",
                dir,
            )
            assertFalse(viaHard.output, viaHard.success)
            assertEquals("one\n", File(dir, "a.txt").readText())
        }

        // Case alias of a not-yet-created name.
        val viaCase = patchApply(
            "*** Begin Patch\n" +
                "*** Add File: /work/New.txt\n+x\n" +
                "*** Add File: /work/new.txt\n+y\n*** End Patch",
            dir,
        )
        assertFalse(viaCase.output, viaCase.success)
        assertFalse(File(dir, "New.txt").exists())
        assertFalse(File(dir, "new.txt").exists())
    }

    @Test
    fun `finding 12 - rollback restores symlink and mode`() {
        val dir = File(root, "patch-rollback").apply { mkdirs() }
        File(dir, "target.txt").writeText("target\n")
        Files.createSymbolicLink(File(dir, "link.txt").toPath(), File(dir, "target.txt").toPath())
        File(dir, "blocker").writeText("file\n")
        val del = patchApply(
            "*** Begin Patch\n" +
                "*** Delete File: /work/link.txt\n" +
                "*** Add File: /work/blocker/child.txt\n+never\n*** End Patch",
            dir,
        )
        assertFalse(del.output, del.success)
        assertTrue(
            "link restored as a link",
            Files.isSymbolicLink(File(dir, "link.txt").toPath()),
        )
        assertEquals("target\n", File(dir, "target.txt").readText())

        val script = File(dir, "run.sh").apply { writeText("#!/bin/sh\n") }
        val perms = setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
            java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
        )
        val setPerms = runCatching {
            Files.setPosixFilePermissions(script.toPath(), perms)
        }.isSuccess
        if (setPerms) {
            val delMode = patchApply(
                "*** Begin Patch\n" +
                    "*** Delete File: /work/run.sh\n" +
                    "*** Add File: /work/blocker/child.txt\n+never\n*** End Patch",
                dir,
            )
            assertFalse(delMode.output, delMode.success)
            assertEquals(
                perms,
                Files.getPosixFilePermissions(File(dir, "run.sh").toPath()),
            )
        }
    }

    @Test
    fun `finding 12 - concurrent change aborts and is never rolled over`() {
        val dir = File(root, "patch-race").apply { mkdirs() }
        File(dir, "a.txt").writeText("a1\n")
        File(dir, "b.txt").writeText("b1\n")
        // Another writer changes b.txt after validation, before its write.
        val raced = patchApply(
            "*** Begin Patch\n" +
                "*** Update File: /work/a.txt\n@@\n-a1\n+a2\n" +
                "*** Update File: /work/b.txt\n@@\n-b1\n+b2\n*** End Patch",
            dir,
        ) { linuxPath, _ ->
            if (linuxPath == "/work/a.txt") File(dir, "b.txt").writeText("concurrent\n")
        }
        assertFalse(raced.output, raced.success)
        assertTrue(raced.output, raced.output.contains("changed while"))
        assertEquals("a rolled back", "a1\n", File(dir, "a.txt").readText())
        assertEquals("concurrent work kept", "concurrent\n", File(dir, "b.txt").readText())

        // A concurrent change to an already-written file survives rollback.
        File(dir, "blocker").writeText("file\n")
        val racedRollback = patchApply(
            "*** Begin Patch\n" +
                "*** Update File: /work/a.txt\n@@\n-a1\n+a2\n" +
                "*** Add File: /work/blocker/child.txt\n+never\n*** End Patch",
            dir,
        ) { linuxPath, _ ->
            if (linuxPath == "/work/blocker/child.txt") {
                File(dir, "a.txt").writeText("concurrent after write\n")
            }
        }
        assertFalse(racedRollback.output, racedRollback.success)
        assertEquals(
            "concurrent after write\n",
            File(dir, "a.txt").readText(),
        )
        assertTrue(racedRollback.output, racedRollback.output.contains("left as it is"))
    }

    @Test
    fun `finding 12 - total size guard refuses before writing`() {
        val dir = File(root, "patch-size").apply { mkdirs() }
        val patch = StringBuilder("*** Begin Patch\n")
        // 5 x 7 MiB originals = 35 MiB, past the 32 MiB total cap.
        for (i in 1..5) {
            val f = File(dir, "big$i.txt")
            RandomAccessFile(f, "rw").use { it.setLength(7L * 1024 * 1024) }
            patch.append("*** Delete File: /work/big$i.txt\n")
        }
        patch.append("*** End Patch")
        val result = patchApply(patch.toString(), dir)
        assertFalse(result.output, result.success)
        assertTrue(result.output, result.output.contains("split it"))
        for (i in 1..5) assertTrue(File(dir, "big$i.txt").exists())
    }
}
