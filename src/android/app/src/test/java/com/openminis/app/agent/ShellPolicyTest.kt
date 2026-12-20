package com.openminis.app.agent

import com.openminis.app.agent.CommandRisk.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The single shell approval policy: read-only runs; writes, dangerous,
 * network and vault-env commands ask; remembered safe grants are the only
 * exception and never cover dangerous/network/vault. No presets, no
 * approval-skipping mode.
 */
class ShellPolicyTest {

    private fun prompt(
        level: Level = Level.NORMAL,
        isNetwork: Boolean = false,
        hasVaultEnv: Boolean = false,
        covered: Boolean = false,
    ) = ShellPolicy.needsPrompt(level, isNetwork, hasVaultEnv, covered)

    @Test
    fun `read-only runs without asking, everything else asks`() {
        assertFalse(prompt(level = Level.READ_ONLY))
        assertTrue(prompt()) // ordinary write
        assertTrue(prompt(level = Level.DANGEROUS))
        assertTrue(prompt(isNetwork = true))
        assertTrue(prompt(hasVaultEnv = true))
    }

    @Test
    fun `network and vault ask even when read-only or covered`() {
        assertTrue(prompt(level = Level.READ_ONLY, isNetwork = true))
        assertTrue(prompt(level = Level.READ_ONLY, hasVaultEnv = true))
        assertTrue(prompt(isNetwork = true, covered = true))
        assertTrue(prompt(hasVaultEnv = true, covered = true))
    }

    @Test
    fun `a remembered grant covers only ordinary writes`() {
        assertFalse(prompt(covered = true))
        assertTrue(prompt(level = Level.DANGEROUS, covered = true))
    }

    @Test
    fun `grants never cover network or dangerous commands`() {
        assertFalse(ShellGrants.isCovered("git push origin main", listOf("git push")))
        assertFalse(ShellGrants.isCovered("curl https://example.com", listOf("curl")))
        assertFalse(ShellGrants.isCovered("npm install lodash", listOf("npm install")))
        assertFalse(ShellGrants.isCovered("./gradlew test && rm -rf /", listOf("./gradlew test")))
        assertTrue(ShellGrants.isCovered("./gradlew test", listOf("./gradlew test")))
    }

    @Test
    fun `network detection`() {
        assertTrue(ShellPolicy.isNetworkCommand("curl -s https://example.com"))
        assertTrue(ShellPolicy.isNetworkCommand("git push origin main"))
        assertTrue(ShellPolicy.isNetworkCommand("npm install lodash"))
        assertTrue(ShellPolicy.isNetworkCommand("ls && ssh host uptime"))
        assertFalse(ShellPolicy.isNetworkCommand("git status"))
        assertFalse(ShellPolicy.isNetworkCommand("./gradlew test"))
        assertFalse(ShellPolicy.isNetworkCommand("npm test"))
    }

    @Test
    fun `session remembers validate and revoke`() {
        val sid = "test-session-policy"
        ShellPolicy.clearSessionGrants(sid)
        ShellPolicy.addSessionGrant(sid, "/root/app", "./gradlew test")
        ShellPolicy.addSessionGrant(sid, "/root/app", "rm -rf") // never grantable
        ShellPolicy.addSessionGrant(sid, "/root/app", "git push") // network: never
        assertEquals(listOf("./gradlew test"), ShellPolicy.sessionGrantsFor(sid, "/root/app"))
        assertTrue(
            ShellGrants.isCovered(
                "./gradlew test --tests Foo",
                ShellPolicy.sessionGrantsFor(sid, "/root/app"),
            ),
        )
        ShellPolicy.removeSessionGrant(
            ShellPolicy.sessionKey(sid, "/root/app"), "./gradlew test",
        )
        assertTrue(ShellPolicy.sessionGrantsFor(sid, "/root/app").isEmpty())
    }

    @Test
    fun `approval dialog rows for session remember`() {
        val verdict = CommandRisk.classify("./gradlew test")
        val change = ShellApproval.pendingChange(
            "./gradlew test", verdict, "/root/app",
            rememberPrefix = "./gradlew test",
            sessionRememberPrefix = "./gradlew test",
        )
        assertEquals(3, change.items.size)
        // Dangerous, network and vault-env commands get no remember rows.
        val dangerous = ShellApproval.pendingChange(
            "git reset --hard", CommandRisk.classify("git reset --hard"), "/root/app",
            rememberPrefix = "git reset", sessionRememberPrefix = "git reset",
        )
        assertEquals(1, dangerous.items.size)
        val network = ShellApproval.pendingChange(
            "git push", CommandRisk.classify("git push"), "/root/app",
            rememberPrefix = "git push", sessionRememberPrefix = "git push",
            isNetwork = true,
        )
        assertEquals(1, network.items.size)
        val vault = ShellApproval.pendingChange(
            "ls", CommandRisk.classify("ls"), "/root/app",
            rememberPrefix = "ls", sessionRememberPrefix = "ls", hasVaultEnv = true,
        )
        assertEquals(1, vault.items.size)
        assertTrue(vault.items.single().newDisplay.contains("vault"))
    }

    @Test
    fun `stale preset preference keys are deleted, shadow key is not`() {
        val stale = ShellApproval.STALE_PREFS.flatMap { it.second }
        assertTrue("preset" in stale)
        assertTrue("prompt_network" in stale)
        assertTrue("categories_by_project" in stale)
        assertTrue("shell.approval.risky.enabled" in stale)
        assertTrue("shell.approval.changes.enabled" in stale)
        // shell_approval prefs are shared with ShadowGit; its key survives.
        assertFalse(ShadowGit.KEY_ENABLED in stale)
    }
}
