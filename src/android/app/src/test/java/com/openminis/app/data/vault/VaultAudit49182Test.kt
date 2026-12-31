package com.openminis.app.data.vault

import android.content.SharedPreferences
import com.openminis.app.tools.FetchUrlGuard
import com.openminis.app.tools.VaultTools
import com.openminis.app.tools.WebFetchTool
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Audit 49182, Vault/web half, pinned:
 *  - C1 rotate/recover fail closed on corrupt metadata (old key kept);
 *  - T1 orphan sweep quarantines instead of deleting when metadata is
 *    empty or orphans dominate, and never sweeps ESP keyset keys;
 *  - T2 scrub prefilter keeps coverage (wrapped/mixed-case/split
 *    forms) while ordinary lines pass untouched;
 *  - T3 login username/email is not masked, password and combo are;
 *  - T4 one deadline for the whole redirect chain;
 *  - T5 audit flood coalesces and cannot evict real history;
 *  - lows: Host/Referer/Origin + odd credential headers stripped
 *    cross-origin, 307/308 body not resent cross-origin, query-only
 *    and fragment-only Location, ref trailing period, Basic colon /
 *    non-ASCII refused clearly, base58 registration cap.
 */
class VaultAudit49182Test {

    private class FakePrefs : SharedPreferences {
        val map = LinkedHashMap<String, Any?>()

        inner class Editor : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) =
                apply { pending[key] = values }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removals += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }

        override fun getAll(): MutableMap<String, *> = map
        override fun getString(key: String, defValue: String?) = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String, defValue: Int) = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long) = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float) = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = map[key] as? Boolean ?: defValue
        override fun contains(key: String) = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            l: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}
    }

    private fun aesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private inner class RotatingStore(
        val metadata: FakePrefs = FakePrefs(),
        val secrets: FakePrefs = FakePrefs(),
        val keys: HashMap<String, SecretKey> = HashMap(),
        val deleted: ArrayList<String> = ArrayList(),
    ) {
        val store = SecureVaultStore(
            metadata, secrets,
            keyProvider = { keys.getOrPut(VaultCrypto.KEY_ALIAS) { aesKey() } },
            clock = { 9_000L },
            keyForAlias = { alias -> keys.getOrPut(alias) { aesKey() } },
            deleteKeyAlias = { alias -> deleted += alias; keys.remove(alias) },
        )
    }

    private fun plainStore(
        metadata: FakePrefs = FakePrefs(),
        secrets: FakePrefs = FakePrefs(),
    ): SecureVaultStore {
        val key = aesKey()
        return SecureVaultStore(metadata, secrets, keyProvider = { key }, clock = { 9_000L })
    }

    private val secretValue = "audit49182-" + "k7Q".repeat(8)

    // ── C1: rotate / recover fail closed on corrupt metadata ───────────────

    @Test
    fun rotateOnCorruptMetadataKeepsOldKeyAndSecrets() {
        val rig = RotatingStore()
        val entry = rig.store.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        val sealedBefore = rig.secrets.map[entry.id]
        rig.metadata.map[SecureVaultStore.KEY_ENTRIES] = "{corrupt"
        assertTrue(rig.store.metadataCorrupt())

        val result = rig.store.rotateKey()
        assertEquals(0, result.rotated)
        assertTrue(result.error!!.contains("corrupted"))
        // Nothing committed, nothing deleted: key, alias, journal, blob.
        assertTrue(rig.deleted.isEmpty())
        assertNull(rig.metadata.map[SecureVaultStore.KEY_KEY_ALIAS])
        assertNull(rig.metadata.map[SecureVaultStore.KEY_ROTATE_JOURNAL])
        assertEquals(sealedBefore, rig.secrets.map[entry.id])
        assertEquals("{corrupt", rig.metadata.map[SecureVaultStore.KEY_ENTRIES])
        // The corrupt blob was quarantined for repair.
        assertTrue(
            rig.metadata.map.keys.any {
                it.startsWith(SecureVaultStore.KEY_ENTRIES_QUARANTINE_PREFIX)
            },
        )
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun recoverRotateOnCorruptMetadataKeepsJournalAndBothKeys() {
        val rig = RotatingStore()
        val entry = rig.store.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        val sealedBefore = rig.secrets.map[entry.id]
        val newAlias = VaultCrypto.KEY_ALIAS + "_pending"
        rig.keys[newAlias] = aesKey()
        rig.metadata.map[SecureVaultStore.KEY_ROTATE_JOURNAL] =
            VaultCrypto.KEY_ALIAS + "\n" + newAlias
        rig.metadata.map[SecureVaultStore.KEY_ENTRIES] = "{corrupt"

        assertFalse(rig.store.recoverRotate())
        assertTrue(rig.deleted.isEmpty())
        assertEquals(
            VaultCrypto.KEY_ALIAS + "\n" + newAlias,
            rig.metadata.map[SecureVaultStore.KEY_ROTATE_JOURNAL],
        )
        assertNull(rig.metadata.map[SecureVaultStore.KEY_KEY_ALIAS])
        assertEquals(sealedBefore, rig.secrets.map[entry.id])
        VaultSessionSecrets.clearForTest()
    }

    // ── T1: orphan sweep quarantine ─────────────────────────────────────────

    @Test
    fun emptyMetadataWithBlobsQuarantinesInsteadOfSweeping() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val vault = plainStore(metadata, secrets)
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        val sealedBefore = secrets.map[entry.id]
        // One-sided restore: metadata reset, sealed blobs intact.
        metadata.map[SecureVaultStore.KEY_ENTRIES] = "[]"
        VaultSessionSecrets.clearForTest()

        assertEquals(0, vault.registerAllForScrub())
        assertEquals(sealedBefore, secrets.map[entry.id])
        assertEquals(1, vault.quarantinedOrphanCount())
        val quarantined = vault.auditEvents(limit = 100)
            .count { it.event == "store_orphan" && it.result == "quarantined" }
        assertEquals(1, quarantined)
        // A second open neither deletes nor re-audits the same set.
        vault.registerAllForScrub()
        assertEquals(sealedBefore, secrets.map[entry.id])
        assertEquals(
            1,
            vault.auditEvents(limit = 100)
                .count { it.event == "store_orphan" && it.result == "quarantined" },
        )
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun dominantOrphansQuarantineAndKeysetKeysNeverSweep() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val vault = plainStore(metadata, secrets)
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        // EncryptedSharedPreferences internal keysets are never orphans.
        val keyKeyset = "__androidx_security_crypto_encrypted_prefs_key_keyset__"
        val valueKeyset = "__androidx_security_crypto_encrypted_prefs_value_keyset__"
        assertTrue(SecureVaultStore.isInternalSecretsKey(keyKeyset))
        assertTrue(SecureVaultStore.isInternalSecretsKey(valueKeyset))
        secrets.map[keyKeyset] = "keyset"
        secrets.map[valueKeyset] = "keyset"
        secrets.map["orphan-1"] = "sealed"
        VaultSessionSecrets.clearForTest()
        vault.registerAllForScrub()
        // The single crash-orphan swept; keysets and the live blob kept.
        assertEquals(setOf(entry.id, keyKeyset, valueKeyset), secrets.map.keys)
        assertEquals(0, vault.quarantinedOrphanCount())

        // Orphans dominating live entries: quarantine, delete nothing.
        repeat(10) { secrets.map["orphan-many-$it"] = "sealed" }
        vault.registerAllForScrub()
        assertEquals(10, vault.quarantinedOrphanCount())
        assertTrue(secrets.map.keys.containsAll((0 until 10).map { "orphan-many-$it" }))
        assertTrue(secrets.map.containsKey(entry.id))
        VaultSessionSecrets.clearForTest()
    }

    // ── T2/T3: scrub prefilter coverage + username not masked ──────────────

    @Test
    fun usernameEmailNotMaskedPasswordAndComboAre() {
        val vault = plainStore()
        vault.put(
            "Site login", VaultKind.LOGIN, "https://api.example.com",
            VaultSecret(username = "hung@example.com", secret = secretValue),
        )
        VaultSessionSecrets.clearForTest()
        vault.registerAllForScrub()
        // Pre-use (restart) registration: email stays readable…
        assertEquals(
            "user.email=hung@example.com",
            VaultSessionSecrets.scrub("user.email=hung@example.com"),
        )
        // …the password and the Basic combo do not.
        assertFalse(
            VaultSessionSecrets.scrub("pw $secretValue").contains(secretValue),
        )
        val combo = java.util.Base64.getEncoder().encodeToString(
            "hung@example.com:$secretValue".toByteArray(Charsets.UTF_8),
        )
        assertFalse(VaultSessionSecrets.scrub("auth $combo").contains(combo))
        // Use-time registration keeps the same rule.
        VaultSessionSecrets.register(
            VaultSecret(username = "hung@example.com", secret = secretValue),
        )
        assertEquals(
            "hung@example.com committed",
            VaultSessionSecrets.scrub("hung@example.com committed"),
        )
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun scrubPrefilterKeepsEncodedCoverageWithManyEntries() {
        val vault = plainStore()
        repeat(12) { i ->
            vault.put(
                "Entry $i", VaultKind.LOGIN, "https://api$i.example.com",
                VaultSecret(username = "user$i@example.com", secret = "secret-$i-" + "z9".repeat(10)),
            )
        }
        VaultSessionSecrets.clearForTest()
        vault.registerAllForScrub()
        val target = "secret-3-" + "z9".repeat(10)
        val b64 = java.util.Base64.getEncoder()
            .encodeToString(target.toByteArray(Charsets.UTF_8))
        val wrapped = b64.chunked(16).joinToString("\n")
        val hex = target.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val mixedHex = hex.mapIndexed { i, c ->
            if (i % 2 == 0) c.uppercaseChar() else c
        }.joinToString(" ")
        for (encoded in listOf(target, b64, wrapped, mixedHex)) {
            val out = VaultSessionSecrets.scrub("echo $encoded done")
            assertFalse(encoded, out.contains(encoded.trim()))
            assertTrue(encoded, out.contains(VaultScrubber.MASK))
        }
        // Ordinary lines, usernames included, pass through untouched.
        val line = "user3@example.com pushed 3 commits to main (build 49182 ok)"
        assertEquals(line, VaultSessionSecrets.scrub(line))
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun base58RegistrationCappedForLargeSecrets() {
        val small = "foobar1234"
        assertTrue(
            VaultScrubber.variants(small)
                .contains(VaultScrubber.base58Encode(small.toByteArray(Charsets.UTF_8))),
        )
        val large = "L".repeat(VaultScrubber.MAX_BASE58_BYTES + 500)
        val largeVariants = VaultScrubber.variants(large)
        assertFalse(
            largeVariants.contains(
                VaultScrubber.base58Encode(large.toByteArray(Charsets.UTF_8)),
            ),
        )
        // Exact and base64 forms of the large secret still register.
        assertTrue(largeVariants.contains(large))
    }

    // ── T5: audit flood ─────────────────────────────────────────────────────

    @Test
    fun auditFloodCoalescesAndCannotEvictRealHistory() {
        val vault = plainStore()
        vault.recordAudit("created", null, "settings", "ok")
        repeat(600) {
            vault.recordAudit(
                "use_denied", null, "fetch", "denied",
                target = "https://api.example.com",
            )
        }
        var events = vault.auditEvents(limit = 1000)
        assertEquals(1, events.count { it.event == "use_denied" })
        assertEquals(1, events.count { it.event == "created" })
        // The suppressed count is summarised on the next written event.
        vault.recordAudit("deleted", null, "settings", "ok")
        events = vault.auditEvents(limit = 1000)
        val summary = events.single { it.event == "audit_suppressed" }
        assertEquals("x599", summary.target)

        // Retention quota: noisy events cannot push plain history out,
        // even when every flood event has a distinct key.
        val flooded = (0 until 600).map {
            VaultAuditEvent(atMs = it.toLong(), event = "use_denied", target = "t$it")
        } + (0 until 50).map {
            VaultAuditEvent(atMs = 1000L + it, event = "use", target = "real$it")
        }
        val retained = vault.retainAuditEvents(flooded)
        assertTrue(retained.size <= SecureVaultStore.MAX_AUDIT_EVENTS)
        assertEquals(50, retained.count { it.event == "use" })
        assertTrue(
            retained.count { it.event == "use_denied" } <=
                SecureVaultStore.MAX_NOISY_AUDIT_RETAINED,
        )
    }

    // ── T4 + redirect lows ──────────────────────────────────────────────────

    private fun decide(
        status: Int = 302,
        method: String = "GET",
        current: String = "https://api.example.com/a/b?old=1",
        location: String? = "/c",
        hasBody: Boolean = false,
    ) = FetchUrlGuard.redirectDecision(
        status, method, current, location, 0,
        setOf("Authorization"), true, null, hasBody,
    )

    @Test
    fun redirectCrossOriginStripsOriginNamingAndOddCredentialHeaders() {
        assertTrue(FetchUrlGuard.isSensitiveHeaderName("api_key"))
        assertTrue(FetchUrlGuard.isSensitiveHeaderName("Ocp-Apim-Subscription-Key"))
        assertTrue(FetchUrlGuard.isSensitiveHeaderName("X-Password"))
        val d = decide(location = "https://other.example.net/c")
            as FetchUrlGuard.RedirectDecision.Follow
        for (name in listOf("Authorization", "Cookie", "Host", "Referer", "Origin")) {
            assertTrue(name, name in d.stripHeaders)
        }
        // Same origin keeps them (a deliberate Referer still works).
        val same = decide(location = "/c") as FetchUrlGuard.RedirectDecision.Follow
        assertTrue(same.stripHeaders.isEmpty())
    }

    @Test
    fun redirect307BodyNotResentCrossOrigin() {
        val blocked = decide(
            status = 307, method = "POST",
            location = "https://other.example.net/c", hasBody = true,
        )
        assertTrue(blocked is FetchUrlGuard.RedirectDecision.Block)
        // Same-origin 307 keeps method and body, as before.
        val same = decide(status = 307, method = "POST", location = "/c", hasBody = true)
            as FetchUrlGuard.RedirectDecision.Follow
        assertTrue(same.keepBody)
        assertEquals("POST", same.method)
        // Cross-origin without a body still follows (headers stripped).
        val noBody = decide(
            status = 308, method = "POST",
            location = "https://other.example.net/c", hasBody = false,
        )
        assertTrue(noBody is FetchUrlGuard.RedirectDecision.Follow)
    }

    @Test
    fun redirectQueryOnlyKeepsPathAndFragmentOnlyBlocked() {
        val d = decide(location = "?new=2") as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("https://api.example.com/a/b?new=2", d.url)
        assertTrue(decide(location = "#section") is FetchUrlGuard.RedirectDecision.Block)
    }

    private fun fakeClient(
        seen: MutableList<Request>,
        respond: (Request) -> Pair<Int, String?>,
    ): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .addInterceptor { chain ->
            val request = chain.request()
            seen += request
            val (code, location) = respond(request)
            val builder = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("m$code")
                .body("body".toResponseBody("text/plain".toMediaTypeOrNull()))
            if (location != null) builder.header("Location", location)
            builder.build()
        }
        .build()

    @Test
    fun redirectChainSharesOneDeadline() {
        assertEquals(400L, WebFetchTool.remainingMs(1_000L, 600L))
        assertTrue(WebFetchTool.remainingMs(1_000L, 1_001L) <= 0)
        val seen = ArrayList<Request>()
        var now = 0L
        val client = fakeClient(seen) {
            now = 2_000L // first hop eats the whole budget
            302 to "/next"
        }
        val request = Request.Builder().url("https://api.example.com/a").build()
        try {
            WebFetchTool.executeFollowingRedirects(
                client, request, deadlineMs = 1_000L, nowMs = { now },
            )
            fail("expired chain deadline must throw before the next hop")
        } catch (e: InterruptedIOException) {
            assertTrue(e.message!!.contains("timed out"))
        }
        assertEquals(1, seen.size)
    }

    @Test
    fun redirect303DropsBodyDescribingHeaders() {
        val seen = ArrayList<Request>()
        val client = fakeClient(seen) { req ->
            if (req.url.encodedPath == "/a") 303 to "/b" else 200 to null
        }
        val request = Request.Builder()
            .url("https://api.example.com/a")
            .header("Content-Type", "application/json")
            .header("Content-Encoding", "gzip")
            .header("Content-Digest", "sha-256=:abc:")
            .post("{}".toRequestBody("application/json".toMediaTypeOrNull()))
            .build()
        WebFetchTool.executeFollowingRedirects(client, request).use {
            assertEquals(200, it.code)
        }
        assertNull(seen[1].header("Content-Type"))
        assertNull(seen[1].header("Content-Encoding"))
        assertNull(seen[1].header("Content-Digest"))
    }

    // ── ref punctuation + Basic clarity ─────────────────────────────────────

    @Test
    fun headerRefTrailingPeriodNotSwallowed() = runBlocking {
        assertEquals(
            listOf("vault:abc-123"),
            VaultTools.headerRefs("Bearer vault:abc-123."),
        )
        assertEquals(
            listOf("vault:my.key"),
            VaultTools.headerRefs("vault:my.key"),
        )
        val vault = plainStore()
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = secretValue),
        )
        val res = VaultTools.resolveFetchHeaders(
            vault, "s1",
            mapOf("Authorization" to "Bearer vault:${entry.id}."),
            VaultOrigin("https", "api.example.com", 443), isSubAgent = false,
        )
        assertNull(res.error)
        assertEquals("Bearer $secretValue.", res.headers?.get("Authorization"))
        VaultSessionSecrets.clearForTest()
        Unit
    }

    @Test
    fun basicAuthColonAndNonAsciiRefusedClearly() = runBlocking {
        assertNotNull(VaultTools.basicAuthError("L", "user:name", "pw"))
        assertNotNull(VaultTools.basicAuthError("L", "user", "pässword"))
        assertNull(VaultTools.basicAuthError("L", "user", "password-123"))

        val vault = plainStore()
        val colon = vault.put(
            "Colon login", VaultKind.LOGIN, "https://api.example.com",
            VaultSecret(username = "user:name", secret = "password-123"),
        )
        val res = VaultTools.resolveFetchHeaders(
            vault, "s1", mapOf("Authorization" to "vault:${colon.id}"),
            VaultOrigin("https", "api.example.com", 443), isSubAgent = false,
        )
        assertNotNull(res.error)
        assertTrue(res.error!!.contains("RFC 7617"))
        assertNull(res.headers)

        val unicode = vault.put(
            "Unicode login", VaultKind.LOGIN, "https://api.example.com",
            VaultSecret(username = "hung", secret = "mật-khẩu-123"),
        )
        val res2 = VaultTools.resolveFetchHeaders(
            vault, "s1", mapOf("Authorization" to "Basic vault:${unicode.id}"),
            VaultOrigin("https", "api.example.com", 443), isSubAgent = false,
        )
        assertNotNull(res2.error)
        assertTrue(res2.error!!.contains("non-ASCII"))
        assertNull(res2.headers)
        VaultSessionSecrets.clearForTest()
        Unit
    }
}
