package com.openminis.app.agent.ssh

import com.openminis.app.sandbox.ShellExecutor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 49182, SSH half: cleanup on every exit path (TB-1), cmdline
 * exposure (TB-2), ControlMaster invalidation naming (TB-3), and the
 * small findings - timeout scaling, scrub, import cap. Pure logic;
 * the transport shapes were verified against OpenSSH 9.6 with local
 * password-auth servers (RemoteCommand execution, -tt, master
 * creation/reuse, renamed-socket -O exit with a dummy destination,
 * ProxyJump child cmdline).
 */
class SshAudit49182Test {

    private fun host(id: String, name: String, host: String, user: String = "u-$id") =
        SshHostProfile(id = id, name = name, host = host, port = 22, user = user, auth = SshHostProfile.AUTH_PASSWORD)

    // ------------------------------------------------------------ TB-1

    @Test
    fun `abandon deletes the run directory and is idempotent`() {
        val runDir = File.createTempFile("minis-run", "").apply { delete(); mkdirs() }
        File(runDir, "k_0").writeText("private key")
        File(runDir, "s_0").writeText("password")
        val prepared = SshShell.Prepared(
            refusal = null,
            localCommand = "sh /root/.minis-ssh-private/r.sh",
            bindMounts = mapOf(SshCommand.PRIVATE_DIR to runDir.absolutePath),
            profile = host("id-a", "A", "a.example.com"),
            run = SshRunner.Prepared("sh /root/.minis-ssh-private/r.sh", runDir, emptyMap()),
            sessionId = "s1",
            rememberDir = null,
            clearDir = false,
            dir = null,
        )
        // The vault_env-refusal / Stop / exception path: abandon, not finish.
        SshShell.abandon(prepared)
        assertFalse(runDir.exists())
        // A second abandon (the finally after finish, say) is a no-op.
        SshShell.abandon(prepared)
        SshShell.abandon(null)
        assertFalse(runDir.exists())
    }

    // ------------------------------------------------------------ TB-2

    @Test
    fun `aliases carry only the run token and hop index`() {
        assertEquals("minis-ssh-abc123-0", SshCommand.aliasFor("abc123", 0))
        assertEquals("minis-ssh-abc123-5", SshCommand.aliasFor("abc123", 5))
        val launch = SshCommand.Launch(
            profile = host("id-secret-profile", "Inner", "10.0.0.5", user = "deploy"),
            mode = SshCommand.Mode.TTY,
            remoteLine = SshCommand.remoteLine("echo hi"),
            configFile = "/root/.minis-ssh-private/c.conf",
            runToken = "abc123",
        )
        val config = SshCommand.configText(launch)
        val launcher = SshCommand.launcher(launch)
        for (text in listOf(config, launcher)) {
            assertFalse(text.contains("id-secret-profile"))
        }
        assertFalse(launcher.contains("10.0.0.5"))
        assertFalse(launcher.contains(launch.remoteLine))
        assertFalse(launcher.contains("echo hi"))
        assertTrue(config.contains("HostName 10.0.0.5"))
        // The bootstrap's printf %s is percent-escaped for
        // ssh_config's RemoteCommand expansion, exactly once.
        assertTrue(config.contains("printf %%s"))
        assertFalse(config.contains("printf %s"))
        assertTrue(config.contains("RemoteCommand sh -c '"))
    }

    // ------------------------------------------------------------ TB-3

    @Test
    fun `dead socket names keep the original hash name visible`() {
        val name = SshCommand.controlSocketName(listOf("id-a|a.example.com|22|alice|password|", "pw"))
        val dead = SshRunner.deadSocketName(name, "deadbeef")
        assertEquals("cm_dead_deadbeef_$name", dead)
        // A renamed socket is never a name a later command would reuse.
        assertFalse(dead.startsWith("cm_") && !dead.startsWith("cm_dead_"))
    }

    // ------------------------------------------------------------ small

    @Test
    fun `timeouts scale by one connect timeout per extra hop`() {
        assertEquals(45_000L, SshCommand.scaledTimeoutMs(45_000L, 1))
        assertEquals(60_000L, SshCommand.scaledTimeoutMs(45_000L, 2))
        assertEquals(120_000L, SshCommand.scaledTimeoutMs(45_000L, 6))
        assertEquals(120_000L, SshCommand.scaledTimeoutMs(120_000L, 1))
        assertEquals(195_000L, SshCommand.scaledTimeoutMs(120_000L, 6))
    }

    @Test
    fun `scrub covers short hosts whole token and resolved ips in ssh diagnostics`() {
        val short = host("id-db", "Db", "db1")
        assertEquals(
            "ssh: connect to host [Db] port 22",
            SshCommand.scrub("ssh: connect to host db1 port 22", listOf(short)),
        )
        // The same letters inside a longer name are the command's own
        // output and stay.
        assertEquals(
            "db1backup finished",
            SshCommand.scrub("db1backup finished", listOf(short)),
        )
        val hops = listOf(host("id-a", "A", "a.example.com"))
        assertEquals(
            "Connection closed by [SSH] port 22",
            SshCommand.scrub("Connection closed by 203.0.113.7 port 22", hops),
        )
        assertEquals(
            "ssh: connect to host [SSH] port 22: Connection refused",
            SshCommand.scrub("ssh: connect to host 203.0.113.7 port 22: Connection refused", hops),
        )
        // An IP the command itself printed is not ssh's diagnostic.
        assertEquals(
            "eth0 inet 203.0.113.7/24",
            SshCommand.scrub("eth0 inet 203.0.113.7/24", hops),
        )
    }

    @Test
    fun `import text is capped before it enters ui state`() {
        val big = "x".repeat(SshConfigImport.MAX_IMPORT_CHARS + 5000)
        assertEquals(SshConfigImport.MAX_IMPORT_CHARS, SshConfigImport.capImportText(big).length)
        assertEquals("Host a", SshConfigImport.capImportText("Host a"))
    }

    @Test
    fun `running processes registry destroys all not one at random`() {
        val registry = ShellExecutor.RunningProcesses()
        val a = ProcessBuilder("sleep", "30").start()
        val b = ProcessBuilder("sleep", "30").start()
        try {
            registry.register(a)
            registry.register(b)
            registry.unregister(a)
            assertEquals(listOf(b), registry.snapshot())
            registry.register(a)
            val killed = ArrayList<Process>()
            assertEquals(2, registry.destroyAll { killed.add(it); it.destroyForcibly() })
            assertEquals(setOf(a, b), killed.toSet())
            assertTrue(registry.snapshot().isEmpty())
        } finally {
            a.destroyForcibly()
            b.destroyForcibly()
        }
    }
}
