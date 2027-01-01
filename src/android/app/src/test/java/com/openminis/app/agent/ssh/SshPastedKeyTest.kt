package com.openminis.app.agent.ssh

import com.openminis.app.data.gitvault.GitVaultSshKeys
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Paste-a-private-key login (01/01/2027): the profile carries only the auth
 * kind, the key itself lives in the encrypted store, and exports/imports
 * never carry key material.
 */
class SshPastedKeyTest {

    private fun pastedProfile() = SshHostProfile(
        id = "host-1", name = "box", host = "example.com", user = "deploy",
        auth = SshHostProfile.AUTH_PASTED_KEY,
    )

    @Test
    fun `a pasted key profile is valid without a vault key id`() {
        assertTrue(SshProfileRules.isValid(pastedProfile()))
        val roundTrip = SshProfileRules.decode(SshProfileRules.encode(listOf(pastedProfile())))
        assertEquals(listOf(pastedProfile()), roundTrip)
    }

    @Test
    fun `export carries the login kind and no key material`() {
        val json = SshConfigImport.exportJson(listOf(pastedProfile()))
        assertTrue(json.contains(SshHostProfile.AUTH_PASTED_KEY))
        assertFalse(json.contains("PRIVATE KEY"))
        assertFalse(json.contains("vaultKeyId\": \"host"))
    }

    @Test
    fun `importing a pasted key host keeps the shape and asks for the key`() {
        val json = SshConfigImport.exportJson(listOf(pastedProfile()))
        val parsed = SshConfigImport.parseAnyDetailed(json)
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = parsed.entries,
            vaultKeyIds = emptySet(),
            newId = { "new-1" },
            parseWarnings = parsed.warnings,
        )
        assertEquals(1, plan.saves.size)
        assertEquals(SshHostProfile.AUTH_PASTED_KEY, plan.saves[0].auth)
        assertTrue(plan.warnings.any { it.contains("paste the key", ignoreCase = true) })
    }

    @Test
    fun `identity file import points at pasting the key directly`() {
        val parsed = SshConfigImport.parseAnyDetailed(
            "Host box\n  HostName example.com\n  User deploy\n  IdentityFile ~/.ssh/id_ed25519\n",
        )
        val plan = SshConfigImport.planImport(
            existing = emptyList(),
            entries = parsed.entries,
            vaultKeyIds = emptySet(),
            newId = { "new-1" },
            parseWarnings = parsed.warnings,
        )
        assertTrue(plan.warnings.any { it.contains("paste that private key directly", ignoreCase = true) })
    }

    @Test
    fun `validation accepts a real key and refuses public or truncated text`() {
        val generated = GitVaultSshKeys.generateEd25519(SecureRandom(), "test")
        val info = GitVaultSshKeys.inspect(generated.privateKey)
        assertTrue(info.ok)
        assertEquals(generated.fingerprint, info.fingerprint)
        assertFalse(info.encrypted)

        val public = GitVaultSshKeys.inspect(generated.publicKeyLine)
        assertFalse(public.ok)
        assertTrue(public.problem.contains("PUBLIC"))

        val truncated = GitVaultSshKeys.inspect(
            generated.privateKey.substringBefore("-----END"),
        )
        assertFalse(truncated.ok)
        assertTrue(truncated.problem.contains("cut off"))
    }
}
