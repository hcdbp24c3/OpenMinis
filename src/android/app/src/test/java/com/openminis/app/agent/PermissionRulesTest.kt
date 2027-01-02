package com.openminis.app.agent

import com.openminis.app.agent.CommandRisk.Level
import com.openminis.app.agent.PermissionRules.Category
import com.openminis.app.agent.PermissionRules.Preset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch2-permissions] Presets, categories, network/vault guardrails. */
class PermissionRulesTest {

    @Test
    fun `every preset keeps risky prompts and none skips approval`() {
        for (preset in listOf(Preset.STRICT, Preset.BALANCED, Preset.TRUSTED)) {
            val settings = PermissionRules.settingsFor(preset)!!
            assertTrue("$preset must ask before risky commands", settings.confirmRisky)
            assertTrue("$preset must ask before network commands", settings.promptNetwork)
        }
        assertTrue(PermissionRules.settingsFor(Preset.STRICT)!!.confirmChanges)
        assertFalse(PermissionRules.settingsFor(Preset.BALANCED)!!.confirmChanges)
        assertTrue(PermissionRules.settingsFor(Preset.TRUSTED)!!.confirmChanges)
        assertEquals(
            setOf(Category.BUILD, Category.TEST, Category.LINT),
            PermissionRules.settingsFor(Preset.TRUSTED)!!.defaultCategories,
        )
    }

    @Test
    fun `manual switch changes read as custom`() {
        assertEquals(
            Preset.TRUSTED,
            PermissionRules.effectivePreset(Preset.TRUSTED, true, true, true),
        )
        assertEquals(
            Preset.CUSTOM,
            PermissionRules.effectivePreset(Preset.TRUSTED, false, true, true),
        )
        // [audit-p0a] Never applied a preset: the defaults are balanced,
        // network prompt included. Network-off is custom, not balanced.
        assertEquals(
            Preset.BALANCED,
            PermissionRules.effectivePreset(null, true, false, true),
        )
        assertEquals(
            Preset.CUSTOM,
            PermissionRules.effectivePreset(null, true, false, false),
        )
    }

    @Test
    fun `categories cover build test lint and local git only`() {
        val enabled = setOf(Category.BUILD, Category.TEST, Category.LINT)
        assertTrue(PermissionRules.categoryCovers("./gradlew test", enabled))
        assertTrue(PermissionRules.categoryCovers("./gradlew assembleDebug && echo done", enabled))
        assertTrue(PermissionRules.categoryCovers("npm test", enabled))
        assertTrue(PermissionRules.categoryCovers("cargo clippy", enabled))
        assertFalse(PermissionRules.categoryCovers("git add .", enabled))
        assertTrue(PermissionRules.categoryCovers("git add .", enabled + Category.GIT_LOCAL))
        assertTrue(PermissionRules.categoryCovers("git commit -m fix", setOf(Category.GIT_LOCAL)))
    }

    @Test
    fun `categories never cover dangerous network or redirected commands`() {
        val all = Category.values().toSet()
        assertFalse(PermissionRules.categoryCovers("git push", all))
        assertFalse(PermissionRules.categoryCovers("curl https://example.com", all))
        assertFalse(PermissionRules.categoryCovers("./gradlew test > out.txt", all))
        assertFalse(PermissionRules.categoryCovers("./gradlew test && rm -rf /", all))
        assertFalse(PermissionRules.categoryCovers("npm install", all))
        assertFalse(PermissionRules.categoryCovers("./gradlew test", emptySet()))
    }

    @Test
    fun `network detection`() {
        assertTrue(PermissionRules.isNetworkCommand("curl -s https://example.com"))
        assertTrue(PermissionRules.isNetworkCommand("git push origin main"))
        assertTrue(PermissionRules.isNetworkCommand("npm install lodash"))
        assertTrue(PermissionRules.isNetworkCommand("ls && ssh host uptime"))
        assertFalse(PermissionRules.isNetworkCommand("git status"))
        assertFalse(PermissionRules.isNetworkCommand("./gradlew test"))
        assertFalse(PermissionRules.isNetworkCommand("npm test"))
    }

    private fun prompt(
        level: Level = Level.NORMAL,
        confirmRisky: Boolean = true,
        confirmChanges: Boolean = true,
        promptNetwork: Boolean = true,
        isNetwork: Boolean = false,
        hasVaultEnv: Boolean = false,
        covered: Boolean = false,
        bypass: Boolean = false,
        vaultPromptWaived: Boolean = false,
    ) = PermissionRules.needsPrompt(
        level, confirmRisky, confirmChanges, promptNetwork, isNetwork, hasVaultEnv, covered,
        bypass, vaultPromptWaived,
    )

    @Test
    fun `full access skips every shell approval but is never a default`() {
        val settings = PermissionRules.settingsFor(Preset.FULL_ACCESS)!!
        assertFalse(settings.confirmRisky)
        assertFalse(settings.confirmChanges)
        assertFalse(settings.promptNetwork)
        assertEquals(
            Preset.FULL_ACCESS,
            PermissionRules.effectivePreset(Preset.FULL_ACCESS, false, false, false),
        )
        // Only a stored FULL_ACCESS value reaches it; fresh installs and manual
        // switch changes do not.
        assertTrue(PermissionRules.effectivePreset(null, true, false, true) != Preset.FULL_ACCESS)
        assertEquals(
            Preset.CUSTOM,
            PermissionRules.effectivePreset(Preset.FULL_ACCESS, true, false, false),
        )
        // The opt-in wins even over the vault and dangerous-command guards.
        assertFalse(prompt(level = Level.DANGEROUS, hasVaultEnv = true, isNetwork = true, bypass = true))
        // Without it, those guards still hold.
        assertTrue(prompt(level = Level.DANGEROUS, hasVaultEnv = true, isNetwork = true))
    }

    @Test
    fun `vault env always prompts, even read-only and covered`() {
        assertTrue(prompt(level = Level.READ_ONLY, hasVaultEnv = true))
        assertTrue(prompt(hasVaultEnv = true, covered = true))
        assertTrue(prompt(hasVaultEnv = true, confirmRisky = false, confirmChanges = false))
    }

    @Test
    fun `vault never-ask waives the vault prompt, command judged on its own`() {
        // Never-ask + Allow-in-shell on: vault_env alone prompts nothing.
        assertFalse(
            prompt(level = Level.READ_ONLY, hasVaultEnv = true, vaultPromptWaived = true),
        )
        assertFalse(
            prompt(
                hasVaultEnv = true, confirmChanges = false, vaultPromptWaived = true,
            ),
        )
        // The command's own rules still prompt: dangerous, network,
        // confirm-changes.
        assertTrue(
            prompt(level = Level.DANGEROUS, hasVaultEnv = true, vaultPromptWaived = true),
        )
        assertTrue(
            prompt(
                hasVaultEnv = true, isNetwork = true, confirmChanges = false,
                vaultPromptWaived = true,
            ),
        )
        assertTrue(prompt(hasVaultEnv = true, vaultPromptWaived = true))
    }

    @Test
    fun `read-only never prompts and covered normal runs`() {
        assertFalse(prompt(level = Level.READ_ONLY))
        assertFalse(prompt(covered = true))
        assertTrue(prompt())
        assertFalse(prompt(confirmChanges = false))
    }

    @Test
    fun `network prompts under a preset even when changes do not`() {
        assertTrue(prompt(confirmChanges = false, isNetwork = true))
        // Legacy behaviour before any preset: no network prompt.
        assertFalse(prompt(confirmChanges = false, isNetwork = true, promptNetwork = false))
    }

    @Test
    fun `dangerous is never covered`() {
        assertTrue(prompt(level = Level.DANGEROUS, covered = true))
        assertTrue(prompt(level = Level.DANGEROUS, confirmChanges = false))
    }

    @Test
    fun `project category choice beats the preset, empty means revoked`() {
        assertEquals(
            PermissionRules.TRUSTED_DEFAULT_CATEGORIES,
            PermissionRules.effectiveCategories(null, Preset.TRUSTED),
        )
        assertEquals(
            emptySet<Category>(),
            PermissionRules.effectiveCategories(emptySet(), Preset.TRUSTED),
        )
        assertEquals(
            setOf(Category.TEST),
            PermissionRules.effectiveCategories(setOf(Category.TEST), Preset.STRICT),
        )
    }

    @Test
    fun `category choices round-trip including revocations`() {
        val map = mapOf("/root/app" to setOf(Category.TEST), "/root/other" to emptySet())
        assertEquals(map, PermissionRules.decodeCategories(PermissionRules.encodeCategories(map)))
        assertEquals(emptyMap<String, Set<Category>>(), PermissionRules.decodeCategories("junk"))
    }

    @Test
    fun `session remembers validate and revoke`() {
        val sid = "test-session-perm"
        PermissionRules.clearSessionGrants(sid)
        PermissionRules.addSessionGrant(sid, "/root/app", "./gradlew test")
        PermissionRules.addSessionGrant(sid, "/root/app", "rm -rf") // never grantable
        assertEquals(listOf("./gradlew test"), PermissionRules.sessionGrantsFor(sid, "/root/app"))
        assertTrue(
            ShellGrants.isCovered(
                "./gradlew test --tests Foo",
                PermissionRules.sessionGrantsFor(sid, "/root/app"),
            ),
        )
        PermissionRules.removeSessionGrant(
            PermissionRules.sessionKey(sid, "/root/app"), "./gradlew test",
        )
        assertTrue(PermissionRules.sessionGrantsFor(sid, "/root/app").isEmpty())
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
        // Dangerous and vault-env commands get no remember rows.
        val dangerous = ShellApproval.pendingChange(
            "git reset --hard", CommandRisk.classify("git reset --hard"), "/root/app",
            rememberPrefix = "git reset", sessionRememberPrefix = "git reset",
        )
        assertEquals(1, dangerous.items.size)
        val vault = ShellApproval.pendingChange(
            "ls", CommandRisk.classify("ls"), "/root/app",
            rememberPrefix = "ls", sessionRememberPrefix = "ls", hasVaultEnv = true,
        )
        assertEquals(1, vault.items.size)
        assertTrue(vault.items.single().newDisplay.contains("vault"))
    }
}
