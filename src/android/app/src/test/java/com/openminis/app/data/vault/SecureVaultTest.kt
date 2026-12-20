package com.openminis.app.data.vault

import android.content.SharedPreferences
import com.openminis.app.agent.vault.VaultRequestCenter
import com.openminis.app.tools.VaultTools
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * [T-secure-vault] The vault's guarantees, pinned:
 *  - a secret is sealed at rest (the stored text is not the value, and a
 *    different key cannot open it);
 *  - metadata and tool results carry references only, never values;
 *  - host binding refuses other hosts, wildcards cover subdomains only;
 *  - exact values are scrubbed from output;
 *  - use-once entries are deleted after use;
 *  - vault_env accepts references only, never a literal secret;
 *  - the Settings toggles: strict mode re-asks on every use (a remembered
 *    grant does not waive it), and shell use off refuses vault_env while
 *    host-bound web_fetch headers keep working.
 */
class SecureVaultTest {

    private class FakePrefs : SharedPreferences {
        val map = LinkedHashMap<String, Any?>()

        inner class Editor : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removals += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }

        override fun getAll(): MutableMap<String, *> = map
        override fun getString(key: String, defValue: String?) = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int) = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long) = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float) = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = map[key] as? Boolean ?: defValue
        override fun contains(key: String) = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private fun aesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun store(
        metadata: FakePrefs = FakePrefs(),
        secrets: FakePrefs = FakePrefs(),
        key: SecretKey = aesKey(),
    ) = SecureVaultStore(metadata, secrets, keyProvider = { key }, clock = { 1_000L })

    // Built at run time so no credential-shaped literal sits in the repo.
    private val secretValue = "vault-test-" + "x7Q".repeat(8)

    @Test
    fun cryptoRoundtripAndWrongKeyFails() {
        val key = aesKey()
        val sealed = VaultCrypto.seal(key, secretValue)
        assertNotEquals(secretValue, sealed)
        assertFalse(sealed.contains(secretValue))
        assertEquals(secretValue, VaultCrypto.open(key, sealed))
        assertNull(VaultCrypto.open(aesKey(), sealed))
        // A fresh IV per seal: same plaintext seals differently.
        assertNotEquals(sealed, VaultCrypto.seal(key, secretValue))
    }

    @Test
    fun storeSealsSecretAndMetadataCarriesNoValue() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val vault = store(metadata, secrets)
        val entry = vault.put(
            "Coolify API key", VaultKind.API_KEY, "https://coolify.example.com:8000/x",
            VaultSecret(secret = secretValue),
        )
        assertEquals("coolify.example.com", entry.host)
        assertFalse(metadata.map.values.joinToString().contains(secretValue))
        assertFalse(secrets.map.values.joinToString().contains(secretValue))
        assertEquals(secretValue, vault.secret(entry)?.secret)
        // Resolution by ref, id and name all land on the same entry.
        assertEquals(entry.id, vault.entry(entry.ref)?.id)
        assertEquals(entry.id, vault.entry("coolify api KEY")?.id)
    }

    @Test
    fun putBySameNameReplacesKeepingReference() {
        val vault = store()
        val first = vault.put("Key", VaultKind.TOKEN, "", VaultSecret(secret = secretValue))
        val second = vault.put("key", VaultKind.TOKEN, "", VaultSecret(secret = secretValue + "2"))
        assertEquals(first.id, second.id)
        assertEquals(1, vault.entries().size)
        assertEquals(secretValue + "2", vault.secret(second)?.secret)
    }

    @Test
    fun hostBindingExactWildcardAndUnbound() {
        assertTrue(SecureVaultStore.hostAllowed("", "anything.example"))
        assertTrue(SecureVaultStore.hostAllowed("api.example.com", "API.example.com"))
        assertFalse(SecureVaultStore.hostAllowed("api.example.com", "evil.example.com"))
        assertTrue(SecureVaultStore.hostAllowed("*.example.com", "api.example.com"))
        assertFalse(SecureVaultStore.hostAllowed("*.example.com", "example.com"))
        assertFalse(SecureVaultStore.hostAllowed("*.example.com", "api.other.com"))
        assertEquals("api.example.com", SecureVaultStore.normalizeHost("https://user@api.example.com:8443/p?q=1"))
    }

    @Test
    fun scrubRemovesExactValuesOnly() {
        val out = VaultScrubber.scrub(
            "key=$secretValue and again $secretValue, short=1234 stays",
            listOf(secretValue, "1234"),
        )
        assertFalse(out.contains(secretValue))
        assertTrue(out.contains("1234"))
        assertEquals(2, out.split(VaultScrubber.MASK).size - 1)
    }

    @Test
    fun sessionSecretsScrubRegisteredValues() {
        VaultSessionSecrets.clearForTest()
        try {
            VaultSessionSecrets.register(VaultSecret(username = "deploy-user-1", secret = secretValue))
            val out = VaultSessionSecrets.scrub("u=deploy-user-1 k=$secretValue")
            assertFalse(out.contains(secretValue))
            assertFalse(out.contains("deploy-user-1"))
        } finally {
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun useOnceEntryDeletedAfterConsume() {
        val vault = store()
        val once = vault.put("Once", VaultKind.PASSWORD, "", VaultSecret(secret = secretValue), useOnce = true)
        val kept = vault.put("Kept", VaultKind.PASSWORD, "", VaultSecret(secret = secretValue))
        VaultRequestCenter.consumeIfUseOnce(vault, once)
        VaultRequestCenter.consumeIfUseOnce(vault, kept)
        assertNull(vault.entry(once.id))
        assertEquals(kept.id, vault.entry(kept.id)?.id)
    }

    @Test
    fun toolResultJsonContainsNoValue() {
        val vault = store()
        val entry = vault.put("Coolify", VaultKind.API_KEY, "coolify.example.com", VaultSecret(secret = secretValue))
        val json = VaultTools.entryJson(entry, "saved")
        assertFalse(json.contains(secretValue))
        assertTrue(json.contains(entry.ref))
        assertTrue(json.contains("Coolify"))
    }

    @Test
    fun vaultEnvAcceptsReferencesOnly() {
        val (ok, okError) = VaultTools.parseVaultEnv(
            JSONObject("""{"vault_env":{"API_KEY":"vault:abc-123"}}"""),
        )
        assertNull(okError)
        assertEquals(mapOf("API_KEY" to "vault:abc-123"), ok)

        val (stringForm, stringError) = VaultTools.parseVaultEnv(
            JSONObject().put("vault_env", """{"API_KEY":"vault:abc-123"}"""),
        )
        assertNull(stringError)
        assertEquals(ok, stringForm)

        // A literal secret is refused, with the reference form named.
        val (_, literalError) = VaultTools.parseVaultEnv(
            JSONObject().put("vault_env", JSONObject().put("API_KEY", secretValue)),
        )
        assertTrue(literalError!!.contains("never a literal secret"))

        val (_, nameError) = VaultTools.parseVaultEnv(
            JSONObject().put("vault_env", JSONObject().put("1BAD-NAME", "vault:abc")),
        )
        assertTrue(nameError!!.contains("not a valid environment variable name"))

        val (empty, emptyError) = VaultTools.parseVaultEnv(JSONObject())
        assertNull(emptyError)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun headerReferenceDetection() {
        assertTrue(VaultTools.headersUseVault(mapOf("Authorization" to "Bearer vault:abc-123")))
        assertTrue(VaultTools.headersUseVault(mapOf("X-Api-Key" to "vault:abc-123")))
        assertFalse(VaultTools.headersUseVault(mapOf("Accept" to "application/json")))
    }

    @Test
    fun policyDefaultsPreserveShippedBehaviourAndPersist() {
        val metadata = FakePrefs()
        val vault = store(metadata)
        // Shipped behaviour: approval once per conversation, shell allowed.
        assertFalse(vault.strictMode)
        assertTrue(vault.shellAllowed)

        vault.strictMode = true
        vault.shellAllowed = false
        // A fresh store over the same prefs (next process) reads them back.
        val reopened = store(metadata)
        assertTrue(reopened.strictMode)
        assertFalse(reopened.shellAllowed)
    }

    @Test
    fun strictModeOverridesRememberedGrant() {
        assertFalse(VaultRequestCenter.needsApproval(granted = true, strict = false))
        assertTrue(VaultRequestCenter.needsApproval(granted = false, strict = false))
        // The toggle's whole point: an approval already given in this
        // conversation does not waive the dialog once strict is on.
        assertTrue(VaultRequestCenter.needsApproval(granted = true, strict = true))
        assertTrue(VaultRequestCenter.needsApproval(granted = false, strict = true))
    }

    @Test
    fun shellUseRefusedWhenShellTurnedOff((): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Coolify", VaultKind.API_KEY, "coolify.example.com",
                VaultSecret(secret = secretValue),
            )
            // Even a remembered grant does not resurrect shell use.
            VaultRequestCenter.grant("s-shell-off", entry.id, "shell env \$API_KEY")
            vault.shellAllowed = false

            val (injection, error) = VaultTools.resolveShellEnv(
                vault, "s-shell-off", mapOf("API_KEY" to entry.ref),
                commandCaption = "deploy", isSubAgent = false,
            )
            assertNull(injection)
            assertTrue(error!!.contains("turned off in Settings > Secure vault"))
            assertTrue(error.contains("web_fetch"))

            // A command with no vault_env is unaffected by the toggle.
            val (empty, emptyError) = VaultTools.resolveShellEnv(
                vault, "s-shell-off", emptyMap(),
                commandCaption = "ls", isSubAgent = false,
            )
            assertNull(emptyError)
            assertTrue(empty!!.env.isEmpty())
        } finally {
            VaultRequestCenter.clearGrantsForTest()
        }
    }

    @Test
    fun shellUseInjectsWhenAllowedAndGranted((): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Coolify", VaultKind.API_KEY, "coolify.example.com",
                VaultSecret(secret = secretValue),
            )
            VaultRequestCenter.grant("s-shell-on", entry.id, "shell env \$API_KEY")

            val (injection, error) = VaultTools.resolveShellEnv(
                vault, "s-shell-on", mapOf("API_KEY" to entry.ref),
                commandCaption = "deploy", isSubAgent = false,
            )
            assertNull(error)
            assertEquals(secretValue, injection!!.env["API_KEY"])
        } finally {
            VaultRequestCenter.clearGrantsForTest()
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun strictModeReasksOnEveryUseDespiteGrant((): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Api", VaultKind.API_KEY, "api.example.com",
                VaultSecret(secret = secretValue),
            )
            val headers = mapOf("Authorization" to "Bearer ${entry.ref}")
            // Approved earlier in this conversation, for both scopes. A sub
            // agent stands in for "the dialog would have to show": it cannot
            // ask, so needing approval is observable without UI.
            VaultRequestCenter.grant(
                "s-strict", entry.id, "web_fetch header Authorization to api.example.com",
            )
            VaultRequestCenter.grant("s-strict", entry.id, "shell env \$API_KEY")

            // Strict off: the remembered grants waive approval, as shipped.
            val (resolved, _, fetchError) = VaultTools.resolveFetchHeaders(
                vault, "s-strict", headers, "api.example.com", isSubAgent = true,
            )
            assertNull(fetchError)
            assertEquals("Bearer $secretValue", resolved!!["Authorization"])

            // Strict on: the same grants no longer waive anything — fetch
            // and shell both need a fresh approval.
            vault.strictMode = true
            val (strictResolved, _, strictFetchError) = VaultTools.resolveFetchHeaders(
                vault, "s-strict", headers, "api.example.com", isSubAgent = true,
            )
            assertNull(strictResolved)
            assertTrue(strictFetchError!!.contains("needs the user's approval"))

            val (strictInjection, strictShellError) = VaultTools.resolveShellEnv(
                vault, "s-strict", mapOf("API_KEY" to entry.ref),
                commandCaption = "deploy", isSubAgent = true,
            )
            assertNull(strictInjection)
            assertTrue(strictShellError!!.contains("needs the user's approval"))
        } finally {
            VaultRequestCenter.clearGrantsForTest()
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun fetchHeadersStillWorkWhenShellTurnedOff((): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Api", VaultKind.API_KEY, "api.example.com",
                VaultSecret(secret = secretValue),
            )
            VaultRequestCenter.grant(
                "s-fetch-only", entry.id, "web_fetch header Authorization to api.example.com",
            )
            // The point of the toggle: shell off, host-bound fetch untouched.
            vault.shellAllowed = false

            val (resolved, used, error) = VaultTools.resolveFetchHeaders(
                vault, "s-fetch-only",
                mapOf("Authorization" to "Bearer ${entry.ref}"),
                "api.example.com", isSubAgent = false,
            )
            assertNull(error)
            assertEquals("Bearer $secretValue", resolved!!["Authorization"])
            assertEquals(listOf(entry.id), used.map { it.id })
        } finally {
            VaultRequestCenter.clearGrantsForTest()
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun definitionsExposeNoValueParameter() {
        // The request schema must have nowhere for a model to put a secret.
        val params = VaultTools.requestDefinition().parameters.keys
        assertFalse(params.any { it.contains("secret") || it.contains("password") || it.contains("value") })
        assertEquals(setOf("tool_title", "purpose", "name", "kind", "host"), params)
    }
}
