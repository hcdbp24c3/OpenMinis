package com.openminis.app.agent.ssh

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m15-ssh] Pure rules of the SSH environment. No host is contacted. */
class SshCoreTest {

    private fun profile(
        name: String = "Build box",
        host: String = "example.com",
        port: Int = 22,
        user: String = "user",
        auth: String = SshHostProfile.AUTH_KEY,
        key: String = "vault-1",
        dir: String = "",
    ) = SshHostProfile(id = "p-1", name = name, host = host, port = port, user = user, auth = auth, vaultKeyId = key, defaultDir = dir)

    // ------------------------------------------------------------- profiles

    @Test
    fun `a plain profile is valid`() {
        assertTrue(SshProfileRules.errors(profile()).isEmpty())
        assertTrue(SshProfileRules.isValid(profile(port = 2222, dir = "/srv/app")))
    }

    @Test
    fun `hosts that could be read as options or urls are refused`() {
        assertNotNull(SshProfileRules.hostError(""))
        assertNotNull(SshProfileRules.hostError("-oProxyCommand=x"))
        assertNotNull(SshProfileRules.hostError("ssh://example.com"))
        assertNotNull(SshProfileRules.hostError("user@example.com"))
        assertNotNull(SshProfileRules.hostError("example.com/path"))
        assertNotNull(SshProfileRules.hostError("example.com; id"))
        assertNotNull(SshProfileRules.hostError("exa mple.com"))
        assertNotNull(SshProfileRules.hostError("example.com\nx"))
        assertNull(SshProfileRules.hostError("example.com"))
        assertNull(SshProfileRules.hostError("192.0.2.10"))
        assertNull(SshProfileRules.hostError("2001:db8::1"))
        assertEquals("2001:db8::1", SshProfileRules.normalizeHost(" [2001:db8::1] "))
    }

    @Test
    fun `users ports names and directories are checked`() {
        assertNotNull(SshProfileRules.userError(""))
        assertNotNull(SshProfileRules.userError("-l"))
        assertNotNull(SshProfileRules.userError("a b"))
        assertNotNull(SshProfileRules.userError("a;b"))
        assertNull(SshProfileRules.userError("user"))
        assertNull(SshProfileRules.userError("deploy_1"))
        assertNotNull(SshProfileRules.portError(0))
        assertNotNull(SshProfileRules.portError(65536))
        assertNull(SshProfileRules.portError(22))
        assertNotNull(SshProfileRules.nameError(" "))
        assertNotNull(SshProfileRules.nameError("a\"b"))
        assertNotNull(SshProfileRules.nameError("a\nb"))
        assertNull(SshProfileRules.dirError(""))
        assertNull(SshProfileRules.dirError("/srv/app"))
        assertNotNull(SshProfileRules.dirError("srv/app"))
        assertNotNull(SshProfileRules.dirError("/srv/../etc"))
        assertNotNull(SshProfileRules.dirError("/srv/a\nb"))
        assertEquals("/srv/app", SshProfileRules.normalizeDir(" /srv/app// "))
        assertEquals("/", SshProfileRules.normalizeDir("//"))
    }

    @Test
    fun `key login needs a key and an unknown login kind is refused`() {
        assertFalse(SshProfileRules.isValid(profile(key = "")))
        assertTrue(SshProfileRules.isValid(profile(auth = SshHostProfile.AUTH_PASSWORD, key = "")))
        assertFalse(SshProfileRules.isValid(profile(auth = "agent")))
    }

    @Test
    fun `profiles survive storage and carry no secret field`() {
        val list = listOf(profile(), profile(port = 2222, dir = "/srv/app").copy(id = "p-2", name = "Second"))
        val raw = SshProfileRules.encode(list)
        assertEquals(list, SshProfileRules.decode(raw))
        assertFalse(raw.contains("password", ignoreCase = true))
        assertFalse(raw.contains("passphrase", ignoreCase = true))
        assertTrue(SshProfileRules.decode(null).isEmpty())
        assertTrue(SshProfileRules.decode("not json").isEmpty())
    }

    // ------------------------------------------------------------ known hosts

    private val blobA = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEy"
    private val blobB = "ZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7fH1+f4CBgoOEhYaHiImKi4yNjo+QkZKTlJWW"
    private val keyA = SshKnownHosts.HostKey("ssh-ed25519", blobA)
    private val keyB = SshKnownHosts.HostKey("ssh-ed25519", blobB)

    @Test
    fun `fingerprint is the unpadded base64 sha256 of the key blob`() {
        assertEquals("SHA256:MwmEfO5FS0+Z3P6P3FURp7oWjOC25WhO9z+QMNAJuLU", SshKnownHosts.fingerprint(keyA))
        assertEquals("SHA256:TSlPrIHaC0priEQ1Oxkjubp9nOXBWXr+ADaE7dXDd6c", SshKnownHosts.fingerprint(keyB))
        assertEquals("ED25519", SshKnownHosts.typeLabel("ssh-ed25519"))
        assertEquals("RSA", SshKnownHosts.typeLabel("rsa-sha2-512"))
        assertEquals("ECDSA", SshKnownHosts.typeLabel("ecdsa-sha2-nistp256"))
    }

    @Test
    fun `known hosts lines are parsed and junk is ignored`() {
        assertEquals(keyA, SshKnownHosts.parseLine("example.com ssh-ed25519 $blobA"))
        assertEquals(keyA, SshKnownHosts.parseLine("[example.com]:2222 ssh-ed25519 $blobA comment"))
        assertNull(SshKnownHosts.parseLine("# example.com ssh-ed25519 $blobA"))
        assertNull(SshKnownHosts.parseLine("@revoked example.com ssh-ed25519 $blobA"))
        assertNull(SshKnownHosts.parseLine("example.com ssh-ed25519"))
        assertNull(SshKnownHosts.parseLine("example.com ssh-ed25519 not*base64*at*all*here"))
        assertNull(SshKnownHosts.parseLine(""))
        val text = "example.com ssh-ed25519 $blobA\n\nexample.com ssh-ed25519 $blobA\nexample.com ssh-ed25519 $blobB\n"
        assertEquals(listOf(keyA, keyB), SshKnownHosts.parse(text))
    }

    @Test
    fun `an unknown host is unknown a pinned key matches and anything else is changed`() {
        assertEquals(SshKnownHosts.Decision.UNKNOWN, SshKnownHosts.decide(emptyList(), keyA))
        assertEquals(SshKnownHosts.Decision.MATCH, SshKnownHosts.decide(listOf(keyA), keyA))
        assertEquals(SshKnownHosts.Decision.CHANGED, SshKnownHosts.decide(listOf(keyA), keyB))
        // Another algorithm than the pinned one is not silently accepted either.
        assertEquals(
            SshKnownHosts.Decision.CHANGED,
            SshKnownHosts.decide(listOf(keyA), SshKnownHosts.HostKey("ssh-rsa", blobA)),
        )
    }

    @Test
    fun `pins render as known hosts lines in ssh's own host form`() {
        val text = SshKnownHosts.render(
            mapOf(
                SshKnownHosts.pinKey("Example.com", 22) to listOf(keyA),
                SshKnownHosts.pinKey("example.org", 2222) to listOf(keyB),
                "broken" to listOf(keyA),
                "bad host|22" to listOf(keyA),
            ),
        )
        assertEquals("example.com ssh-ed25519 $blobA\n[example.org]:2222 ssh-ed25519 $blobB\n", text)
        assertEquals("example.com|22", SshKnownHosts.pinKey("EXAMPLE.com", 22))
        assertEquals(listOf(keyA, keyB), SshKnownHosts.decodeKeys(SshKnownHosts.encodeKeys(listOf(keyA, keyB))))
        assertTrue(SshKnownHosts.decodeKeys("garbage").isEmpty())
    }

    // ---------------------------------------------------------------- command

    @Test
    fun `single quoting survives every quote`() {
        assertEquals("'plain'", SshCommand.q("plain"))
        assertEquals("'it'\\''s'", SshCommand.q("it's"))
        assertEquals("''", SshCommand.q(""))
    }

    @Test
    fun `the remote line carries the script only as base64`() {
        val script = "echo 'hi'; rm -rf \"\$HOME\" `id` \$(id) \\ \n# é"
        val line = SshCommand.remoteLine(script)
        assertTrue(line.startsWith("sh -c '"))
        assertTrue(line.endsWith(" minis " + SshCommand.b64(script)))
        // Exactly two single quotes: the fixed wrapper has none of its own.
        assertEquals(2, line.count { it == '\'' })
        assertFalse(line.contains("rm -rf"))
        assertFalse(line.contains('`'))
        assertFalse(line.contains('\\'))
        assertFalse(line.contains('\n'))
        assertTrue(line.contains("</dev/null"))
        assertFalse(SshCommand.remoteLine(script, keepStdin = true).contains("</dev/null"))
    }

    @Test
    fun `a shell script sets up the terminal then changes directory then runs the command untouched`() {
        val s = SshCommand.shellScript("/srv/it's here", "make test")
        val cd = s.indexOf("cd -- '/srv/it'\\''s here' || exit 97\n")
        assertTrue(cd > 0)
        assertTrue(s.indexOf("TERM=dumb") in 0 until cd)
        assertTrue(s.endsWith("\nmake test"))
        assertFalse(SshCommand.shellScript(null, "make test").contains("cd "))
        // ~/… expands against the remote home, never quoted literally.
        assertTrue(SshCommand.shellScript("~/work", "pwd").contains("cd -- \"\$HOME\"/'work' || exit 97"))
        assertTrue(SshCommand.shellScript("~", "pwd").contains("cd -- \"\$HOME\" || exit 97"))
        assertFalse(SshCommand.shellScript("~/work", "pwd").contains("'~/work'"))
    }

    @Test
    fun `oversized and NUL scripts are refused before anything is sent`() {
        assertNull(SshCommand.scriptError("echo ok"))
        assertNotNull(SshCommand.scriptError("a\u0000b"))
        assertNotNull(SshCommand.scriptError("x".repeat(SshCommand.MAX_SCRIPT_BYTES + 1)))
        // Counted in bytes, not characters.
        assertNotNull(SshCommand.scriptError("é".repeat(SshCommand.MAX_SCRIPT_BYTES / 2 + 1)))
        assertNull(SshCommand.scriptError("x".repeat(SshCommand.MAX_SCRIPT_BYTES)))
    }

    @Test
    fun `every real connection checks the host key strictly and offers no agent`() {
        // The policy lives in the generated config now (direct hosts
        // included), not on the ssh command line (audit 49182 TB-2).
        for (mode in listOf(SshCommand.Mode.TTY, SshCommand.Mode.PIPE)) {
            val launch = SshCommand.Launch(
                profile(), mode, "REMOTE",
                keyFile = "/root/.minis-ssh-private/k_0",
                configFile = "/root/.minis-ssh-private/c.conf",
            )
            assertEquals(listOf("-F", "/root/.minis-ssh-private/c.conf"), SshCommand.sshOptions(launch))
            val text = SshCommand.configText(launch)
            assertTrue(text.contains("StrictHostKeyChecking yes"))
            assertFalse(text.contains("accept-new"))
            assertTrue(text.contains("UserKnownHostsFile " + SshCommand.KNOWN_HOSTS_FILE))
            assertTrue(text.contains("GlobalKnownHostsFile /dev/null"))
            assertTrue(text.contains("IdentityAgent none"))
            assertTrue(text.contains("IdentitiesOnly yes"))
            assertTrue(text.contains("BatchMode yes"))
            assertTrue(text.contains("HostName example.com"))
            assertTrue(text.contains("RemoteCommand REMOTE"))
            // The launcher itself names neither endpoint nor command.
            val launcher = SshCommand.launcher(launch)
            assertFalse(launcher.contains("example.com"))
            assertFalse(launcher.contains("REMOTE"))
        }
    }

    @Test
    fun `the probe trusts nothing and offers no credential`() {
        val launch = SshCommand.Launch(
            profile(), SshCommand.Mode.PROBE, "true", keyFile = "/k",
            knownHostsFile = "/root/.minis-ssh-private/p",
            configFile = "/root/.minis-ssh-private/c.conf",
        )
        val text = SshCommand.configText(launch)
        assertTrue(text.contains("StrictHostKeyChecking accept-new"))
        assertTrue(text.contains("UserKnownHostsFile /root/.minis-ssh-private/p"))
        assertFalse(text.contains("UserKnownHostsFile " + SshCommand.KNOWN_HOSTS_FILE))
        assertTrue(text.contains("PubkeyAuthentication no"))
        assertTrue(text.contains("PasswordAuthentication no"))
        assertTrue(text.contains("KbdInteractiveAuthentication no"))
        assertTrue(text.contains("BatchMode yes"))
        assertFalse(text.contains("IdentityFile /k"))
        assertFalse(SshCommand.launcher(launch).contains("SSH_ASKPASS"))
    }

    @Test
    fun `no launcher or config ever disables host key checking`() {
        for (mode in SshCommand.Mode.values()) {
            for (reuse in listOf(false, true)) {
                val launch = SshCommand.Launch(
                    profile(port = 2222), mode, "true",
                    secretManifest = "/root/.minis-ssh-private/manifest",
                    secretPrefix = "/root/.minis-ssh-private/s_",
                    reuse = reuse,
                    configFile = "/root/.minis-ssh-private/c.conf",
                )
                for (text in listOf(SshCommand.launcher(launch), SshCommand.configText(launch))) {
                    assertFalse(text.contains("StrictHostKeyChecking no"))
                    assertFalse(text.contains("StrictHostKeyChecking=off"))
                    assertFalse(text.contains("StrictHostKeyChecking off"))
                }
            }
        }
    }

    @Test
    fun `a password never appears in the launcher only the name of its one-shot file`() {
        val launch = SshCommand.Launch(
            profile(auth = SshHostProfile.AUTH_PASSWORD, key = ""), SshCommand.Mode.TTY, "true",
            secretManifest = "/root/.minis-ssh-private/manifest",
            secretPrefix = "/root/.minis-ssh-private/s_",
            configFile = "/root/.minis-ssh-private/c.conf",
        )
        val text = SshCommand.launcher(launch)
        assertTrue(text.contains("SSH_ASKPASS='/root/.minis-ssh-private/askpass'"))
        assertTrue(text.contains("SSH_ASKPASS_REQUIRE=force"))
        assertTrue(text.contains("MINIS_SSH_SECRET_MANIFEST='/root/.minis-ssh-private/manifest'"))
        assertFalse(text.contains("sshpass"))
        val config = SshCommand.configText(launch)
        assertTrue(config.contains("BatchMode no"))
        assertTrue(config.contains("PubkeyAuthentication no"))
        assertTrue(SshCommand.ASKPASS_SCRIPT.contains("rm -f"))
    }

    @Test
    fun `the launcher addresses the per run alias and picks the terminal mode`() {
        val tty = SshCommand.launcher(
            SshCommand.Launch(
                profile(port = 2222), SshCommand.Mode.TTY, "REMOTE",
                keyFile = "/root/.minis-ssh-private/k_0",
                configFile = "/root/.minis-ssh-private/c.conf", runToken = "abc123",
            ),
        )
        assertTrue(tty.contains(" -tt -- 'minis-ssh-abc123-0' </dev/null\n"))
        assertTrue(tty.contains("'-F' '/root/.minis-ssh-private/c.conf'"))
        assertFalse(tty.contains("example.com"))
        assertFalse(tty.contains("2222"))
        assertFalse(tty.contains("REMOTE"))
        assertTrue(tty.contains("-o ControlPath=none"))
        assertTrue(tty.startsWith("#!/bin/sh\ncommand -v ssh >/dev/null 2>&1 || { echo MINIS_SSH_NO_CLIENT; exit 96; }\n"))
        val pipe = SshCommand.launcher(
            SshCommand.Launch(
                profile(), SshCommand.Mode.PIPE, "REMOTE", keyFile = "/k",
                stdinFile = "/root/.minis-ssh/x_1.in", stdoutFile = "/root/.minis-ssh/x_2.out",
                configFile = "/root/.minis-ssh-private/c.conf", runToken = "abc123",
            ),
        )
        assertTrue(pipe.contains(" -T -- 'minis-ssh-abc123-0' < '/root/.minis-ssh/x_1.in' > '/root/.minis-ssh/x_2.out'\n"))
        val reuse = SshCommand.launcher(
            SshCommand.Launch(
                profile(), SshCommand.Mode.TTY, "REMOTE", keyFile = "/k", reuse = true,
                configFile = "/root/.minis-ssh-private/c.conf",
                controlPath = "/root/.minis-ssh/cm/cm_abc",
            ),
        )
        assertTrue(reuse.contains("M=none\n"))
        assertTrue(reuse.contains("-o ControlMaster=no -o ControlPath=\"\$M\""))
    }

    // ------------------------------------------------------- classification

    @Test
    fun `only ssh's own status is read as a connection failure`() {
        assertNull(SshCommand.classify(0, "Connection refused"))
        assertNull(SshCommand.classify(1, "ssh: connect to host example.com port 22: Connection refused"))
        assertNull(SshCommand.classify(96, "something else"))
        assertEquals(SshCommand.Failure.NO_CLIENT, SshCommand.classify(96, "MINIS_SSH_NO_CLIENT\n"))
        assertEquals(SshCommand.Failure.NO_BASE64, SshCommand.classify(95, "MINIS_SSH_NO_BASE64\n"))
    }

    @Test
    fun `ssh failures are told apart`() {
        fun c(text: String) = SshCommand.classify(255, text)
        assertEquals(SshCommand.Failure.DNS, c("ssh: Could not resolve hostname example.com: Name does not resolve"))
        assertEquals(SshCommand.Failure.REFUSED, c("ssh: connect to host example.com port 22: Connection refused"))
        assertEquals(SshCommand.Failure.TIMEOUT, c("ssh: connect to host example.com port 22: Connection timed out"))
        assertEquals(SshCommand.Failure.TIMEOUT, c("ssh: connect to host example.com port 22: Operation timed out"))
        assertEquals(SshCommand.Failure.UNREACHABLE, c("ssh: connect to host example.com port 22: No route to host"))
        assertEquals(SshCommand.Failure.UNREACHABLE, c("ssh: connect to host example.com port 22: Network is unreachable"))
        assertEquals(SshCommand.Failure.AUTH, c("user@example.com: Permission denied (publickey,password)."))
        assertEquals(SshCommand.Failure.HOST_KEY_UNKNOWN, c("No ED25519 host key is known for example.com and you have requested strict checking.\nHost key verification failed."))
        assertEquals(
            SshCommand.Failure.HOST_KEY_CHANGED,
            c("@@@@@@@@@@@\n@    WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED!     @\nHost key verification failed."),
        )
        assertEquals(SshCommand.Failure.KEY_FILE, c("Load key \"/root/.minis-ssh-private/k_0\": invalid format"))
        assertEquals(SshCommand.Failure.CLOSED, c("kex_exchange_identification: Connection closed by remote host"))
        assertEquals(SshCommand.Failure.OTHER, c("something unexpected"))
    }

    @Test
    fun `failure sentences name the label never the address`() {
        val p = profile(name = "Build box", host = "example.com", user = "deploy")
        for (f in SshCommand.Failure.values()) {
            val text = SshCommand.describe(f, p.name)
            assertFalse(f.name, text.contains("example.com"))
            assertFalse(f.name, text.contains("deploy"))
            assertTrue(f.name, text.isNotBlank())
        }
        assertTrue(SshCommand.describe(SshCommand.Failure.NO_CLIENT, "x").contains("apk add openssh-client"))
        assertTrue(SshCommand.describe(SshCommand.Failure.HOST_KEY_CHANGED, "x").contains("Forget host key"))
        assertTrue(SshCommand.needsUser(SshCommand.Failure.HOST_KEY_CHANGED))
        assertTrue(SshCommand.needsUser(SshCommand.Failure.AUTH))
        assertFalse(SshCommand.needsUser(SshCommand.Failure.TIMEOUT))
    }

    @Test
    fun `the address is scrubbed from output and carriage returns are dropped`() {
        val p = profile(name = "Build box", host = "example.com")
        assertEquals("ssh: connect to host [Build box] port 22", SshCommand.scrub("ssh: connect to host EXAMPLE.com port 22", p))
        assertEquals("a\nb\n", SshCommand.stripCarriageReturns("a\r\nb\r\n"))
    }

    @Test
    fun `a connection failure replaces ssh's text and a cd failure is explained`() {
        val p = profile(name = "Build box", host = "example.com")
        val refused = SshShell.render(p, null, "ssh: connect to host example.com port 22: Connection refused\n(exit code: 255)", 255, SshCommand.Failure.REFUSED)
        assertTrue(refused.startsWith("Error: the command did NOT run on the host"))
        assertFalse(refused.contains("example.com"))
        val dropped = SshShell.render(p, null, "step 1 done\r\nclient_loop: send disconnect: Broken pipe\r\n", 255, SshCommand.Failure.CLOSED)
        assertTrue(dropped.startsWith("step 1 done"))
        assertTrue(dropped.contains("unknown"))
        val cd = SshShell.render(p, "/srv/gone", "sh: cd: /srv/gone: No such file or directory", 97, null)
        assertTrue(cd.contains("/srv/gone"))
        assertTrue(cd.contains("did not run"))
        assertEquals("plain\noutput", SshShell.render(p, null, "plain\r\noutput", 0, null))
    }

    // ------------------------------------------------------------ environment

    @Test
    fun `phone paths stay local in a remote conversation`() {
        assertTrue(SshEnvironment.isLocalPath("/var/minis"))
        assertTrue(SshEnvironment.isLocalPath("/var/minis/attachments/a.png"))
        assertFalse(SshEnvironment.isLocalPath("/var/minisx/a"))
        assertFalse(SshEnvironment.isLocalPath("/srv/app"))
        assertFalse(SshEnvironment.isLocalPath("~/app"))
    }

    @Test
    fun `the remote directory resolves from the argument the session and the profile`() {
        val p = profile(dir = "/srv/default")
        assertEquals("/srv/default", SshEnvironment.resolveCwd(null, null, p).dir)
        assertNull(SshEnvironment.resolveCwd(null, null, p).remember)
        assertEquals("/srv/stored", SshEnvironment.resolveCwd(null, "/srv/stored", p).dir)
        assertNull(SshEnvironment.resolveCwd(null, null, profile()).dir)

        val explicit = SshEnvironment.resolveCwd("/srv/new/", "/srv/stored", p)
        assertEquals("/srv/new", explicit.dir)
        assertEquals("/srv/new", explicit.remember)
        assertNull(explicit.error)

        val home = SshEnvironment.resolveCwd("~", "/srv/stored", p)
        assertTrue(home.clear)
        assertEquals("/srv/default", home.dir)
        assertNull(home.remember)

        assertNotNull(SshEnvironment.resolveCwd("/var/minis/workspace/x", null, p).error)
        assertNotNull(SshEnvironment.resolveCwd("relative/dir", null, p).error)
        assertNotNull(SshEnvironment.resolveCwd("/srv/../etc", null, p).error)
    }

    @Test
    fun `grants are kept apart per environment host and directory`() {
        val a = SshEnvironment.grantKey("p-1", "/srv/app")
        assertEquals("ssh:p-1:/srv/app", a)
        assertNotEquals(a, SshEnvironment.grantKey("p-2", "/srv/app"))
        assertNotEquals(a, SshEnvironment.grantKey("p-1", "/srv/other"))
        assertEquals("ssh:p-1:~", SshEnvironment.grantKey("p-1", null))
        // A local project directory always starts with a slash, so it can never equal a remote key.
        assertFalse(a.startsWith("/"))
        assertFalse(SshEnvironment.grantKey("p-1", null).startsWith("/"))
        assertTrue(SshEnvironment.approvalPlace(profile(), "/srv/app").contains("SSH host \"Build box\""))
    }

    @Test
    fun `the prompt block names the label and user but never the address or port`() {
        val p = profile(name = "Build box", host = "example.com", port = 2222, user = "deploy")
        val text = SshEnvironment.promptFragment(p, "/srv/app", hasProject = false)
        assertTrue(text.contains("\"Build box\""))
        assertTrue(text.contains("deploy"))
        assertTrue(text.contains("/srv/app"))
        assertFalse(text.contains("example.com"))
        assertFalse(text.contains("2222"))
        assertFalse(text.contains("vault-1"))
        assertTrue(text.contains("/var/minis/"))
        assertTrue(text.contains("shell_job"))
        assertTrue(text.contains("turn_changes"))
        assertTrue(text.contains("\"environment\": \"local\""))
        assertTrue(SshEnvironment.promptFragment(p, null, hasProject = false).contains("remote home directory"))
    }

    @Test
    fun `a mid-turn switch hands the call back once`() {
        assertNull(SshEnvironment.switchMessage(null, "local", null))
        assertNull(SshEnvironment.switchMessage("local", "local", null))
        assertNull(SshEnvironment.switchMessage("p-1", "p-1", "Build box"))
        val toRemote = SshEnvironment.switchMessage("local", "p-1", "Build box")
        assertNotNull(toRemote)
        assertTrue(toRemote!!.contains("NOT run"))
        assertTrue(toRemote.contains("\"Build box\""))
        val toLocal = SshEnvironment.switchMessage("p-1", "local", null)
        assertTrue(toLocal!!.contains("local sandbox"))
    }

    // ------------------------------------------------------------------ tools

    private fun shellTool() = AgentToolDefinition(
        name = "shell_execute",
        description = "d",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "t"),
            "command" to AgentToolParam("string", "c"),
            "cwd" to AgentToolParam("string", "local cwd"),
        ),
        required = listOf("tool_title", "command"),
        propertyOrdering = listOf("tool_title", "command", "cwd"),
    )

    @Test
    fun `only shell_execute gains the environment parameter in a remote conversation`() {
        val other = AgentToolDefinition(name = "file_read", description = "d", parameters = mapOf("path" to AgentToolParam("string", "p")), required = listOf("path"))
        val out = SshTools.adjust(listOf(shellTool(), other), "Build box")
        assertSame(other, out[1])
        val shell = out[0]
        val env = shell.parameters[SshEnvironment.ARG_ENVIRONMENT]
        assertNotNull(env)
        assertEquals(listOf("remote", "local"), env!!.enumValues)
        assertTrue(env.description.contains("\"Build box\""))
        assertTrue(shell.parameters["cwd"]!!.description.contains("SSH HOST"))
        assertEquals(listOf("tool_title", "command"), shell.required)
        assertEquals(listOf("tool_title", "command", "cwd", "environment"), shell.propertyOrdering)
    }

    @Test
    fun `remote paths are quoted absolute home-relative or resolved against the remote directory`() {
        assertEquals("'/srv/it'\\''s/a b.txt'", SshTools.pathExpr("/srv/it's/a b.txt", null).first)
        assertEquals("\"\$HOME\"", SshTools.pathExpr("~", null).first)
        assertEquals("\"\$HOME\"/'notes/\$(id).txt'", SshTools.pathExpr("~/notes/\$(id).txt", null).first)
        assertEquals("'/srv/app/src/Main.kt'", SshTools.pathExpr("src/Main.kt", "/srv/app/").first)
        assertNull(SshTools.pathExpr("src/Main.kt", null).first)
        assertNotNull(SshTools.pathExpr("src/Main.kt", null).second)
        assertNull(SshTools.pathExpr("/a\nb", null).first)
        assertNull(SshTools.pathExpr("  ", null).first)
    }

    @Test
    fun `transfer results and errors are read back`() {
        assertEquals(12L, SshTools.parseOk("noise\nMINIS_OK 12\n"))
        assertNull(SshTools.parseOk("MINIS_OK twelve"))
        assertNull(SshTools.parseOk(""))
        assertEquals(9000000L, SshTools.parseSize("MINIS_SIZE 9000000"))
        assertNull(SshTools.parseSize("#!/bin/sh"))
        assertTrue(SshTools.fileError(44, "/srv/a", "Build box")!!.contains("not found"))
        assertTrue(SshTools.fileError(45, "/srv/a", "Build box")!!.contains("directory"))
        assertTrue(SshTools.fileError(51, "/srv/a", "Build box")!!.contains("changed"))
        assertNull(SshTools.fileError(1, "/srv/a", "Build box"))
    }

    @Test
    fun `search runs in the remote directory and checks for ripgrep first`() {
        val local = "cd '/' || exit 97\nrg --files -g '*.kt' -- '.' 2>&1 | head -n 101\n"
        val remote = SshTools.remoteSearchScript(local, "/srv/it's")
        assertTrue(remote.startsWith("cd '/srv/it'\\''s' || exit 97\ncommand -v rg >/dev/null 2>&1 || { echo MINIS_NO_RG; exit 94; }\nrg --files"))
        assertFalse(remote.contains("cd '/' "))
        assertTrue(SshTools.remoteSearchScript(local, null).startsWith("cd || exit 97\n"))
    }

    @Test
    fun `fallback search quotes the pattern and gives up on shapes it cannot express`() {
        val grep = SshTools.grepFallbackScript(JSONObject().put("pattern", "it's \$(id)").put("glob", "*.kt").put("limit", 5), "/srv/app")
        assertNotNull(grep)
        assertTrue(grep!!.contains("-e 'it'\\''s \$(id)' -- '.'"))
        assertTrue(grep.contains("--include='*.kt'"))
        assertTrue(grep.contains("head -n 6"))
        assertNull(SshTools.grepFallbackScript(JSONObject(), "/srv/app"))
        val glob = SshTools.globFallbackScript(JSONObject().put("pattern", "**/*.kt"), null)
        assertNotNull(glob)
        assertTrue(glob!!.contains("-name '*.kt'"))
        assertNull(SshTools.globFallbackScript(JSONObject().put("pattern", "src/**/*.kt"), null))
        assertNull(SshTools.globFallbackScript(JSONObject().put("pattern", "*.{kt,java}"), null))
    }
}
