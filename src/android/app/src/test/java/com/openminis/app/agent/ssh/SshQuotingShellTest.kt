package com.openminis.app.agent.ssh

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * [T-coding-m15-ssh] Runs the generated launcher through a real `/bin/sh` with a
 * stand-in `ssh` that does what OpenSSH + sshd do with the generated
 * config: read its RemoteCommand (percent-unescaped) and hand it to a
 * shell. No network and no real ssh is involved; the test is skipped
 * where `/bin/sh` or `base64` is missing.
 */
class SshQuotingShellTest {

    private lateinit var dir: File
    private lateinit var bin: File
    private lateinit var argLog: File

    private val profile = SshHostProfile(id = "p-1", name = "Build box", host = "example.com", port = 2222, user = "user", vaultKeyId = "vault-1")

    private class Run(val exit: Int, val out: String)

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute())
        assumeTrue(listOf("/usr/bin/base64", "/bin/base64").any { File(it).canExecute() })
        dir = File.createTempFile("minis-ssh-test", "").apply { delete(); mkdirs() }
        bin = File(dir, "bin").apply { mkdirs() }
        argLog = File(dir, "args.log")
        val fake = File(bin, "ssh")
        // The remote line is the config's RemoteCommand; sshd runs it
        // with the user's shell. %% in the config is one literal %.
        fake.writeText(
            "#!/bin/sh\n" +
                "printf '%s\\n' \"\$@\" > '" + argLog.absolutePath + "'\n" +
                "cfg=; prev=\n" +
                "for a in \"\$@\"; do [ \"\$prev\" = -F ] && cfg=\$a; prev=\$a; done\n" +
                "remote=\$(sed -n 's/^  RemoteCommand //p' \"\$cfg\" | head -n 1 | sed 's/%%/%/g')\n" +
                "[ -n \"\$remote\" ] || exit 255\n" +
                "exec /bin/sh -c \"\$remote\"\n",
        )
        fake.setExecutable(true)
    }

    @After
    fun tearDown() {
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private fun run(launch: SshCommand.Launch, withSsh: Boolean = true): Run {
        val script = File(dir, "launcher-" + System.nanoTime() + ".sh")
        val config = File(dir, "config-" + System.nanoTime() + ".conf")
        config.writeText(SshCommand.configText(launch))
        script.writeText(SshCommand.launcher(launch.copy(configFile = config.absolutePath)))
        val pb = ProcessBuilder("/bin/sh", script.absolutePath).redirectErrorStream(true).directory(dir)
        val env = pb.environment()
        env["PATH"] = if (withSsh) bin.absolutePath + ":/usr/bin:/bin" else File(dir, "empty").absolutePath
        env["HOME"] = dir.absolutePath
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        return Run(p.exitValue(), out)
    }

    private fun shell(dirArg: String?, command: String) =
        run(SshCommand.Launch(profile, SshCommand.Mode.TTY, SshCommand.remoteLine(SshCommand.shellScript(dirArg, command)), keyFile = "/k"))

    private fun pipe(script: String, stdin: File? = null, stdout: File? = null) = run(
        SshCommand.Launch(
            profile, SshCommand.Mode.PIPE, SshCommand.remoteLine(script, keepStdin = stdin != null),
            keyFile = "/k", stdinFile = stdin?.absolutePath, stdoutFile = stdout?.absolutePath,
        ),
    )

    @Test
    fun `hostile command text reaches the remote shell exactly once and unchanged`() {
        val command = "printf '%s|' 'it'\\''s' \"a\\\"b\" '\$(echo no)' \"\$(echo yes)\" '`no`' 'x;y' '&&' '\\\\' 'né漢' '\$HOME' '*'; echo"
        val r = shell(null, command)
        assertEquals(0, r.exit)
        assertEquals("it's|a\"b|\$(echo no)|yes|`no`|x;y|&&|\\\\|né漢|\$HOME|*|\n", r.out)
    }

    @Test
    fun `multi-line commands heredocs and the exit status pass through`() {
        val command = "cat <<'EOF'\nline 'one'\n  \$two \"three\"\nEOF\nfalse || echo recovered\n(exit 7)"
        val r = shell(null, command)
        assertEquals(7, r.exit)
        assertEquals("line 'one'\n  \$two \"three\"\nrecovered\n", r.out)
    }

    @Test
    fun `the command runs in the remote directory and a missing one stops it with 97`() {
        val work = File(dir, "it's a dir").apply { mkdirs() }
        val ok = shell(work.absolutePath, "pwd")
        assertEquals(0, ok.exit)
        assertEquals(work.canonicalPath + "\n", ok.out)
        val marker = File(dir, "must-not-exist")
        val bad = shell(File(dir, "nope").absolutePath, "touch '" + marker.absolutePath + "'")
        assertEquals(97, bad.exit)
        assertFalse(marker.exists())
    }

    @Test
    fun `stdin is closed for a command so nothing waits for input`() {
        val r = shell(null, "cat; echo done")
        assertEquals(0, r.exit)
        assertEquals("done\n", r.out)
    }

    @Test
    fun `ssh receives only the config and the per run alias`() {
        shell(null, "true")
        val args = argLog.readLines()
        // No endpoint, user, port or command on the command line
        // (audit 49182 TB-2): the config carries all of it.
        assertFalse(args.contains("example.com"))
        assertFalse(args.contains("2222"))
        assertFalse(args.contains("user"))
        assertFalse(args.any { it.startsWith("sh -c '") })
        assertTrue(args.contains("-F"))
        val dd = args.indexOf("--")
        assertTrue(dd > 0)
        assertEquals("-tt", args[dd - 1])
        // Exactly one argument after the double dash: the alias.
        assertEquals(dd + 2, args.size)
        assertTrue(args[dd + 1].startsWith("minis-ssh-"))
    }

    @Test
    fun `a missing ssh client is reported with its own status`() {
        File(dir, "empty").mkdirs()
        val r = run(SshCommand.Launch(profile, SshCommand.Mode.TTY, SshCommand.remoteLine("true"), keyFile = "/k"), withSsh = false)
        assertEquals(SshCommand.EXIT_NO_CLIENT, r.exit)
        assertEquals(SshCommand.Failure.NO_CLIENT, SshCommand.classify(r.exit, r.out))
    }

    @Test
    fun `a file is fetched byte for byte and the size cap is enforced on the host`() {
        val src = File(dir, "src's file.bin")
        val bytes = ByteArray(5000) { (it * 7 % 256).toByte() }
        src.writeBytes(bytes)
        val expr = SshTools.pathExpr(src.absolutePath, null).first!!
        val out = File(dir, "fetched.bin")
        val ok = pipe(SshTools.fetchScript(expr, 10_000), stdout = out)
        assertEquals(0, ok.exit)
        assertTrue(bytes.contentEquals(out.readBytes()))

        val capped = File(dir, "capped.bin")
        val big = pipe(SshTools.fetchScript(expr, 100), stdout = capped)
        assertEquals(47, big.exit)
        assertEquals(5000L, SshTools.parseSize(capped.readLines().first()))

        assertEquals(44, pipe(SshTools.fetchScript(SshTools.pathExpr(File(dir, "absent").absolutePath, null).first!!, 100)).exit)
        assertEquals(45, pipe(SshTools.fetchScript(SshTools.pathExpr(dir.absolutePath, null).first!!, 100)).exit)
    }

    @Test
    fun `an upload replaces the file atomically keeps its mode and creates parents`() {
        val target = File(dir, "new dir/sub/run 'me'.sh")
        val content = File(dir, "content.in")
        content.writeText("#!/bin/sh\necho \"it's \$1\"\n")
        val expr = SshTools.pathExpr(target.absolutePath, null).first!!

        val first = pipe(SshTools.uploadScript(expr, append = false, expectSize = "absent"), stdin = content)
        assertEquals(0, first.exit)
        assertEquals(content.length(), SshTools.parseOk(first.out))
        assertEquals(content.readText(), target.readText())

        target.setExecutable(true)
        content.writeText("#!/bin/sh\necho second\n")
        val second = pipe(SshTools.uploadScript(expr, append = false, expectSize = null), stdin = content)
        assertEquals(0, second.exit)
        assertEquals("#!/bin/sh\necho second\n", target.readText())
        assertTrue(target.canExecute())
        assertEquals(listOf(target.name), target.parentFile!!.list()!!.toList())

        content.writeText("# more\n")
        val appended = pipe(SshTools.uploadScript(expr, append = true, expectSize = null), stdin = content)
        assertEquals(0, appended.exit)
        assertEquals("#!/bin/sh\necho second\n# more\n", target.readText())
    }

    @Test
    fun `an edit is refused when the file changed since it was read`() {
        val target = File(dir, "edited.txt")
        target.writeText("current content\n")
        val content = File(dir, "edit.in")
        content.writeText("replacement\n")
        val expr = SshTools.pathExpr(target.absolutePath, null).first!!
        val r = pipe(SshTools.uploadScript(expr, append = false, expectSize = "3"), stdin = content)
        assertEquals(51, r.exit)
        assertEquals("current content\n", target.readText())
        val ok = pipe(SshTools.uploadScript(expr, append = false, expectSize = target.length().toString()), stdin = content)
        assertEquals(0, ok.exit)
        assertEquals("replacement\n", target.readText())
    }

    @Test
    fun `a write through a symlink changes the file it points to and undo can remove a created file`() {
        val real = File(dir, "real.txt")
        real.writeText("old\n")
        val link = File(dir, "link.txt")
        java.nio.file.Files.createSymbolicLink(link.toPath(), real.toPath())
        val content = File(dir, "link.in")
        content.writeText("new\n")
        val r = pipe(SshTools.uploadScript(SshTools.pathExpr(link.absolutePath, null).first!!, append = false, expectSize = null), stdin = content)
        assertEquals(0, r.exit)
        assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
        assertEquals("new\n", real.readText())

        val gone = pipe(SshTools.removeScript(SshTools.pathExpr(real.absolutePath, null).first!!))
        assertEquals(0, gone.exit)
        assertFalse(real.exists())
    }

    @Test
    fun `home-relative paths expand on the remote side`() {
        File(dir, "notes").mkdirs()
        File(dir, "notes/\$(id) a.txt").writeText("home file\n")
        val out = File(dir, "home.out")
        val r = pipe(SshTools.fetchScript(SshTools.pathExpr("~/notes/\$(id) a.txt", null).first!!, 100), stdout = out)
        assertEquals(0, r.exit)
        assertEquals("home file\n", out.readText())
    }
}
