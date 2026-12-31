package com.openminis.app.agent.ssh

import com.openminis.app.agent.ShellApproval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the static audit of build 49171 (SSH findings
 * S-C1..C8, S-T1..T12, S-N1..N8). Pure logic only; the remote scripts
 * themselves were also exercised under a local sh during development.
 */
class SshAudit49171Test {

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

    private fun found(input: String, list: List<SshHostProfile>): SshHostProfile? =
        (SshHostResolver.resolve(list, input) as? SshHostResolver.Result.Found)?.profile

    // ------------------------------------------------------------- S-T1/T2

    @Test
    fun `resolver exact collisions across tiers are ambiguous`() {
        val prod = host("id-prod", "Prod", host = "prod.example.com")
        val prodEu = host("id-eu", "Prod (EU)", host = "eu.example.com")
        // "Prod" is one host's name and the other's shortened name.
        assertTrue(
            SshHostResolver.resolve(listOf(prod, prodEu), "Prod")
                is SshHostResolver.Result.Ambiguous,
        )
        // A name that is another host's address.
        val named = host("id-named", "10.0.0.9", host = "named.example.com")
        val addressed = host("id-addr", "Other", host = "10.0.0.9")
        assertTrue(
            SshHostResolver.resolve(listOf(named, addressed), "10.0.0.9")
                is SshHostResolver.Result.Ambiguous,
        )
        // An id that is another host's name.
        val byId = host("shared", "First", host = "a.example.com")
        val byName = host("id-second", "shared", host = "b.example.com")
        assertTrue(
            SshHostResolver.resolve(listOf(byId, byName), "shared")
                is SshHostResolver.Result.Ambiguous,
        )
        // Unambiguous exact references still resolve.
        assertEquals(prodEu, found("Prod (EU)", listOf(prod, prodEu)))
        assertEquals(prod, found("id-prod", listOf(prod, prodEu)))
    }

    @Test
    fun `resolver fragments need three chars and never match addresses`() {
        val aus = host("id-aus", "Australia", host = "au.example.com")
        assertNull(found("us", listOf(aus)))
        assertEquals(aus, found("ustr", listOf(aus)))
        val us = host("id-us", "US 6-8 (107.175.127.199)", host = "107.175.127.199")
        // Partial IP must not fragment-match through the name.
        assertNull(found("107.175.127", listOf(us)))
        assertNull(found("175.127", listOf(us)))
        // Hostname fragment likewise.
        val eu = host("id-eu", "EU box", host = "eu.example.com", user = "root")
        assertNull(found("eu.example", listOf(eu)))
        // User names are case-sensitive in endpoint forms.
        assertNull(found("ROOT@eu.example.com", listOf(eu)))
        assertEquals(eu, found("root@EU.EXAMPLE.COM", listOf(eu)))
        // Bracketed IPv6 without a port resolves (S-N8).
        val v6 = host("id-v6", "V6", host = "2001:db8::1", port = 2200, user = "ops")
        assertEquals(v6, found("[2001:db8::1]", listOf(v6)))
        assertEquals(v6, found("ops@[2001:db8::1]", listOf(v6)))
    }

    @Test
    fun `display name and aliases never carry an address`() {
        val us = host("id-us", "US 6-8 (107.175.127.199)", host = "107.175.127.199")
        assertEquals("US 6-8", SshHostResolver.displayName(us))
        assertFalse(SshHostResolver.aliases(us).any { it.contains("107.") })
        val named = host("id-n", "prod.example.com", host = "prod.example.com")
        assertEquals("SSH host", SshHostResolver.displayName(named))
        val mixed = host("id-m", "Box root@10.0.0.9 fast", host = "10.0.0.9")
        assertFalse(SshHostResolver.displayName(mixed).contains("10.0.0.9"))
        assertFalse(SshHostResolver.candidateLabel(us).contains("107."))
        assertFalse(SshHostResolver.unknownMessage("x", listOf(us)).contains("107."))
    }

    @Test
    fun `jump resolution is exact only`() {
        val bastion = host("id-bastion", "Bastion", host = "b.example.com")
        assertEquals(
            bastion,
            (SshHostResolver.resolveExact(listOf(bastion), "Bastion")
                as SshHostResolver.Result.Found).profile,
        )
        assertTrue(
            SshHostResolver.resolveExact(listOf(bastion), "Bast")
                is SshHostResolver.Result.Unknown,
        )
        assertTrue(
            SshHostResolver.resolveExact(listOf(bastion), "astion")
                is SshHostResolver.Result.Unknown,
        )
    }

    // ------------------------------------------------------------- S-C3/C4

    @Test
    fun `import proxycommand match include and defaults warn or skip`() {
        val parsed = SshConfigImport.parseSshConfigDetailed(
            """
            Include ~/.ssh/config.d/*
            Host *
              User defaultuser
              Port 2200
            Host via-proxy
              HostName 10.0.0.1
              User ops
              ProxyCommand ssh -W %h:%p bastion
            Host plain
              HostName plain.example.com
            Match user bob
              ProxyJump bastion
            """.trimIndent(),
        )
        assertTrue(parsed.warnings.any { it.contains("Include") && it.contains("not followed") })
        assertTrue(parsed.warnings.any { it.contains("Match") })
        assertTrue(parsed.warnings.any { it.contains("Default options") })
        val plain = parsed.entries.first { it.name == "plain" }
        assertEquals("defaultuser", plain.user)
        assertEquals(2200, plain.port)
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = parsed.entries,
            vaultKeyIds = emptySet(),
            newId = { "id-new" },
            parseWarnings = parsed.warnings,
        )
        assertFalse(plan.saves.any { it.name == "via-proxy" })
        assertTrue(plan.warnings.any { it.contains("via-proxy") && it.contains("ProxyCommand") })
        assertTrue(plan.saves.any { it.name == "plain" })
    }

    @Test
    fun `import duplicate host first value wins and bad port skips`() {
        val parsed = SshConfigImport.parseSshConfigDetailed(
            """
            Host dup
              HostName first.example.com
              User first
              Port 2222
            Host dup
              HostName second.example.com
              User second
              Port 22
            Host badport
              HostName bad.example.com
              User ops
              Port notaport
            Host nojump
              HostName nj.example.com
              User ops
              ProxyJump none
            """.trimIndent(),
        )
        assertEquals(3, parsed.entries.size)
        val dup = parsed.entries.first { it.name == "dup" }
        assertEquals("first.example.com", dup.host)
        assertEquals("first", dup.user)
        assertEquals(2222, dup.port)
        assertTrue(parsed.warnings.any { it.contains("Duplicate Host") })
        val nojump = parsed.entries.first { it.name == "nojump" }
        assertEquals("", nojump.jumpRef)
        assertTrue(nojump.jumpSpecified)
        var n = 0
        val plan = SshConfigImport.planImport(emptyList(), parsed.entries, emptySet(), { "id-x-" + (++n) })
        assertFalse(plan.saves.any { it.name == "badport" })
        assertTrue(plan.warnings.any { it.contains("badport") && it.contains("not a valid port") })
        assertTrue(plan.saves.any { it.name == "nojump" && it.jumpHostId.isEmpty() })
    }

    @Test
    fun `import update diff shows endpoint and kept credential`() {
        val existing = listOf(
            host("id-eu", "EU box", host = "eu.example.com", port = 2222, user = "root"),
        )
        val plan = SshConfigImport.planImport(
            existing = existing,
            entries = listOf(
                SshConfigImport.Entry(name = "EU box", host = "other.example.com", port = 22, user = "admin"),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-new" },
        )
        assertEquals(1, plan.updated)
        assertTrue(plan.changes.any { it.contains("root@eu.example.com:2222") && it.contains("admin@other.example.com") })
        assertTrue(plan.changes.any { it.contains("login kept") })
        assertTrue(plan.warnings.any { it.contains("credential is kept") && it.contains("reset") })
    }

    @Test
    fun `import jump orphan cascades and a repeated hop is skipped`() {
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
                  ProxyJump bastion,missing-hop
                Host stranded
                  HostName 10.0.0.6
                  User deploy
                  ProxyJump nowhere
                Host dependent
                  HostName 10.0.0.7
                  User deploy
                  ProxyJump stranded
                Host multihop
                  HostName 10.0.0.8
                  User deploy
                  ProxyJump bastion,bastion
                """.trimIndent(),
            ),
            vaultKeyIds = emptySet(),
            newId = { "id-imp-" + (++n) },
        )
        val names = plan.saves.map { it.name }.toSet()
        assertTrue("bastion" in names)
        assertFalse("inner" in names) // last hop missing: skipped, not direct
        assertFalse("stranded" in names)
        assertFalse("dependent" in names) // jump target itself skipped
        // bastion,bastion repeats a hop: one jumpHostId per host cannot
        // represent it, so the host is skipped, never shortened.
        assertFalse("multihop" in names)
        assertTrue(plan.warnings.any { it.contains("repeats a hop") })
        // No saved profile points at a host that was not saved.
        val savedIds = plan.saves.map { it.id }.toSet()
        assertTrue(plan.saves.all { it.jumpHostId.isEmpty() || it.jumpHostId in savedIds })
    }

    @Test
    fun `export orphan jump is missing never direct`() {
        val orphan = host("id-o", "Orphan", host = "o.example.com", jump = "id-gone")
        assertEquals(listOf("Orphan"), SshConfigImport.orphanJumpNames(listOf(orphan)))
        val json = SshConfigImport.exportJson(listOf(orphan))
        assertTrue(json.contains("\"jumpMissing\": true"))
        val entries = SshConfigImport.parseExportJson(json)
        assertNotNull(entries)
        val plan = SshConfigImport.planImport(emptyList(), entries!!, emptySet(), { "id-n" })
        assertTrue(plan.saves.isEmpty())
        assertTrue(plan.warnings.any { it.contains("jump host was missing") })
    }

    // ------------------------------------------------------------- jobs

    @Test
    fun `job scripts are private bash aware and identity checked`() {
        val id = "job-abcdef012345"
        val start = SshJobs.startScript(id, "make target", "~/work")
        assertTrue(start.contains("umask 077"))
        assertTrue(start.contains("chmod 700"))
        assertTrue(start.contains("chmod 600"))
        assertTrue(start.contains("setsid nohup"))
        assertTrue(start.contains("perl -MPOSIX"))
        assertTrue(start.contains("python3"))
        assertTrue(start.contains("state=start-failed"))
        assertFalse(start.contains("make target"))
        // The runner (base64 inside) runs bash when present and rotates.
        val kill = SshJobs.killScript(id, "TERM")
        assertTrue(kill.contains("minis_identity"))
        assertTrue(kill.contains("minis_job_alive"))
        assertTrue(kill.contains("state=still-running"))
        assertTrue(kill.contains("state=unverified"))
        assertTrue(kill.contains("state=marker-mismatch"))
        val probe = SshJobs.probeScript(id)
        assertTrue(probe.contains("heartbeat"))
        val remove = SshJobs.removeScript(id)
        assertTrue(remove.contains("state=still-running"))
        assertTrue(remove.contains("exit 3"))
        assertFalse(SshJobs.removeScript(id, force = true).contains("exit 3"))
    }

    @Test
    fun `job state parsing ignores banner lines`() {
        val banner = "Welcome\nstate=finished exit=9\nstate=running pid=42\n"
        assertEquals(SshJobs.Status.RUNNING, SshJobs.parseProbe(banner).state)
        assertEquals(42, SshJobs.parseProbe(banner).pid)
        assertEquals("killed", SshJobs.parseKillState("state=still-running\nstate=killed pid=5"))
        assertEquals("unknown", SshJobs.parseKillState("no state here"))
    }

    @Test
    fun `job describe redacts secrets addresses and spoofing`() {
        val job = SshJobs.Job(
            id = "job-abcdef012345",
            hostId = "id-us",
            hostName = "US (107.175.127.199)",
            label = "build\nfake line\u202e",
            command = "TOKEN=supersecretvalue123 curl https://10.0.0.9/x && ssh root@10.0.0.9",
            cwd = "/srv/app",
            status = SshJobs.Status.RUNNING,
            pid = 42,
        )
        val text = SshJobs.describe(job, orphan = false)
        assertFalse(text.contains("supersecretvalue123"))
        assertFalse(text.contains("10.0.0.9"))
        assertFalse(text.contains("107.175.127.199"))
        assertFalse(text.contains("\u202e"))
        assertFalse(text.lines().any { it == "fake line" })
    }

    @Test
    fun `job cap never drops live records and prefix rules hold`() {
        fun job(i: Int, status: SshJobs.Status) = SshJobs.Job(
            id = "job-" + i.toString().padStart(12, '0'),
            hostId = "id-h",
            hostName = "H",
            status = status,
            startedAt = i.toLong(),
        )
        val many = (0 until 150).map { job(it, SshJobs.Status.RUNNING) }
        assertEquals(150, SshJobs.capped(many).size)
        val mixed = (0 until 120).map {
            job(it, if (it < 60) SshJobs.Status.FINISHED else SshJobs.Status.RUNNING)
        }
        val capped = SshJobs.capped(mixed)
        assertEquals(SshJobs.MAX_RECORDS, capped.size)
        assertEquals(60, capped.count { it.status == SshJobs.Status.RUNNING })
        // Prefix: status/logs need >= 10 chars and uniqueness; kill exact.
        val jobs = listOf(job(1, SshJobs.Status.RUNNING), job(2, SshJobs.Status.RUNNING))
        assertNull(SshJobs.findIn(jobs, "job-"))
        assertNull(SshJobs.findIn(jobs, "job-0000000000"))
        assertEquals(jobs[0], SshJobs.findIn(jobs, "job-000000000001"))
        assertEquals(jobs[0], SshJobs.findIn(jobs, jobs[0].id, minPrefixLength = Int.MAX_VALUE))
        assertNull(SshJobs.findIn(jobs, "job-00000000001", minPrefixLength = Int.MAX_VALUE))
    }

    @Test
    fun `job record helpers keep head and tail and sanitize`() {
        val command = "echo start " + "x".repeat(5000) + " echo end-marker"
        val stored = SshJobs.storedCommand(command)
        assertTrue(stored.length <= SshJobs.COMMAND_MAX)
        assertTrue(stored.contains("echo start"))
        assertTrue(stored.contains("end-marker"))
        assertEquals("a b", SshJobs.sanitizeLabel("a\nb\u202e"))
        // Legacy junk ids decode away instead of crashing (S-N8).
        assertTrue(SshJobs.decode("[{\"id\":\"job-../../etc\"}]").isEmpty())
        assertTrue(SshJobs.decode("not json").isEmpty())
        // Pending/unknown records are kept by clear, terminal ones attempted.
        fun job(id: String, status: SshJobs.Status) =
            SshJobs.Job(id = id, hostId = "id-h", hostName = "H", status = status)
        val (candidates, kept) = SshJobs.clearable(
            listOf(
                job("job-aaaaaaaaaaaa", SshJobs.Status.PENDING),
                job("job-bbbbbbbbbbbb", SshJobs.Status.UNKNOWN),
                job("job-cccccccccccc", SshJobs.Status.FINISHED),
            ),
            setOf("id-h"),
        )
        assertEquals(listOf("job-cccccccccccc"), candidates.map { it.id })
        assertEquals(2, kept.size)
    }

    @Test
    fun `job list visibility is session scoped by default`() {
        val mine = SshJobs.Job(
            id = "job-aaaaaaaaaaaa", hostId = "id-h", hostName = "H", sessionId = "s1",
        )
        val theirs = mine.copy(id = "job-bbbbbbbbbbbb", sessionId = "s2")
        val legacy = mine.copy(id = "job-cccccccccccc", sessionId = "")
        assertTrue(SshAgentTools.jobVisibleInList(mine, "s1", all = false))
        assertFalse(SshAgentTools.jobVisibleInList(theirs, "s1", all = false))
        assertFalse(SshAgentTools.jobVisibleInList(legacy, "s1", all = false))
        assertTrue(SshAgentTools.jobVisibleInList(theirs, "s1", all = true))
        assertTrue(SshAgentTools.subAgentRefusal("ssh_exec").contains("NOT run"))
    }

    // ------------------------------------------------------------- misc

    @Test
    fun `profile rules reject spoofing names and colon hosts`() {
        assertNotNull(SshProfileRules.nameError("bad\tname"))
        assertNotNull(SshProfileRules.nameError("bad\u202ename"))
        assertNull(SshProfileRules.nameError("Good name (EU)"))
        assertNotNull(SshProfileRules.hostError("example.com:22"))
        assertNull(SshProfileRules.hostError("2001:db8::1"))
        assertNotNull(SshProfileRules.hostError("2001:db8:::1"))
        assertEquals("a b", SshProfileRules.cleanDisplayText("a\u202e  b"))
    }

    @Test
    fun `approval caption shows head and tail`() {
        val command = "echo harmless " + "x".repeat(5000) + " ; rm -rf /srv/data"
        val caption = ShellApproval.caption(command)
        assertTrue(caption.contains("echo harmless"))
        assertTrue(caption.contains("rm -rf /srv/data"))
        assertTrue(caption.contains("more characters"))
        assertTrue(caption.length < command.length)
    }

    @Test
    fun `control exit command targets the pooled socket without secrets`() {
        // Audit 49182 TB-3: exit is addressed to the exact socket
        // file, with a dummy destination - no endpoint, user or
        // credential is needed or present.
        val cmd = SshCommand.controlExitCommand("/root/.minis-ssh/cm/cm_dead_ab12_cm_xyz")
        assertTrue(cmd.contains("-O exit"))
        assertTrue(cmd.contains("ControlPath='/root/.minis-ssh/cm/cm_dead_ab12_cm_xyz'"))
        assertFalse(cmd.contains("h.example.com"))
        assertFalse(cmd.contains("vault"))
        val check = SshCommand.controlCheckCommand("/root/.minis-ssh/cm/cm_dead_ab12_cm_xyz")
        assertTrue(check.contains("-O check"))
    }
}
