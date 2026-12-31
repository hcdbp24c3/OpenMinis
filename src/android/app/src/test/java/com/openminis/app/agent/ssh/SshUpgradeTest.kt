package com.openminis.app.agent.ssh

import com.openminis.app.agent.PlanMode
import com.openminis.app.agent.ToolResultCap
import com.openminis.app.tools.AgentToolSwitch
import com.openminis.app.tools.AgentTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SSH upgrade to the dsh-ssh 0.6.5 standard: host-reference resolution,
 * detached-job scripts, ssh_config / JSON import-export, cascade decisions,
 * and the registration census of the ssh_* tools. Pure logic only; no host
 * is contacted.
 */
class SshUpgradeTest {

    private fun host(
        id: String,
        name: String,
        host: String = "example.com",
        port: Int = 22,
        user: String = "deploy",
        auth: String = SshHostProfile.AUTH_KEY,
        key: String = "vault-1",
        dir: String = "",
        jump: String = "",
    ) = SshHostProfile(
        id = id, name = name, host = host, port = port, user = user,
        auth = auth, vaultKeyId = key, defaultDir = dir, jumpHostId = jump,
    )

    private val us = host("id-us", "US 6-8 (107.175.127.199)", host = "107.175.127.199")
    private val eu = host("id-eu", "EU box", host = "eu.example.com", port = 2222, user = "root")
    private val hosts = listOf(us, eu)

    private fun found(input: String, list: List<SshHostProfile> = hosts): SshHostProfile? =
        (SshHostResolver.resolve(list, input) as? SshHostResolver.Result.Found)?.profile

    // ------------------------------------------------------------- resolver

    @Test
    fun `resolver accepts name id stripped paren and case variants`() {
        assertEquals(us, found("US 6-8 (107.175.127.199)"))
        assertEquals(us, found("id-us"))
        assertEquals(us, found("US 6-8"))
        assertEquals(us, found("107.175.127.199"))
        assertEquals(us, found("us 6-8"))
        assertEquals(us, found("  US   6-8  "))
        // Fragments need at least three characters (audit S-T1).
        assertNull(found("EU"))
        assertEquals(eu, found("EU b"))
        assertEquals(eu, found("box"))
    }

    @Test
    fun `resolver accepts endpoint forms only with the configured user and port`() {
        assertEquals(us, found("deploy@107.175.127.199"))
        assertEquals(us, found("107.175.127.199:22"))
        assertEquals(us, found("deploy@107.175.127.199:22"))
        assertEquals(eu, found("root@eu.example.com:2222"))
        assertEquals(eu, found("eu.example.com:2222"))
        // A wrong user or port names a different account/machine: no match,
        // and no fragment fallback onto the configured host.
        assertNull(found("root@107.175.127.199"))
        assertNull(found("107.175.127.199:2222"))
        assertNull(found("deploy@eu.example.com"))
        assertNull(found("eu.example.com:22"))
        // An address inside a longer address is not a substring match.
        val longer = listOf(host("id-x", "Other", host = "1107.175.127.199"))
        assertNull(found("107.175.127.199", longer))
    }

    @Test
    fun `resolver accepts bracketed ipv6 endpoints`() {
        val v6 = host("id-v6", "V6", host = "2001:db8::1", port = 2200, user = "ops")
        assertEquals(v6, found("[2001:db8::1]:2200", listOf(v6)))
        assertEquals(v6, found("ops@[2001:db8::1]:2200", listOf(v6)))
        assertEquals(v6, found("2001:db8::1", listOf(v6)))
        assertNull(found("[2001:db8::1]:22", listOf(v6)))
    }

    @Test
    fun `ambiguous references list candidates and unknown ones list hosts`() {
        val a = host("id-a", "Build one", host = "a.example.com")
        val b = host("id-b", "Build two", host = "b.example.com")
        val r = SshHostResolver.resolve(listOf(a, b), "Build")
        assertTrue(r is SshHostResolver.Result.Ambiguous)
        val message = SshHostResolver.ambiguousMessage("Build", (r as SshHostResolver.Result.Ambiguous).matches)
        assertTrue(message.contains("\"Build one\" (id-a)"))
        assertTrue(message.contains("\"Build two\" (id-b)"))
        // Candidate labels never carry the address.
        assertFalse(message.contains("a.example.com"))
        assertTrue(SshHostResolver.resolve(hosts, "nope") is SshHostResolver.Result.Unknown)
        val unknown = SshHostResolver.unknownMessage("nope", hosts)
        assertTrue(unknown.contains("US 6-8"))
        assertFalse(unknown.contains("eu.example.com"))
    }

    @Test
    fun `aliases shown to the model carry no address`() {
        val aliases = SshHostResolver.aliases(eu)
        assertEquals(listOf("EU box", "id-eu"), aliases)
        assertFalse(aliases.any { it.contains("eu.example.com") || it.contains("2222") })
        // Address material in the name is redacted for the model (S-T2).
        assertTrue(SshHostResolver.aliases(us).contains("US 6-8"))
        assertFalse(SshHostResolver.aliases(us).any { it.contains("107.175.127.199") })
        assertEquals("US 6-8", SshHostResolver.displayName(us))
        val text = SshAgentTools.renderHosts(
            hosts, trustedIds = setOf("id-us"),
            fingerprints = mapOf("id-us" to "ED25519 SHA256:abc"),
            jumpNames = emptyMap(), lastTests = emptyMap(),
        )
        assertFalse(text.contains("eu.example.com"))
        assertFalse(text.contains("2222"))
        assertFalse(text.contains("107.175.127.199"))
        assertTrue(text.contains("host key trusted"))
        assertTrue(text.contains("NOT trusted yet"))
    }

    @Test
    fun `names are unique and renaming keeps the id binding`() {
        assertNotNull(SshProfileRules.nameConflict(hosts, host("id-new", "eu box", host = "x.example.com")))
        assertNotNull(SshProfileRules.nameConflict(hosts, host("id-new", " EU   box ", host = "x.example.com")))
        assertNull(SshProfileRules.nameConflict(hosts, host("id-eu", "EU box", host = "eu.example.com")))
        assertNull(SshProfileRules.nameConflict(hosts, host("id-new", "APAC", host = "x.example.com")))
    }

    // ------------------------------------------------------------ jump host

    @Test
    fun `jump chains are walked validated and block deletion`() {
        val bastion = host("id-bastion", "Bastion", host = "b.example.com")
        val inner = host("id-inner", "Inner", host = "10.0.0.5", jump = "id-bastion")
        val chain = SshHostResolver.jumpChain(listOf(bastion, inner), inner)
        assertTrue(chain is SshHostResolver.Chain.Ok)
        assertEquals(listOf("id-bastion", "id-inner"), (chain as SshHostResolver.Chain.Ok).hops.map { it.id })
        assertEquals(listOf(inner), SshHostResolver.dependents(listOf(bastion, inner), "id-bastion"))

        val loopA = host("id-la", "Loop A", host = "a.example.com", jump = "id-lb")
        val loopB = host("id-lb", "Loop B", host = "b.example.com", jump = "id-la")
        assertTrue(SshHostResolver.jumpChain(listOf(loopA, loopB), loopA) is SshHostResolver.Chain.Bad)
        val orphan = host("id-orphan", "Orphan", host = "o.example.com", jump = "id-gone")
        assertTrue(SshHostResolver.jumpChain(listOf(orphan), orphan) is SshHostResolver.Chain.Bad)
        assertFalse(SshProfileRules.isValid(host("id-self", "Self", jump = "id-self")))

        val plan = SshHostStore.cascadePlan(listOf(bastion, inner), "id-bastion")
        assertEquals(listOf("Inner"), plan.blockedBy)
        val sameAddress = host("id-twin", "Twin", host = "EXAMPLE.com")
        assertTrue(SshHostStore.cascadePlan(listOf(us.copy(host = "example.com"), sameAddress), "id-us").pinStillUsed)
        assertFalse(SshHostStore.cascadePlan(hosts, "id-us").pinStillUsed)
    }

    @Test
    fun `jump host id survives storage`() {
        val p = host("id-inner", "Inner", host = "10.0.0.5", jump = "id-bastion")
        val back = SshProfileRules.decode(SshProfileRules.encode(listOf(p)))
        assertEquals(listOf(p), back)
    }

    // --------------------------------------------------------- ssh_config

    @Test
    fun `ssh config parsing reads hosts and skips wildcards and match blocks`() {
        val entries = SshConfigImport.parseSshConfig(
            """
            # a comment
            Host *
              ServerAliveInterval 60
            Host bastion
              HostName bastion.example.com
              User ops
              Port 2200
              IdentityFile ~/.ssh/id_bastion
            Host inner *.internal !bad
              HostName 10.0.0.5
              User=deploy
              ProxyJump bastion
              Port 22
              Port 9999
            Match user bob
              HostName ignored.example.com
            Host plain
            """.trimIndent(),
        )
        assertEquals(listOf("bastion", "inner", "plain"), entries.map { it.name })
        val bastion = entries[0]
        assertEquals("bastion.example.com", bastion.host)
        assertEquals("ops", bastion.user)
        assertEquals(2200, bastion.port)
        assertEquals("id_bastion", bastion.identityFileName)
        val inner = entries[1]
        assertEquals("10.0.0.5", inner.host)
        assertEquals("deploy", inner.user)
        assertEquals("bastion", inner.jumpRef)
        assertEquals(22, inner.port) // first value wins
        assertEquals("plain", entries[2].host)
        assertEquals("", entries[2].user)
    }

    @Test
    fun `export contains no secret and round trips`() {
        val json = SshConfigImport.exportJson(hosts + host("id-in", "Inner", host = "10.0.0.5", jump = "id-us"))
        assertFalse(json.contains("password_", ignoreCase = true))
        assertFalse(json.contains("PRIVATE KEY"))
        val entries = SshConfigImport.parseExportJson(json)
        assertNotNull(entries)
        assertEquals(3, entries!!.size)
        assertEquals("US 6-8 (107.175.127.199)", entries[2].jumpRef)
        assertEquals(entries, SshConfigImport.parseAny(json))
    }

    @Test
    fun `import merges by name keeps logins and downgrades new secrets with warnings`() {
        var n = 0
        val plan = SshConfigImport.planImport(
            existing = hosts,
            entries = listOf(
                // Update: same name, new address; login kept.
                SshConfigImport.Entry(name = "EU box", host = "eu2.example.com", port = 22, user = "root"),
                // Create with a key this phone does not have: downgrade + warn.
                SshConfigImport.Entry(
                    name = "New", host = "new.example.com", user = "deploy",
                    auth = SshHostProfile.AUTH_KEY, vaultKeyId = "vault-elsewhere",
                ),
                // Create with a key this phone has: carried over.
                SshConfigImport.Entry(
                    name = "Keyed", host = "keyed.example.com", user = "deploy",
                    auth = SshHostProfile.AUTH_KEY, vaultKeyId = "vault-1",
                ),
                // No user: skipped.
                SshConfigImport.Entry(name = "NoUser", host = "nouser.example.com"),
            ),
            vaultKeyIds = setOf("vault-1"),
            newId = { "id-new-" + (++n) },
        )
        assertEquals(2, plan.created)
        assertEquals(1, plan.updated)
        val euUpdated = plan.saves.first { it.id == "id-eu" }
        assertEquals("eu2.example.com", euUpdated.host)
        assertEquals("vault-1", euUpdated.vaultKeyId)
        val created = plan.saves.first { it.name == "New" }
        assertEquals(SshHostProfile.AUTH_PASSWORD, created.auth)
        assertEquals("", created.vaultKeyId)
        assertEquals(SshHostProfile.AUTH_KEY, plan.saves.first { it.name == "Keyed" }.auth)
        assertTrue(plan.warnings.any { it.contains("\"New\"") && it.contains("without its key") })
        assertTrue(plan.warnings.any { it.contains("NoUser") })
    }

    @Test
    fun `import resolves proxy jump in the batch and skips an unresolvable one`() {
        var n = 0
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = SshConfigImport.parseSshConfig(
                """
                Host bastion
                  HostName bastion.example.com
                  User ops
                Host inner
                  HostName 10.0.0.5
                  User deploy
                  ProxyJump bastion
                Host stranded
                  HostName 10.0.0.6
                  User deploy
                  ProxyJump nowhere
                """.trimIndent(),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-imp-" + (++n) },
        )
        val bastion = plan.saves.first { it.name == "bastion" }
        val inner = plan.saves.first { it.name == "inner" }
        assertEquals(bastion.id, inner.jumpHostId)
        assertFalse(plan.saves.any { it.name == "stranded" })
        assertTrue(plan.warnings.any { it.contains("stranded") && it.contains("jump host") })
        assertEquals(2, plan.created)
    }

    // ----------------------------------------------------------------- jobs

    @Test
    fun `job start script detaches and never carries the command in plain text`() {
        val id = SshJobs.newJobId("abcdef0123456789")
        assertTrue(SshJobs.isJobId(id))
        assertFalse(SshJobs.isJobId("job-../../etc"))
        assertFalse(SshJobs.isJobId("x"))
        val script = SshJobs.startScript(id, "make SECRET_MARKER_TARGET", "/srv/app")
        assertTrue(script.contains("setsid nohup"))
        assertTrue(script.contains(".minis-ssh/jobs/$id"))
        assertFalse(script.contains("SECRET_MARKER_TARGET"))
        assertEquals(4242, SshJobs.parsePid("banner state=started pid=1\nstate=started pid=4242\n"))
        assertEquals(0, SshJobs.parsePid("unknown"))
        assertEquals(0, SshJobs.parsePid("state=start-failed pid=0"))
    }

    @Test
    fun `job probe and kill scripts parse and guard the pid`() {
        assertEquals(SshJobs.Status.FINISHED, SshJobs.parseProbe("state=finished exit=3").state)
        assertEquals(3, SshJobs.parseProbe("state=finished exit=3").exitCode)
        assertEquals(99, SshJobs.parseProbe("state=running pid=99").pid)
        assertEquals(SshJobs.Status.DEAD, SshJobs.parseProbe("state=dead").state)
        assertEquals(SshJobs.Status.MISSING, SshJobs.parseProbe("state=missing").state)
        val kill = SshJobs.killScript("job-abcdef012345", "KILL")
        assertTrue(kill.contains("/proc/\$PID/cmdline"))
        assertTrue(kill.contains("ID=job-abcdef012345"))
        assertTrue(kill.contains("\$ID/run.sh"))
        assertTrue(kill.contains("kill -KILL \"\$_p\""))
        assertTrue(SshJobs.killScript("job-abcdef012345", "HUP; rm -rf /").contains("kill -TERM \"\$_p\""))
        assertFalse(SshJobs.killScript("job-abcdef012345", "HUP; rm -rf /").contains("rm -rf"))
        assertEquals("killed", SshJobs.parseKillState("state=killed pid=5 signal=TERM"))
        assertTrue(SshJobs.removeScript("job-abcdef012345").contains("case"))
    }

    @Test
    fun `clear drops finished and orphan records and keeps running ones`() {
        fun job(id: String, hostId: String, status: SshJobs.Status) =
            SshJobs.Job(id = id, hostId = hostId, hostName = "H", status = status)
        val jobs = listOf(
            job("job-aaaaaaaaaaaa", "id-us", SshJobs.Status.FINISHED),
            job("job-bbbbbbbbbbbb", "id-us", SshJobs.Status.RUNNING),
            job("job-cccccccccccc", "id-gone", SshJobs.Status.RUNNING),
            job("job-dddddddddddd", "id-eu", SshJobs.Status.KILLED),
        )
        val (clearable, kept) = SshJobs.clearable(jobs, setOf("id-us", "id-eu"))
        assertEquals(
            setOf("job-aaaaaaaaaaaa", "job-cccccccccccc", "job-dddddddddddd"),
            clearable.map { it.id }.toSet(),
        )
        assertEquals(listOf("job-bbbbbbbbbbbb"), kept.map { it.id })
        // Records survive storage; junk ids do not.
        assertEquals(jobs, SshJobs.decode(SshJobs.encode(jobs)))
    }

    // ------------------------------------------------------- tool contracts

    @Test
    fun `ssh tool census definitions and governing switch`() {
        val defs = SshAgentTools.definitions()
        assertEquals(SshAgentTools.NAMES, defs.map { it.name })
        for (def in defs) {
            assertTrue(def.name, def.required.contains("tool_title"))
            assertTrue(def.name, def.parameters.containsKey("tool_title"))
            assertEquals(def.name, def.propertyOrdering?.toSet(), def.parameters.keys)
        }
        val exec = defs.first { it.name == "ssh_exec" }
        assertEquals(listOf("tool_title", "host", "command"), exec.required)
        assertEquals(setOf("tool_title", "host", "command", "cwd", "timeout"), exec.parameters.keys)
        val start = defs.first { it.name == "ssh_job_start" }
        assertEquals(listOf("tool_title", "host", "command"), start.required)
        for (name in SshAgentTools.NAMES) {
            assertEquals(name, AgentToolSwitch.SSH, AgentToolSwitch.governing(name))
        }
        // Off by default for other callers; on with the flag for the main
        // agent only — sub agents get none of them (audit S-C1).
        assertFalse(AgentTools.makeAgentTools().any { it.name in SshAgentTools.NAMES })
        val on = AgentTools.makeAgentTools(sshEnabled = true).map { it.name }
        assertTrue(on.containsAll(SshAgentTools.NAMES))
        val helper = AgentTools.makeAgentTools(isHelper = true, sshEnabled = true).map { it.name }
        assertFalse(helper.any { it in SshAgentTools.NAMES })
        val list = defs.first { it.name == "ssh_job_list" }
        assertEquals(setOf("tool_title", "host", "all"), list.parameters.keys)
        val clear = defs.first { it.name == "ssh_job_clear" }
        assertEquals(setOf("tool_title", "force"), clear.parameters.keys)
    }

    @Test
    fun `plan mode and result caps treat ssh tools like shell`() {
        assertNotNull(PlanMode.refusalFor("ssh_job_start", """{"host":"x","command":"ls"}"""))
        assertNotNull(PlanMode.refusalFor("ssh_job_kill", """{"job_id":"job-aaaaaaaaaaaa"}"""))
        assertNotNull(PlanMode.refusalFor("ssh_exec", """{"host":"x","command":"rm -rf /srv"}"""))
        assertNull(PlanMode.refusalFor("ssh_exec", """{"host":"x","command":"ls -la"}"""))
        assertNull(PlanMode.refusalFor("ssh_hosts", "{}"))
        assertNull(PlanMode.refusalFor("ssh_job_status", """{"job_id":"job-aaaaaaaaaaaa"}"""))
        assertEquals(ToolResultCap.TIGHT_INLINE_TOKENS, ToolResultCap.capTokens("ssh_exec"))
        assertEquals(ToolResultCap.TIGHT_INLINE_TOKENS, ToolResultCap.capTokens("ssh_job_logs"))
    }

    @Test
    fun `cwd timeout and output cap rules`() {
        assertEquals("/srv/app" to null, SshAgentTools.resolveCwd("", eu.copy(defaultDir = "/srv/app")))
        assertEquals("~/work" to null, SshAgentTools.resolveCwd("~/work", eu))
        assertEquals("/srv" to null, SshAgentTools.resolveCwd("/srv/", eu))
        assertNotNull(SshAgentTools.resolveCwd("relative/dir", eu).second)
        assertNotNull(SshAgentTools.resolveCwd("/srv/../etc", eu).second)
        assertNotNull(SshAgentTools.timeoutError(0))
        assertNotNull(SshAgentTools.timeoutError(-5))
        assertNull(SshAgentTools.timeoutError(30))
        assertEquals(1, SshAgentTools.clampTimeout(0))
        assertEquals(SshAgentTools.MAX_TIMEOUT_S, SshAgentTools.clampTimeout(99999))
        val capped = SshAgentTools.capOutput("x".repeat(1000), cap = 100)
        assertTrue(capped.contains("truncated"))
        assertTrue(capped.length < 200)
        assertEquals("short", SshAgentTools.capOutput("short", cap = 100))
    }
}
