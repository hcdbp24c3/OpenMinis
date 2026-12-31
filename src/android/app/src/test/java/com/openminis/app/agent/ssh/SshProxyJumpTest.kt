package com.openminis.app.agent.ssh

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * ProxyJump transport: chain validation, the generated OpenSSH config, the
 * launcher, the per-hop askpass manifest and multi-hop import rebuild.
 * Pure logic plus the askpass helper run through a real /bin/sh; no network.
 * (The transport itself was verified against OpenSSH 9.6 with two local
 * password-auth servers: prompt form, ProxyJump child cmdline alias and
 * probe-through-chain host-key recording.)
 */
class SshProxyJumpTest {

    private fun host(
        id: String,
        name: String,
        host: String = "$id.example.com",
        port: Int = 22,
        user: String = "user-$id",
        auth: String = SshHostProfile.AUTH_PASSWORD,
        key: String = "",
        jump: String = "",
    ) = SshHostProfile(
        id = id, name = name, host = host, port = port, user = user,
        auth = auth, vaultKeyId = key, jumpHostId = jump,
    )

    private val bastion = host("id-bastion", "Bastion", host = "bastion.example.com", port = 2201, user = "alice")
    private val mid = host(
        "id-mid", "Mid", host = "10.0.0.2", user = "ops",
        auth = SshHostProfile.AUTH_KEY, key = "vault-mid", jump = "id-bastion",
    )
    private val inner = host("id-inner", "Inner", host = "10.0.0.5", port = 2222, user = "bob", jump = "id-mid")

    private fun chainLaunch(
        mode: SshCommand.Mode = SshCommand.Mode.TTY,
        reuse: Boolean = false,
    ) = SshCommand.Launch(
        profile = inner,
        mode = mode,
        remoteLine = "REMOTE",
        secretManifest = "/root/.minis-ssh-private/s_x.manifest",
        secretPrefix = "/root/.minis-ssh-private/s_x_",
        knownHostsFile = if (mode == SshCommand.Mode.PROBE) "/root/.minis-ssh-private/p_x" else SshCommand.KNOWN_HOSTS_FILE,
        reuse = reuse,
        hops = listOf(
            SshCommand.HopLaunch(bastion, hasSecret = true),
            SshCommand.HopLaunch(mid, keyFile = "/root/.minis-ssh-private/k_x_1", hasSecret = true),
            SshCommand.HopLaunch(inner, hasSecret = mode != SshCommand.Mode.PROBE),
        ),
        configFile = "/root/.minis-ssh-private/c_x.conf",
        controlPath = "/root/.minis-ssh/cm/cm_abc",
    )

    // ------------------------------------------------------------ chain rules

    @Test
    fun `chains walk outermost first and depth five is the limit`() {
        val ok = SshHostResolver.jumpChain(listOf(inner, mid, bastion), inner)
        assertTrue(ok is SshHostResolver.Chain.Ok)
        assertEquals(listOf("id-bastion", "id-mid", "id-inner"), (ok as SshHostResolver.Chain.Ok).hops.map { it.id })

        // Five jumps (six hosts) pass; six jumps refuse.
        fun chainOf(jumps: Int): List<SshHostProfile> =
            (0..jumps).map { i -> host("id-$i", "H$i", jump = if (i == 0) "" else "id-${i - 1}") }
        val five = chainOf(5)
        assertTrue(SshHostResolver.jumpChain(five, five.last()) is SshHostResolver.Chain.Ok)
        val six = chainOf(6)
        val bad = SshHostResolver.jumpChain(six, six.last())
        assertTrue(bad is SshHostResolver.Chain.Bad)
        assertTrue((bad as SshHostResolver.Chain.Bad).message.contains("longer than 5 hops"))
    }

    @Test
    fun `self missing and cyclic chains are named errors never direct`() {
        val self = host("id-self", "Self", jump = "id-self")
        assertTrue(SshHostResolver.jumpChain(listOf(self), self) is SshHostResolver.Chain.Bad)
        val orphan = host("id-orphan", "Orphan", jump = "id-gone")
        val missing = SshHostResolver.jumpChain(listOf(orphan), orphan)
        assertTrue(missing is SshHostResolver.Chain.Bad)
        assertTrue((missing as SshHostResolver.Chain.Bad).message.contains("no longer exists"))
        val a = host("id-a", "A", jump = "id-b")
        val b = host("id-b", "B", jump = "id-a")
        val cycle = SshHostResolver.jumpChain(listOf(a, b), a)
        assertTrue(cycle is SshHostResolver.Chain.Bad)
        assertTrue((cycle as SshHostResolver.Chain.Bad).message.contains("loops back"))
    }

    // -------------------------------------------------------- generated config

    @Test
    fun `generated config carries per hop auth trust and proxyjump links`() {
        val text = SshCommand.configText(chainLaunch())
        val blocks = text.split("\nHost ").map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(4, blocks.size) // header + 3 hops
        assertTrue(blocks[1].startsWith("minis-ssh-id-bastion"))
        assertTrue(blocks[2].startsWith("minis-ssh-id-mid"))
        assertTrue(blocks[3].startsWith("minis-ssh-id-inner"))
        // Links: outermost has none, each next jumps through the previous.
        assertFalse(blocks[1].contains("ProxyJump"))
        assertTrue(blocks[2].contains("ProxyJump minis-ssh-id-bastion"))
        assertTrue(blocks[3].contains("ProxyJump minis-ssh-id-mid"))
        // Per-hop endpoint/user/host-key lookup name.
        assertTrue(blocks[1].contains("HostName bastion.example.com"))
        assertTrue(blocks[1].contains("Port 2201"))
        assertTrue(blocks[1].contains("User alice"))
        assertTrue(blocks[1].contains("HostKeyAlias [bastion.example.com]:2201"))
        assertTrue(blocks[2].contains("HostKeyAlias 10.0.0.2"))
        assertTrue(blocks[3].contains("HostKeyAlias [10.0.0.5]:2222"))
        // Strict checking against the pins on every hop.
        assertEquals(3, text.split("StrictHostKeyChecking yes").size - 1)
        assertFalse(text.contains("accept-new"))
        assertEquals(3, text.split("UserKnownHostsFile " + SshCommand.KNOWN_HOSTS_FILE).size - 1)
        // Auth isolation: password hops offer no key, the key hop no password.
        assertTrue(blocks[1].contains("PreferredAuthentications password,keyboard-interactive"))
        assertTrue(blocks[1].contains("PubkeyAuthentication no"))
        assertTrue(blocks[1].contains("NumberOfPasswordPrompts 1"))
        assertTrue(blocks[2].contains("IdentityFile /root/.minis-ssh-private/k_x_1"))
        assertTrue(blocks[2].contains("PreferredAuthentications publickey"))
        assertTrue(blocks[2].contains("PasswordAuthentication no"))
        assertTrue(blocks[3].contains("PreferredAuthentications password,keyboard-interactive"))
        // Hardening on every hop, no forwarding/agent/local command.
        for (line in listOf(
            "IdentityAgent none", "ForwardAgent no", "ForwardX11 no",
            "ClearAllForwardings yes", "PermitLocalCommand no",
            "GSSAPIAuthentication no", "IdentitiesOnly yes", "GlobalKnownHostsFile /dev/null",
        )) {
            assertEquals(line, 3, text.split(line).size - 1)
        }
        // Prompting hops are not batch; nothing secret-shaped is in the file.
        assertEquals(3, text.split("BatchMode no").size - 1)
        assertFalse(text.contains("password123"))
    }

    @Test
    fun `probe config accepts new only on the target and offers it no credential`() {
        val text = SshCommand.configText(chainLaunch(mode = SshCommand.Mode.PROBE))
        val blocks = text.split("\nHost ").map { it.trim() }.filter { it.isNotEmpty() }
        // Jump hops: strict against pins, real auth.
        assertTrue(blocks[1].contains("StrictHostKeyChecking yes"))
        assertTrue(blocks[1].contains("PreferredAuthentications password,keyboard-interactive"))
        assertTrue(blocks[2].contains("StrictHostKeyChecking yes"))
        assertTrue(blocks[2].contains("IdentityFile /root/.minis-ssh-private/k_x_1"))
        // Target: accept-new into the throwaway file, no credential at all.
        assertTrue(blocks[3].contains("StrictHostKeyChecking accept-new"))
        assertTrue(blocks[3].contains("UserKnownHostsFile /root/.minis-ssh-private/p_x"))
        assertTrue(blocks[3].contains("PubkeyAuthentication no"))
        assertTrue(blocks[3].contains("PasswordAuthentication no"))
        assertTrue(blocks[3].contains("KbdInteractiveAuthentication no"))
        assertTrue(blocks[3].contains("IdentityFile /dev/null"))
        assertTrue(blocks[3].contains("BatchMode yes"))
        assertEquals(1, text.split("accept-new").size - 1)
    }

    @Test
    fun `a hop without a secret is batch so it can never prompt`() {
        val launch = chainLaunch().copy(
            hops = listOf(
                SshCommand.HopLaunch(bastion, hasSecret = true),
                SshCommand.HopLaunch(mid, keyFile = "/root/.minis-ssh-private/k_x_1", hasSecret = false),
                SshCommand.HopLaunch(inner, hasSecret = true),
            ),
        )
        val blocks = SshCommand.configText(launch).split("\nHost ")
        assertTrue(blocks[2].contains("BatchMode yes"))
        assertTrue(blocks[1].contains("BatchMode no"))
    }

    // ---------------------------------------------------------------- launcher

    @Test
    fun `chain launcher addresses the alias through the generated config`() {
        val launch = chainLaunch()
        assertEquals(listOf("-F", "/root/.minis-ssh-private/c_x.conf"), SshCommand.sshOptions(launch))
        val text = SshCommand.launcher(launch)
        assertTrue(text.contains("'-F' '/root/.minis-ssh-private/c_x.conf'"))
        assertTrue(text.contains(" -tt -- 'minis-ssh-id-inner' 'REMOTE' </dev/null\n"))
        // The inner address never appears in the launcher; it is in the config.
        assertFalse(text.contains("10.0.0.5"))
        assertFalse(text.contains("bastion.example.com"))
        assertTrue(text.contains("MINIS_SSH_SECRET_MANIFEST='/root/.minis-ssh-private/s_x.manifest'"))
        assertTrue(text.contains("-o ControlPath=none"))
    }

    @Test
    fun `reuse launcher keys the socket by chain and resets askpass markers`() {
        val text = SshCommand.launcher(chainLaunch(reuse = true))
        assertTrue(text.contains("-o ControlPath='/root/.minis-ssh/cm/cm_abc'"))
        assertTrue(text.contains("MINIS_SSH_KEEP=1"))
        assertTrue(text.contains("rm -f \"\$MINIS_SSH_SECRET_PREFIX\"*.used"))
        assertTrue(text.contains("-o ControlMaster=no -o ControlPath=\"\$M\""))
        assertFalse(text.contains("%C"))
    }

    @Test
    fun `control socket name changes with any chain part`() {
        val base = listOf("id-bastion|bastion.example.com|2201|alice|password|", "pw1", "id-inner|10.0.0.5|2222|bob|password|", "pw2")
        val name = SshCommand.controlSocketName(base)
        assertEquals(name, SshCommand.controlSocketName(base.toList()))
        assertTrue(name.startsWith("cm_"))
        for (i in base.indices) {
            val changed = base.toMutableList().also { it[i] = it[i] + "x" }
            assertFalse("part $i", name == SshCommand.controlSocketName(changed))
        }
        assertFalse(name == SshCommand.controlSocketName(base.reversed()))
        assertFalse(name.contains("pw1"))
    }

    // ----------------------------------------------------------------- askpass

    private class AskpassFixture {
        val dir: File = File.createTempFile("minis-askpass", "").apply { delete(); mkdirs() }
        val script = File(dir, "askpass")
        val manifest = File(dir, "s_x.manifest")

        init {
            script.writeText(SshCommand.ASKPASS_SCRIPT)
            script.setExecutable(true)
        }

        fun secret(name: String, value: String): File =
            File(dir, name).apply { writeText(value) }

        fun writeManifest(entries: List<SshCommand.SecretEntry>) {
            manifest.writeText(SshCommand.secretManifest(entries))
        }

        fun ask(prompt: String, keep: Boolean = false): Pair<Int, String> {
            val pb = ProcessBuilder("/bin/sh", script.absolutePath, prompt)
                .redirectErrorStream(true)
            pb.environment()["MINIS_SSH_SECRET_MANIFEST"] = manifest.absolutePath
            if (keep) pb.environment()["MINIS_SSH_KEEP"] = "1"
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(10, TimeUnit.SECONDS))
            return p.exitValue() to out
        }
    }

    private fun pwEntry(hop: SshHostProfile, file: File): SshCommand.SecretEntry {
        val (m1, m2) = SshCommand.passwordMatchers(hop)
        return SshCommand.SecretEntry(SshCommand.alias(hop), "pw", m1, m2, file.absolutePath)
    }

    @Test
    fun `askpass serves each hop its own password in chain order`() {
        assumeTrue(File("/bin/sh").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_x_0", "bastion-pw")
        val s2 = f.secret("s_x_1", "inner-pw")
        f.writeManifest(listOf(pwEntry(bastion, s1), pwEntry(inner, s2)))
        // OpenSSH's prompt carries the HostKeyAlias, port included.
        assertEquals(0 to "bastion-pw", f.ask("alice@[bastion.example.com]:2201's password: "))
        assertFalse(s1.exists()) // one-shot: deleted as served
        assertEquals(0 to "inner-pw", f.ask("bob@[10.0.0.5]:2222's password: "))
        assertFalse(s2.exists())
        // Nothing left to serve a third prompt.
        assertEquals(1, f.ask("bob@[10.0.0.5]:2222's password: ").first)
    }

    @Test
    fun `askpass refuses a prompt naming a later hop without consuming`() {
        assumeTrue(File("/bin/sh").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_x_0", "bastion-pw")
        val s2 = f.secret("s_x_1", "inner-pw")
        f.writeManifest(listOf(pwEntry(bastion, s1), pwEntry(inner, s2)))
        // The inner prompt first (or an outer server mimicking it): refused,
        // and neither secret is consumed.
        assertEquals(1, f.ask("bob@[10.0.0.5]:2222's password: ").first)
        assertTrue(s1.exists() && s2.exists())
        assertEquals(0 to "bastion-pw", f.ask("alice@[bastion.example.com]:2201's password: "))
        // A repeat prompt for the served hop gets nothing, not the inner secret.
        assertEquals(1, f.ask("alice@[bastion.example.com]:2201's password: ").first)
        assertEquals(0 to "inner-pw", f.ask("bob@[10.0.0.5]:2222's password: "))
    }

    @Test
    fun `askpass generic prompt only serves a single secret run`() {
        assumeTrue(File("/bin/sh").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_x_0", "bastion-pw")
        val s2 = f.secret("s_x_1", "inner-pw")
        f.writeManifest(listOf(pwEntry(bastion, s1), pwEntry(inner, s2)))
        // A PAM-style generic prompt cannot be attributed to a hop; with two
        // secrets it fails closed rather than risk the inner credential.
        assertEquals(1, f.ask("Password: ").first)
        assertTrue(s1.exists() && s2.exists())
        // Single-secret run: the generic prompt is unambiguous.
        f.writeManifest(listOf(pwEntry(bastion, s1)))
        assertEquals(0 to "bastion-pw", f.ask("Password: "))
    }

    @Test
    fun `askpass passphrase prompt is matched by key file and keep preserves the file`() {
        assumeTrue(File("/bin/sh").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_x_0", "bastion-pw")
        val s2 = f.secret("s_x_1", "mid-passphrase")
        val keyPath = "/root/.minis-ssh-private/k_x_1"
        f.writeManifest(
            listOf(
                pwEntry(bastion, s1),
                SshCommand.SecretEntry(SshCommand.alias(mid), "pass", keyPath, "", s2.absolutePath),
            ),
        )
        // Passphrase prompt before the bastion password: refused.
        assertEquals(1, f.ask("Enter passphrase for key '$keyPath': ").first)
        assertEquals(0 to "bastion-pw", f.ask("alice@[bastion.example.com]:2201's password: ", keep = true))
        assertTrue(s1.exists()) // KEEP: master-creation fallback may need it again
        // But the marker still blocks serving it twice in one attempt.
        assertEquals(1, f.ask("alice@[bastion.example.com]:2201's password: ", keep = true).first)
        assertEquals(0 to "mid-passphrase", f.ask("Enter passphrase for key '$keyPath': ", keep = true))
    }

    @Test
    fun `password matchers carry the host key alias`() {
        assertEquals(
            "alice@[bastion.example.com]:2201's password" to "alice@bastion.example.com's password",
            SshCommand.passwordMatchers(bastion),
        )
        assertEquals(
            "ops@10.0.0.2's password" to "ops@10.0.0.2's password",
            SshCommand.passwordMatchers(mid),
        )
    }

    // ------------------------------------------------------------- scrub/blame

    @Test
    fun `scrub and attribution cover every hop`() {
        val hops = listOf(bastion, mid, inner)
        val out = "ssh: connect to host bastion.example.com port 2201: Connection refused\n" +
            "bob@10.0.0.5: Permission denied (password)."
        val clean = SshCommand.scrub(out, hops)
        assertFalse(clean.contains("bastion.example.com"))
        assertFalse(clean.contains("10.0.0.5"))
        assertTrue(clean.contains("[Bastion]"))
        assertTrue(clean.contains("[Inner]"))
        assertEquals(inner, SshCommand.attributeHop(out, hops))
        assertEquals(
            bastion,
            SshCommand.attributeHop("ssh: connect to host minis-ssh-id-bastion port 2201: Connection refused", hops),
        )
        assertEquals(inner, SshCommand.attributeHop("something else", hops))
    }

    // ------------------------------------------------------------------ import

    @Test
    fun `import rebuilds a multi hop proxyjump as a chain`() {
        var n = 0
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = SshConfigImport.parseSshConfig(
                """
                Host bastion
                  HostName bastion.example.com
                  User alice
                Host mid
                  HostName 10.0.0.2
                  User ops
                Host inner
                  HostName 10.0.0.5
                  User bob
                  ProxyJump bastion,mid
                """.trimIndent(),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-imp-" + (++n) },
        )
        val byName = plan.saves.associateBy { it.name }
        assertEquals(setOf("bastion", "mid", "inner"), byName.keys)
        assertEquals(byName.getValue("mid").id, byName.getValue("inner").jumpHostId)
        assertEquals(byName.getValue("bastion").id, byName.getValue("mid").jumpHostId)
        assertEquals("", byName.getValue("bastion").jumpHostId)
        assertEquals("", byName.getValue("inner").jumpNote)
        assertTrue(plan.warnings.any { it.contains("rebuilt as the chain") })
        val chain = SshHostResolver.jumpChain(plan.saves, byName.getValue("inner"))
        assertTrue(chain is SshHostResolver.Chain.Ok)
        assertEquals(
            listOf("bastion", "mid", "inner"),
            (chain as SshHostResolver.Chain.Ok).hops.map { it.name },
        )
    }

    @Test
    fun `import intermediate hop keeps its own multi hop chain`() {
        var n = 0
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = SshConfigImport.parseSshConfig(
                """
                Host inner
                  HostName 10.0.0.5
                  User bob
                  ProxyJump bastion,mid
                Host mid
                  HostName 10.0.0.2
                  User ops
                  ProxyJump edge,bastion
                Host bastion
                  HostName bastion.example.com
                  User alice
                Host edge
                  HostName edge.example.com
                  User alice
                """.trimIndent(),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-imp-" + (++n) },
        )
        val byName = plan.saves.associateBy { it.name }
        assertEquals(setOf("inner", "mid", "bastion", "edge"), byName.keys)
        assertEquals(byName.getValue("mid").id, byName.getValue("inner").jumpHostId)
        assertEquals(byName.getValue("bastion").id, byName.getValue("mid").jumpHostId)
        assertEquals(byName.getValue("edge").id, byName.getValue("bastion").jumpHostId)
    }

    @Test
    fun `import multi hop through an existing intermediate is skipped not shortened`() {
        val existingMid = host("id-mid", "mid", host = "10.0.0.2", user = "ops")
        val existingBastion = host("id-bastion", "bastion", host = "bastion.example.com", user = "alice")
        var n = 0
        val plan = SshConfigImport.planImport(
            existing = listOf(existingBastion, existingMid),
            entries = SshConfigImport.parseSshConfig(
                """
                Host inner
                  HostName 10.0.0.5
                  User bob
                  ProxyJump bastion,mid
                """.trimIndent(),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-imp-" + (++n) },
        )
        // mid is not in the import and does not jump through bastion yet:
        // re-pointing it silently would change other hosts' topology.
        assertTrue(plan.saves.none { it.name == "inner" })
        assertTrue(plan.warnings.any { it.contains("will not be re-pointed silently") })
    }

    @Test
    fun `import multi hop with an unknown hop is skipped`() {
        var n = 0
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = SshConfigImport.parseSshConfig(
                """
                Host mid
                  HostName 10.0.0.2
                  User ops
                Host inner
                  HostName 10.0.0.5
                  User bob
                  ProxyJump nowhere,mid
                """.trimIndent(),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-imp-" + (++n) },
        )
        assertTrue(plan.saves.none { it.name == "inner" })
        assertTrue(plan.warnings.any { it.contains("nowhere") })
    }
}
