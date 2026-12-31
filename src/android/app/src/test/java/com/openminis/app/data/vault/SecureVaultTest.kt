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
 *  - metadata, audit and tool results carry references only, never values;
 *  - origin binding pins scheme + host + port, legacy host-only bindings
 *    keep their meaning, wildcards cover subdomains only;
 *  - exact and encoded values are scrubbed from output;
 *  - use-once entries are claimed atomically and deleted after use;
 *  - vault_env accepts references only, never a literal secret, and
 *    refuses reserved variable names;
 *  - approval modes: Never ask by default (legacy strict migrates to
 *    Strict), First use remembers a grant, Strict re-asks on every use;
 *    sub agents are blocked in every mode; shell use off refuses
 *    vault_env while origin-bound web_fetch headers keep working;
 *  - key rotation re-seals everything or nothing, and an interrupted
 *    rotation recovers from its journal.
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
        // The origin binding is kept whole: scheme + host + port pinned.
        assertEquals("https://coolify.example.com:8000", entry.host)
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
    fun originBindingPinsSchemeHostAndPort() {
        fun origin(scheme: String, host: String, port: Int) = VaultOrigin(scheme, host, port)
        // Legacy host-only: any scheme/port, host pinned (old data keeps meaning).
        assertTrue(SecureVaultStore.originAllowed("api.example.com", origin("http", "api.example.com", 8080)))
        assertFalse(SecureVaultStore.originAllowed("api.example.com", origin("https", "evil.example.com", 443)))
        // Origin binding: default port pinned when omitted.
        assertTrue(SecureVaultStore.originAllowed("https://api.example.com", origin("https", "api.example.com", 443)))
        assertFalse(SecureVaultStore.originAllowed("https://api.example.com", origin("https", "api.example.com", 8443)))
        assertFalse(SecureVaultStore.originAllowed("https://api.example.com", origin("http", "api.example.com", 80)))
        // Explicit port, and explicit http is the only plaintext form.
        assertTrue(SecureVaultStore.originAllowed("https://api.example.com:8443", origin("https", "api.example.com", 8443)))
        assertTrue(SecureVaultStore.originAllowed("http://127.0.0.1:8080", origin("http", "127.0.0.1", 8080)))
        assertFalse(SecureVaultStore.originAllowed("http://127.0.0.1:8080", origin("http", "127.0.0.1", 9090)))
        // Wildcard origin: subdomains only, scheme/port still pinned.
        assertTrue(SecureVaultStore.originAllowed("https://*.example.com", origin("https", "api.example.com", 443)))
        assertFalse(SecureVaultStore.originAllowed("https://*.example.com", origin("https", "example.com", 443)))
        assertFalse(SecureVaultStore.originAllowed("https://*.example.com", origin("http", "api.example.com", 80)))
        // Unbound goes anywhere; garbage bindings match nothing.
        assertTrue(SecureVaultStore.originAllowed("", origin("https", "anything.example", 443)))
        assertFalse(SecureVaultStore.originAllowed("ftp://api.example.com", origin("https", "api.example.com", 443)))
        // Normalization: canonical stored forms, invalid refused.
        assertEquals("https://api.example.com", SecureVaultStore.normalizeBinding("HTTPS://API.Example.com:443/x"))
        assertEquals("https://api.example.com:8443", SecureVaultStore.normalizeBinding("api.example.com:8443"))
        assertEquals("api.example.com", SecureVaultStore.normalizeBinding("api.example.com"))
        assertEquals("", SecureVaultStore.normalizeBinding("  "))
        assertNull(SecureVaultStore.normalizeBinding("ftp://api.example.com"))
        assertNull(SecureVaultStore.normalizeBinding("https://user@api.example.com"))
        assertNull(SecureVaultStore.normalizeBinding("https://api.example.com:99999"))
        assertNull(SecureVaultStore.normalizeBinding("not a host"))
    }

    @Test
    fun scrubRemovesExactValuesAtAnyLength() {
        val out = VaultScrubber.scrub(
            "key=$secretValue and again $secretValue, short=1234 goes too",
            listOf(secretValue, "1234"),
        )
        assertFalse(out.contains(secretValue))
        assertFalse(out.contains("1234"))
        assertEquals(3, out.split(VaultScrubber.MASK).size - 1)
    }

    @Test
    fun scrubRemovesEncodedVariants() {
        // Fake value with characters every encoding transforms.
        val value = "fake secret+/=\"x"
        val bytes = value.toByteArray(Charsets.UTF_8)
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val b64Url = java.util.Base64.getUrlEncoder().encodeToString(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val forms = listOf(
            value,
            b64,
            b64.trimEnd('='),
            b64Url,
            b64Url.trimEnd('='),
            b64.chunked(8).joinToString("\n"), // wrapped at an arbitrary width
            hex,
            hex.uppercase(),
            hex.chunked(4).joinToString(" "), // grouped hex
            "fake%20secret%2B%2F%3D%22x", // URL-encoded
            "fake+secret%2B%2F%3D%22x", // form-encoded
            "fake%20secret%2b%2f%3d%22x", // lowercase percent hex
            "fake secret+/=\\\"x", // JSON-escaped quote
        )
        for (form in forms) {
            val out = VaultScrubber.scrub("leak: $form end", listOf(value))
            assertFalse("form not scrubbed: $form", out.contains(form))
            assertTrue(out.contains(VaultScrubber.MASK))
        }
        // Unrelated output is untouched.
        assertEquals("nothing here", VaultScrubber.scrub("nothing here", listOf(value)))
    }

    @Test
    fun sessionSecretsScrubRegisteredValues() {
        VaultSessionSecrets.clearForTest()
        try {
            VaultSessionSecrets.register(VaultSecret(username = "deploy-user-1", secret = secretValue))
            val combo = "deploy-user-1:$secretValue"
            val basic = java.util.Base64.getEncoder()
                .encodeToString(combo.toByteArray(Charsets.UTF_8))
            val out = VaultSessionSecrets.scrub("u=deploy-user-1 k=$secretValue basic=$basic")
            assertFalse(out.contains(secretValue))
            assertFalse(out.contains("deploy-user-1"))
            assertFalse(out.contains(basic))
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

        // Reserved names may not be taken over by a vault value, however
        // the agent spells them; credential names stay allowed.
        for (reserved in listOf("PATH", "path", "LD_PRELOAD", "JAVA_TOOL_OPTIONS", "MINIS_HOME")) {
            val (_, reservedError) = VaultTools.parseVaultEnv(
                JSONObject().put("vault_env", JSONObject().put(reserved, "vault:abc")),
            )
            assertTrue(reserved, reservedError!!.contains("is reserved"))
        }
        assertNull(VaultTools.envNameRefusal("API_KEY"))
        assertNull(VaultTools.envNameRefusal("GH_TOKEN"))
        // A login entry sets <NAME>_USERNAME itself.
        val (_, collisionError) = VaultTools.parseVaultEnv(
            JSONObject().put(
                "vault_env",
                JSONObject().put("API_KEY", "vault:abc").put("API_KEY_USERNAME", "vault:def"),
            ),
        )
        assertTrue(collisionError!!.contains("sets API_KEY_USERNAME itself"))
    }

    @Test
    fun headerReferenceDetection() {
        assertTrue(VaultTools.headersUseVault(mapOf("Authorization" to "Bearer vault:abc-123")))
        assertTrue(VaultTools.headersUseVault(mapOf("X-Api-Key" to "vault:abc-123")))
        assertFalse(VaultTools.headersUseVault(mapOf("Accept" to "application/json")))
    }

    @Test
    fun policyDefaultsToNeverAskAndPersists() {
        val metadata = FakePrefs()
        val vault = store(metadata)
        // New default: existing entries are used without asking.
        assertEquals(VaultApprovalMode.NEVER, vault.approvalMode)
        assertFalse(vault.strictMode)
        assertTrue(vault.shellAllowed)

        vault.approvalMode = VaultApprovalMode.FIRST_USE
        vault.shellAllowed = false
        // A fresh store over the same prefs (next process) reads them back.
        val reopened = store(metadata)
        assertEquals(VaultApprovalMode.FIRST_USE, reopened.approvalMode)
        assertFalse(reopened.shellAllowed)
    }

    @Test
    fun legacyStrictToggleMigratesToStrictMode() {
        val metadata = FakePrefs()
        metadata.map[SecureVaultStore.KEY_STRICT_MODE] = true
        assertEquals(VaultApprovalMode.STRICT, store(metadata).approvalMode)
        // Legacy off/absent becomes Never ask, not the old first-use default.
        val off = FakePrefs()
        off.map[SecureVaultStore.KEY_STRICT_MODE] = false
        assertEquals(VaultApprovalMode.NEVER, store(off).approvalMode)
    }

    @Test
    fun approvalModeRuleMatrix() {
        // Never ask: no dialog, grant or not.
        assertFalse(VaultRequestCenter.needsApproval(true, VaultApprovalMode.NEVER))
        assertFalse(VaultRequestCenter.needsApproval(false, VaultApprovalMode.NEVER))
        // First use: until granted.
        assertFalse(VaultRequestCenter.needsApproval(true, VaultApprovalMode.FIRST_USE))
        assertTrue(VaultRequestCenter.needsApproval(false, VaultApprovalMode.FIRST_USE))
        // Strict: a remembered grant never waives the dialog.
        assertTrue(VaultRequestCenter.needsApproval(true, VaultApprovalMode.STRICT))
        assertTrue(VaultRequestCenter.needsApproval(false, VaultApprovalMode.STRICT))
    }

    @Test
    fun shellUseRefusedWhenShellTurnedOff(): Unit = runBlocking {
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
    fun shellUseInjectsWhenAllowedAndGranted(): Unit = runBlocking {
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
    fun neverAskUsesExistingEntryAndSubAgentStaysBlocked(): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Api", VaultKind.API_KEY, "https://api.example.com",
                VaultSecret(secret = secretValue),
            )
            val headers = mapOf("Authorization" to "Bearer ${entry.ref}")
            val target = VaultOrigin("https", "api.example.com", 443)
            // Default Never ask, no grant anywhere: the existing entry is
            // used at once, fetch and shell alike.
            assertEquals(VaultApprovalMode.NEVER, vault.approvalMode)
            val (resolved, _, fetchError) = VaultTools.resolveFetchHeaders(
                vault, "s-never", headers, target, isSubAgent = false,
            )
            assertNull(fetchError)
            assertEquals("Bearer $secretValue", resolved!!["Authorization"])
            val (injection, shellError) = VaultTools.resolveShellEnv(
                vault, "s-never", mapOf("API_KEY" to entry.ref),
                commandCaption = "deploy", isSubAgent = false,
            )
            assertNull(shellError)
            assertEquals(secretValue, injection!!.env["API_KEY"])

            // The sub-agent block is not an approval prompt: it holds in
            // Never ask too, fetch and shell alike.
            val (subResolved, _, subFetchError) = VaultTools.resolveFetchHeaders(
                vault, "s-never", headers, target, isSubAgent = true,
            )
            assertNull(subResolved)
            assertTrue(subFetchError!!.contains("sub agent cannot use the secure vault"))
            val (subInjection, subShellError) = VaultTools.resolveShellEnv(
                vault, "s-never", mapOf("API_KEY" to entry.ref),
                commandCaption = "deploy", isSubAgent = true,
            )
            assertNull(subInjection)
            assertTrue(subShellError!!.contains("sub agent cannot use the secure vault"))

            // Origin binding is not an approval prompt either: the same
            // entry over http, or on another port, is refused unasked.
            val (_, _, downgradeError) = VaultTools.resolveFetchHeaders(
                vault, "s-never", headers,
                VaultOrigin("http", "api.example.com", 80), isSubAgent = false,
            )
            assertTrue(downgradeError!!.contains("is bound to"))
            val (_, _, portError) = VaultTools.resolveFetchHeaders(
                vault, "s-never", headers,
                VaultOrigin("https", "api.example.com", 8443), isSubAgent = false,
            )
            assertTrue(portError!!.contains("is bound to"))
        } finally {
            VaultRequestCenter.clearGrantsForTest()
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun firstUseGrantWaivesAndStrictReasks(): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Api", VaultKind.API_KEY, "api.example.com",
                VaultSecret(secret = secretValue),
            )
            val headers = mapOf("Authorization" to "Bearer ${entry.ref}")
            val target = VaultOrigin("https", "api.example.com", 443)
            // Approved earlier in this conversation, for both scopes.
            VaultRequestCenter.grant(
                "s-modes", entry.id,
                "web_fetch header Authorization to https://api.example.com",
            )
            VaultRequestCenter.grant("s-modes", entry.id, "shell env \$API_KEY")

            // First use: the remembered grants waive approval.
            vault.approvalMode = VaultApprovalMode.FIRST_USE
            val (resolved, _, fetchError) = VaultTools.resolveFetchHeaders(
                vault, "s-modes", headers, target, isSubAgent = false,
            )
            assertNull(fetchError)
            assertEquals("Bearer $secretValue", resolved!!["Authorization"])

            // Strict: the same grants waive nothing. A sub agent stands
            // in for "the dialog would have to show" — it is blocked
            // before approval in every mode, and the mode rule itself is
            // pinned by approvalModeRuleMatrix.
            vault.approvalMode = VaultApprovalMode.STRICT
            assertTrue(
                VaultRequestCenter.needsApproval(
                    granted = true, mode = vault.approvalMode,
                ),
            )
            val (strictResolved, _, strictFetchError) = VaultTools.resolveFetchHeaders(
                vault, "s-modes", headers, target, isSubAgent = true,
            )
            assertNull(strictResolved)
            assertTrue(strictFetchError!!.contains("sub agent"))
        } finally {
            VaultRequestCenter.clearGrantsForTest()
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun fetchHeadersStillWorkWhenShellTurnedOff(): Unit = runBlocking {
        VaultRequestCenter.clearGrantsForTest()
        try {
            val vault = store()
            val entry = vault.put(
                "Api", VaultKind.API_KEY, "api.example.com",
                VaultSecret(secret = secretValue),
            )
            // The point of the toggle: shell off, origin-bound fetch untouched.
            vault.shellAllowed = false

            val (resolved, used, error) = VaultTools.resolveFetchHeaders(
                vault, "s-fetch-only",
                mapOf("Authorization" to "Bearer ${entry.ref}"),
                VaultOrigin("https", "api.example.com", 443), isSubAgent = false,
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
    fun useOnceClaimRefusesParallelSecondUse(): Unit = runBlocking {
        VaultSessionSecrets.clearForTest()
        try {
            val vault = store()
            val once = vault.put(
                "Once", VaultKind.TOKEN, "",
                VaultSecret(secret = secretValue), useOnce = true,
            )
            // First resolution claims; a parallel second one is refused
            // instead of dispatching the same credential twice.
            val (first, firstError) = VaultTools.resolveShellEnv(
                vault, "s-once", mapOf("TOKEN" to once.ref),
                commandCaption = "deploy", isSubAgent = false,
            )
            assertNull(firstError)
            assertEquals(secretValue, first!!.env["TOKEN"])
            val (second, secondError) = VaultTools.resolveShellEnv(
                vault, "s-once", mapOf("TOKEN" to once.ref),
                commandCaption = "deploy again", isSubAgent = false,
            )
            assertNull(second)
            assertTrue(secondError!!.contains("use-once"))
            // The same entry bound to two names in ONE command is one use.
            val twice = vault.put(
                "Twice", VaultKind.TOKEN, "",
                VaultSecret(secret = secretValue), useOnce = true,
            )
            val (both, bothError) = VaultTools.resolveShellEnv(
                vault, "s-once", mapOf("A_TOKEN" to twice.ref, "B_TOKEN" to twice.ref),
                commandCaption = "deploy", isSubAgent = false,
            )
            assertNull(bothError)
            assertEquals(secretValue, both!!.env["A_TOKEN"])
            assertEquals(secretValue, both.env["B_TOKEN"])
            // Consuming after dispatch deletes it; the claim alone did not.
            assertTrue(vault.entry(once.id) != null)
            VaultRequestCenter.consumeIfUseOnce(vault, once)
            assertNull(vault.entry(once.id))
        } finally {
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun auditLedgerRecordsUseAndDenialWithoutValues(): Unit = runBlocking {
        VaultSessionSecrets.clearForTest()
        try {
            val metadata = FakePrefs()
            val vault = store(metadata)
            val entry = vault.put(
                "Api", VaultKind.API_KEY, "https://api.example.com",
                VaultSecret(secret = secretValue),
            )
            VaultTools.resolveFetchHeaders(
                vault, "s-audit",
                mapOf("Authorization" to "Bearer ${entry.ref}"),
                VaultOrigin("https", "api.example.com", 443), isSubAgent = false,
            )
            VaultTools.resolveFetchHeaders(
                vault, "s-audit",
                mapOf("Authorization" to "Bearer ${entry.ref}"),
                VaultOrigin("https", "evil.example.com", 443), isSubAgent = false,
            )
            val events = vault.auditEvents()
            val use = events.first { it.event == "use" }
            assertEquals("Api", use.entryName)
            assertEquals(entry.ref, use.entryRef)
            assertEquals("fetch", use.scope)
            assertEquals("allowed", use.result)
            assertEquals("never", use.approvalMode)
            assertEquals("https://api.example.com", use.target)
            assertTrue(events.any { it.event == "use_denied" && it.result == "denied" })
            assertTrue(events.any { it.event == "created" })
            // No value anywhere in the ledger or the metadata prefs.
            assertFalse(metadata.map.values.joinToString().contains(secretValue))
        } finally {
            VaultSessionSecrets.clearForTest()
        }
    }

    @Test
    fun renameKeepsReferenceAndDuplicateNameIsRefused() {
        val vault = store()
        val first = vault.put("Old name", VaultKind.API_KEY, "", VaultSecret(secret = secretValue))
        vault.put("Taken", VaultKind.API_KEY, "", VaultSecret(secret = secretValue + "2"))
        // Rename in place: same id/reference, secret kept when not replaced.
        val renamed = vault.update(
            first.id, "New name", VaultKind.TOKEN, "https://api.example.com",
            secret = null, useOnce = false,
        )
        assertEquals(first.id, renamed!!.id)
        assertEquals("New name", vault.entry(first.ref)?.name)
        assertEquals(secretValue, vault.secret(renamed)?.secret)
        // Renaming onto another entry's name refuses instead of overwriting it.
        assertNull(
            vault.update(first.id, "taken", VaultKind.TOKEN, "", secret = null, useOnce = false),
        )
        assertEquals(secretValue + "2", vault.secret(vault.entry("Taken")!!)?.secret)
        assertEquals(2, vault.entries().size)
    }

    @Test
    fun rotateResealsEverythingAndDeletesOldKey() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val keys = HashMap<String, SecretKey>()
        val deleted = ArrayList<String>()
        val vault = SecureVaultStore(
            metadata, secrets,
            keyProvider = { keys.getOrPut(VaultCrypto.KEY_ALIAS) { aesKey() } },
            clock = { 5_000L },
            keyForAlias = { alias -> keys.getOrPut(alias) { aesKey() } },
            deleteKeyAlias = { alias -> deleted += alias; keys.remove(alias) },
        )
        val a = vault.put("A", VaultKind.API_KEY, "", VaultSecret(secret = secretValue))
        val b = vault.put("B", VaultKind.TOKEN, "", VaultSecret(secret = secretValue + "b"))
        val sealedBefore = secrets.map[a.id] as String

        val result = vault.rotateKey()
        assertNull(result.error)
        assertEquals(2, result.rotated)
        assertEquals(listOf(VaultCrypto.KEY_ALIAS), deleted)
        assertTrue(sealedBefore != secrets.map[a.id])
        assertEquals(secretValue, vault.secret(a)?.secret)
        assertEquals(secretValue + "b", vault.secret(b)?.secret)
        assertTrue(vault.auditEvents().any { it.event == "rotate" && it.result == "ok" })
        // A fresh store over the same prefs opens under the rotated alias.
        val reopened = SecureVaultStore(
            metadata, secrets,
            keyProvider = { aesKey() },
            keyForAlias = { alias -> keys.getOrPut(alias) { aesKey() } },
        )
        assertEquals(secretValue, reopened.secret(a)?.secret)
    }

    @Test
    fun rotateAbortsUnchangedWhenAnEntryCannotOpen() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val keys = HashMap<String, SecretKey>()
        val vault = SecureVaultStore(
            metadata, secrets,
            keyProvider = { keys.getOrPut(VaultCrypto.KEY_ALIAS) { aesKey() } },
            clock = { 6_000L },
            keyForAlias = { alias -> keys.getOrPut(alias) { aesKey() } },
            deleteKeyAlias = { alias -> keys.remove(alias) },
        )
        val good = vault.put("Good", VaultKind.API_KEY, "", VaultSecret(secret = secretValue))
        val bad = vault.put("Bad", VaultKind.API_KEY, "", VaultSecret(secret = secretValue))
        // Simulate a lost key for one entry: sealed under a foreign key.
        secrets.map[bad.id] = VaultCrypto.seal(aesKey(), "foreign")
        val sealedGood = secrets.map[good.id]

        val result = vault.rotateKey()
        assertTrue(result.error!!.contains("nothing was rotated"))
        assertEquals(sealedGood, secrets.map[good.id])
        assertEquals(secretValue, vault.secret(good)?.secret)
        assertNull(metadata.map[SecureVaultStore.KEY_ROTATE_JOURNAL])
    }

    @Test
    fun interruptedRotateRecoversFromJournal() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val keys = HashMap<String, SecretKey>()
        fun rotatingStore() = SecureVaultStore(
            metadata, secrets,
            keyProvider = { keys.getOrPut(VaultCrypto.KEY_ALIAS) { aesKey() } },
            clock = { 7_000L },
            keyForAlias = { alias -> keys.getOrPut(alias) { aesKey() } },
            deleteKeyAlias = { alias -> keys.remove(alias) },
        )
        val vault = rotatingStore()
        val a = vault.put("A", VaultKind.API_KEY, "", VaultSecret(secret = secretValue))
        val b = vault.put("B", VaultKind.TOKEN, "", VaultSecret(secret = secretValue + "b"))
        // Crash mid-rotate: journal committed, A re-sealed under the new
        // key, B still under the old, alias pointer not yet moved.
        val newAlias = VaultCrypto.KEY_ALIAS + "_test"
        val newKey = keys.getOrPut(newAlias) { aesKey() }
        secrets.map[a.id] = VaultCrypto.seal(
            newKey,
            kotlinx.serialization.json.Json.encodeToString(
                VaultSecret.serializer(), VaultSecret(secret = secretValue),
            ),
        )
        metadata.map[SecureVaultStore.KEY_ROTATE_JOURNAL] =
            VaultCrypto.KEY_ALIAS + "\n" + newAlias

        val recovered = rotatingStore()
        // Readable even before recovery, via the journal aliases.
        assertEquals(secretValue, recovered.secret(a)?.secret)
        assertEquals(secretValue + "b", recovered.secret(b)?.secret)
        assertTrue(recovered.recoverRotate())
        assertNull(metadata.map[SecureVaultStore.KEY_ROTATE_JOURNAL])
        assertEquals(newAlias, metadata.map[SecureVaultStore.KEY_KEY_ALIAS])
        assertEquals(secretValue, recovered.secret(a)?.secret)
        assertEquals(secretValue + "b", recovered.secret(b)?.secret)
    }

    @Test
    fun definitionsExposeNoValueParameter() {
        // The request schema must have nowhere for a model to put a secret.
        val params = VaultTools.requestDefinition().parameters.keys
        assertFalse(params.any { it.contains("secret") || it.contains("password") || it.contains("value") })
        assertEquals(setOf("tool_title", "purpose", "name", "kind", "host"), params)
    }
}
