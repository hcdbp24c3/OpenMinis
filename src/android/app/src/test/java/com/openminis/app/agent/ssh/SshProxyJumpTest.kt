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
        secretManifest = "/root/.minis-ssh-private/manifest",
        secretPrefix = "/root/.minis-ssh-private/s_",
        knownHostsFile = if (mode == SshCommand.Mode.PROBE) "/root/.minis-ssh-private/p" else SshCommand.KNOWN_HOSTS_FILE,
        reuse = reuse,
        hops = listOf(
            SshCommand.HopLaunch(bastion, hasSecret = true),
            SshCommand.HopLaunch(mid, keyFile = "/root/.minis-ssh-private/k_1", hasSecret = true),
            SshCommand.HopLaunch(inner, hasSecret = mode != SshCommand.Mode.PROBE),
        ),
        configFile = "/root/.minis-ssh-private/c.conf",
        runToken = "tok42",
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
        assertTrue(blocks[1].startsWith("minis-ssh-tok42-0"))
        assertTrue(blocks[2].startsWith("minis-ssh-tok42-1"))
        assertTrue(blocks[3].startsWith("minis-ssh-tok42-2"))
        // Links: outermost has none, each next jumps through the previous.
        assertFalse(blocks[1].contains("ProxyJump"))
        assertTrue(blocks[2].contains("ProxyJump minis-ssh-tok42-0"))
        assertTrue(blocks[3].contains("ProxyJump minis-ssh-tok42-1"))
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
        assertTrue(blocks[2].contains("IdentityFile /root/.minis-ssh-private/k_1"))
        assertTrue(blocks[2].contains("PreferredAuthentications publickey"))
        assertTrue(blocks[2].contains("PasswordAuthentication no"))
        assertTrue(blocks[3].contains("PreferredAuthentications password,keyboard-interactive"))
        // Hardening on every hop, no forwarding/agent/local command.
        for (line in listOf(
            "IdentityAgent none", "ForwardAgent no", "ForwardX11 no",
            "ClearAllForwardings yes", "PermitLocalCommand no",
            "IdentitiesOnly yes", "GlobalKnownHostsFile /dev/null",
        )) {
            assertEquals(line, 3, text.split(line).size - 1)
        }
        // The sandbox Alpine openssh-client has no GSSAPI compiled in:
        // naming the option makes every connection print an
        // "Unsupported option" warning. PreferredAuthentications above
        // is what keeps GSSAPI (and everything else) out.
        assertFalse(text.contains("GSSAPIAuthentication"))
        // Prompting hops are not batch; nothing secret-shaped is in the file.
        assertEquals(3, text.split("BatchMode no").size - 1)
        assertFalse(text.contains("password123"))
        // The remote line is the target block's RemoteCommand only,
        // and no profile id reaches the file (per-run aliases).
        assertEquals(1, text.split("RemoteCommand REMOTE").size - 1)
        assertTrue(blocks[3].contains("RemoteCommand REMOTE"))
        assertFalse(text.contains("id-bastion"))
        assertFalse(text.contains("id-inner"))
    }

    @Test
    fun `generated config only names options the sandbox client supports`() {
        // Every keyword configText can emit, across direct/chain/probe
        // shapes. The sandbox client is Alpine's openssh-client, built
        // without GSSAPI: an option it does not know is not fatal, it
        // prints `c.conf line N: Unsupported option "..."` into the
        // test/exec output (device report 02/01/2027, GSSAPIAuthentication
        // at line 21 of a one-hop pasted-key config). Adding a keyword
        // here means checking it against that build first.
        val allowed = setOf(
            "Host", "HostName", "Port", "User", "HostKeyAlias",
            "StrictHostKeyChecking", "UserKnownHostsFile",
            "GlobalKnownHostsFile", "UpdateHostKeys", "CanonicalizeHostname",
            "VerifyHostKeyDNS", "ConnectTimeout", "ConnectionAttempts",
            "LogLevel", "IdentityAgent", "ForwardAgent", "ForwardX11",
            "ClearAllForwardings", "PermitLocalCommand",
            "HostbasedAuthentication", "IdentitiesOnly",
            "ServerAliveInterval", "ServerAliveCountMax", "IdentityFile",
            "PubkeyAuthentication", "PasswordAuthentication",
            "KbdInteractiveAuthentication", "PreferredAuthentications",
            "NumberOfPasswordPrompts", "BatchMode", "RemoteCommand",
            "ProxyJump",
        )
        val launches = listOf(
            chainLaunch(),
            chainLaunch(mode = SshCommand.Mode.PROBE),
            SshCommand.Launch(
                profile = mid, mode = SshCommand.Mode.PIPE, remoteLine = "REMOTE",
                hops = listOf(SshCommand.HopLaunch(mid, keyFile = "/root/.minis-ssh-private/k_0")),
                configFile = "/root/.minis-ssh-private/c.conf", runToken = "tok1",
            ),
        )
        for (launch in launches) {
            for (line in SshCommand.configText(launch).lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val keyword = trimmed.substringBefore(' ')
                assertTrue("unsupported config option: $keyword", keyword in allowed)
            }
        }
    }

    @Test
    fun `probe config accepts new only on the target and offers it no credential`() {
        val text = SshCommand.configText(chainLaunch(mode = SshCommand.Mode.PROBE))
        val blocks = text.split("\nHost ").map { it.trim() }.filter { it.isNotEmpty() }
        // Jump hops: strict against pins, real auth.
        assertTrue(blocks[1].contains("StrictHostKeyChecking yes"))
        assertTrue(blocks[1].contains("PreferredAuthentications password,keyboard-interactive"))
        assertTrue(blocks[2].contains("StrictHostKeyChecking yes"))
        assertTrue(blocks[2].contains("IdentityFile /root/.minis-ssh-private/k_1"))
        // Target: accept-new into the throwaway file, no credential at all.
        assertTrue(blocks[3].contains("StrictHostKeyChecking accept-new"))
        assertTrue(blocks[3].contains("UserKnownHostsFile /root/.minis-ssh-private/p"))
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
                SshCommand.HopLaunch(mid, keyFile = "/root/.minis-ssh-private/k_1", hasSecret = false),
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
        assertEquals(listOf("-F", "/root/.minis-ssh-private/c.conf"), SshCommand.sshOptions(launch))
        val text = SshCommand.launcher(launch)
        assertTrue(text.contains("'-F' '/root/.minis-ssh-private/c.conf'"))
        assertTrue(text.contains(" -tt -- 'minis-ssh-tok42-2' </dev/null\n"))
        // Neither address nor command appears in the launcher; both
        // are in the config inside the private directory.
        assertFalse(text.contains("10.0.0.5"))
        assertFalse(text.contains("bastion.example.com"))
        assertFalse(text.contains("REMOTE"))
        assertTrue(text.contains("MINIS_SSH_SECRET_MANIFEST='/root/.minis-ssh-private/manifest'"))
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
        val manifest = File(dir, "manifest")

        init {
            script.writeText(SshCommand.ASKPASS_SCRIPT)
            script.setExecutable(true)
        }

        fun secret(name: String, value: String): File =
            File(dir, name).apply { writeText(value) }

        fun writeManifest(entries: List<SshCommand.SecretEntry>) {
            manifest.writeText(SshCommand.secretManifest(entries))
        }

        /**
         * Run the helper as ssh would. [parentAlias] simulates the
         * parent ssh process's cmdline (bash `exec -a`): the target
         * process is addressed by its alias, a ProxyJump child carries
         * the jump hop's alias. Null simulates /proc being unreadable
         * (the parent cmdline names no manifest alias).
         */
        fun ask(prompt: String, keep: Boolean = false, parentAlias: String? = null): Pair<Int, String> {
            fun q(v: String) = "'" + v.replace("'", "'\\''") + "'"
            val pb = if (parentAlias != null) {
                // Two levels: the exec -a process is the askpass
                // helper's PARENT (as ssh is), so it must spawn the
                // helper rather than become it.
                val inner = "/bin/sh " + q(script.absolutePath) + " " + q(prompt) + "; exit \$?"
                ProcessBuilder(
                    "/bin/bash", "-c",
                    "exec -a " + q("ssh -F cfg -- " + parentAlias) +
                        " /bin/bash -c " + q(inner),
                )
            } else {
                ProcessBuilder("/bin/sh", script.absolutePath, prompt)
            }.redirectErrorStream(true)
            pb.environment()["MINIS_SSH_SECRET_MANIFEST"] = manifest.absolutePath
            if (keep) pb.environment()["MINIS_SSH_KEEP"] = "1"
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(10, TimeUnit.SECONDS))
            return p.exitValue() to out
        }
    }

    private fun pwEntry(hop: SshHostProfile, index: Int, file: File): SshCommand.SecretEntry {
        val (m1, m2) = SshCommand.passwordMatchers(hop)
        return SshCommand.SecretEntry(SshCommand.aliasFor("tok42", index), "pw", m1, m2, file.absolutePath)
    }

    @Test
    fun `askpass serves each hop its own password by parent alias`() {
        assumeTrue(File("/bin/sh").canExecute() && File("/bin/bash").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_0", "bastion-pw")
        val s2 = f.secret("s_1", "inner-pw")
        f.writeManifest(listOf(pwEntry(bastion, 0, s1), pwEntry(inner, 2, s2)))
        // The ProxyJump child's cmdline names the bastion alias; the
        // target process names the inner alias. Prompt text is
        // server-controlled and does not decide.
        assertEquals(0 to "bastion-pw", f.ask("alice@[bastion.example.com]:2201's password: ", parentAlias = "minis-ssh-tok42-0"))
        assertFalse(s1.exists()) // one-shot: deleted as served
        assertEquals(0 to "inner-pw", f.ask("bob@[10.0.0.5]:2222's password: ", parentAlias = "minis-ssh-tok42-2"))
        assertFalse(s2.exists())
        // Nothing left to serve a repeat prompt from either process.
        assertEquals(1, f.ask("bob@[10.0.0.5]:2222's password: ", parentAlias = "minis-ssh-tok42-2").first)
        assertEquals(1, f.ask("alice@[bastion.example.com]:2201's password: ", parentAlias = "minis-ssh-tok42-0").first)
    }

    @Test
    fun `askpass outer hop mimicking the inner prompt still only gets its own secret`() {
        assumeTrue(File("/bin/sh").canExecute() && File("/bin/bash").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_0", "bastion-pw")
        val s2 = f.secret("s_1", "inner-pw")
        f.writeManifest(listOf(pwEntry(bastion, 0, s1), pwEntry(inner, 2, s2)))
        // A hostile bastion asks again in exactly the inner prompt's
        // form: the asking process is still the bastion's, so it can
        // only ever receive the bastion secret - and that is spent.
        assertEquals(0 to "bastion-pw", f.ask("bob@[10.0.0.5]:2222's password: ", parentAlias = "minis-ssh-tok42-0"))
        assertEquals(1, f.ask("bob@[10.0.0.5]:2222's password: ", parentAlias = "minis-ssh-tok42-0").first)
        assertTrue(s2.exists())
        assertEquals(0 to "inner-pw", f.ask("Password: ", parentAlias = "minis-ssh-tok42-2"))
    }

    @Test
    fun `askpass with several secrets and no parent alias fails closed`() {
        assumeTrue(File("/bin/sh").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_0", "bastion-pw")
        val s2 = f.secret("s_1", "inner-pw")
        f.writeManifest(listOf(pwEntry(bastion, 0, s1), pwEntry(inner, 2, s2)))
        // /proc unreadable: even a prompt in exact OpenSSH form for
        // the head hop is not served - it could be the outer hop
        // mimicking a later one (audit 49182 T-1).
        assertEquals(1, f.ask("alice@[bastion.example.com]:2201's password: ").first)
        assertEquals(1, f.ask("Password: ").first)
        assertTrue(s1.exists() && s2.exists())
        // Single-secret run: nothing to confuse, the prompt fallback
        // still serves a generic PAM prompt.
        f.writeManifest(listOf(pwEntry(bastion, 0, s1)))
        assertEquals(0 to "bastion-pw", f.ask("Password: "))
    }

    @Test
    fun `askpass passphrase is served to its hop and keep preserves the file`() {
        assumeTrue(File("/bin/sh").canExecute() && File("/bin/bash").canExecute())
        val f = AskpassFixture()
        val s1 = f.secret("s_0", "bastion-pw")
        val s2 = f.secret("s_1", "mid-passphrase")
        val keyPath = "/root/.minis-ssh-private/k_1"
        f.writeManifest(
            listOf(
                pwEntry(bastion, 0, s1),
                SshCommand.SecretEntry(SshCommand.aliasFor("tok42", 1), "pass", keyPath, "", s2.absolutePath),
            ),
        )
        assertEquals(
            0 to "bastion-pw",
            f.ask("alice@[bastion.example.com]:2201's password: ", keep = true, parentAlias = "minis-ssh-tok42-0"),
        )
        assertTrue(s1.exists()) // KEEP: master-creation fallback may need it again
        // But the marker still blocks serving it twice in one attempt.
        assertEquals(
            1,
            f.ask("alice@[bastion.example.com]:2201's password: ", keep = true, parentAlias = "minis-ssh-tok42-0").first,
        )
        assertEquals(
            0 to "mid-passphrase",
            f.ask("Enter passphrase for key '$keyPath': ", keep = true, parentAlias = "minis-ssh-tok42-1"),
        )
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
            SshCommand.attributeHop("ssh: connect to host minis-ssh-tok42-0 port 2201: Connection refused", hops),
        )
        // The per-run alias is scrubbed to that hop's label.
        assertEquals(
            "ssh: connect to host [Bastion] port 2201",
            SshCommand.scrub("ssh: connect to host minis-ssh-tok42-0 port 2201", hops),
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
