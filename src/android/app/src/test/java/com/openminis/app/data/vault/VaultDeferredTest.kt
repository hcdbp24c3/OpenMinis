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
import java.io.IOException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The deferred vault items after build 49177, pinned:
 *  - redirects are decided hop by hop BEFORE connecting (strip on origin
 *    change, downgrade-with-credential refused, private/odd-port hops
 *    never connected to, method/body semantics);
 *  - scrubbing covers base32/base58/quoted-printable/HTML-entity/
 *    unicode-escape/reversed/mixed-case forms without masking ordinary
 *    text, and works after a restart for stored entries;
 *  - header refs are case-insensitive, malformed/unknown refs fail
 *    clearly instead of being sent literally, substitution never chains,
 *    CR/LF/non-ASCII results are refused, login entries build Basic;
 *  - store writes are crash-ordered (sealed first / versioned replace /
 *    metadata-first delete), corrupt metadata is quarantined and never
 *    overwritten, commit failures roll back, limits refuse clearly.
 */
class VaultDeferredTest {

    private class FakePrefs(var failCommit: Boolean = false) : SharedPreferences {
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
                if (failCommit) return false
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

    private fun store(
        metadata: FakePrefs = FakePrefs(),
        secrets: FakePrefs = FakePrefs(),
        key: SecretKey = aesKey(),
    ) = SecureVaultStore(metadata, secrets, keyProvider = { key }, clock = { 1_000L })

    private val secretValue = "vault-test-" + "x7Q".repeat(8)

    // ── redirect policy (pure) ──────────────────────────────────────────────

    private fun decide(
        status: Int = 302,
        method: String = "GET",
        current: String = "https://api.example.com/a",
        location: String? = "/b",
        hops: Int = 0,
        sensitive: Set<String> = setOf("Authorization"),
        credential: Boolean = true,
        allowed: FetchUrlGuard.AllowedOrigin? = null,
    ) = FetchUrlGuard.redirectDecision(
        status, method, current, location, hops, sensitive, credential, allowed,
    )

    @Test
    fun redirectSameOriginKeepsCredentialAndResolvesRelative() {
        val d = decide(location = "/b?x=1#frag") as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("https://api.example.com/b?x=1", d.url)
        assertTrue(d.stripHeaders.isEmpty())
        assertEquals("GET", d.method)
    }

    @Test
    fun redirectCrossOriginStripsCredentialHeaders() {
        val d = decide(location = "https://other.example.net/b")
            as FetchUrlGuard.RedirectDecision.Follow
        assertTrue("Authorization" in d.stripHeaders)
        assertTrue("Cookie" in d.stripHeaders)
        assertEquals("https://other.example.net", d.origin)
        // Port change is an origin change too.
        val p = decide(location = "https://api.example.com:8443/b", allowed = null)
        assertTrue(p is FetchUrlGuard.RedirectDecision.Block) // odd port refused pre-connect
    }

    @Test
    fun redirectToPrivateOrMetadataIsBlockedBeforeConnect() {
        for (loc in listOf(
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/admin",
            "https://localhost/x",
            "http://[::1]/x",
            "file:///etc/passwd",
        )) {
            val d = decide(location = loc)
            assertTrue(loc, d is FetchUrlGuard.RedirectDecision.Block)
        }
    }

    @Test
    fun redirectDowngradeWithCredentialBlockedWithoutAllowed() {
        val blocked = decide(location = "http://api.example.com/b")
        assertTrue(blocked is FetchUrlGuard.RedirectDecision.Block)
        val allowed = decide(location = "http://api.example.com/b", credential = false)
            as FetchUrlGuard.RedirectDecision.Follow
        assertTrue("Authorization" in allowed.stripHeaders)
    }

    @Test
    fun redirectMethodAndBodySemantics() {
        val s303 = decide(status = 303, method = "POST") as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("GET", s303.method)
        assertFalse(s303.keepBody)
        val head303 = decide(status = 303, method = "HEAD")
            as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("HEAD", head303.method)
        val p301 = decide(status = 301, method = "POST") as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("GET", p301.method)
        assertFalse(p301.keepBody)
        val p307 = decide(status = 307, method = "POST") as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("POST", p307.method)
        assertTrue(p307.keepBody)
        val p308 = decide(status = 308, method = "POST") as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("POST", p308.method)
        assertTrue(p308.keepBody)
    }

    @Test
    fun redirectPreservesEncodedPathAndIpv6() {
        val d = decide(location = "/a%2Fb?x=%20y")
            as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("https://api.example.com/a%2Fb?x=%20y", d.url)
        val v6 = decide(location = "https://[2606:4700:4700::1111]/dns")
            as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("https://[2606:4700:4700::1111]/dns", v6.url)
        assertTrue("Authorization" in v6.stripHeaders)
    }

    @Test
    fun redirectHopLimitAndNonRedirect() {
        assertTrue(
            decide(hops = FetchUrlGuard.MAX_REDIRECT_HOPS)
                is FetchUrlGuard.RedirectDecision.Block,
        )
        assertTrue(decide(status = 200) is FetchUrlGuard.RedirectDecision.NotRedirect)
        assertTrue(decide(location = null) is FetchUrlGuard.RedirectDecision.NotRedirect)
        assertTrue(decide(location = "  ") is FetchUrlGuard.RedirectDecision.NotRedirect)
    }

    @Test
    fun redirectBoundOriginPortExceptionStillApplies() {
        val allowed = FetchUrlGuard.AllowedOrigin("https", "api.example.com", 8443)
        val d = decide(
            current = "https://api.example.com:8443/a",
            location = "/b",
            allowed = allowed,
        ) as FetchUrlGuard.RedirectDecision.Follow
        assertEquals("https://api.example.com:8443/b", d.url)
        assertTrue(d.stripHeaders.isEmpty())
        // A hop off the bound origin loses the exception and the secret.
        val off = decide(
            current = "https://api.example.com:8443/a",
            location = "https://api.example.com/b",
            allowed = allowed,
        ) as FetchUrlGuard.RedirectDecision.Follow
        assertTrue("Authorization" in off.stripHeaders)
    }

    // ── manual redirect execution (fake transport, no network) ─────────────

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
    fun manualRedirectStripsCredentialAndAuditsStrip() {
        val seen = ArrayList<Request>()
        val events = ArrayList<Pair<String, String>>()
        val client = fakeClient(seen) { req ->
            if (req.url.host == "api.example.com") {
                302 to "https://other.example.net/landing"
            } else {
                200 to null
            }
        }
        val request = Request.Builder()
            .url("https://api.example.com/a")
            .header("Authorization", "Bearer $secretValue")
            .header("Accept", "application/json")
            .build()
        WebFetchTool.executeFollowingRedirects(
            client, request, setOf("Authorization"),
            onRedirectEvent = { result, origin -> events += result to origin },
        ).use { response -> assertEquals(200, response.code) }
        assertEquals(2, seen.size)
        assertNotNull(seen[0].header("Authorization"))
        assertNull(seen[1].header("Authorization"))
        assertEquals("application/json", seen[1].header("Accept"))
        assertEquals(listOf("redirect_stripped" to "https://other.example.net"), events)
    }

    @Test
    fun manualRedirectToMetadataNeverConnects() {
        val seen = ArrayList<Request>()
        val events = ArrayList<Pair<String, String>>()
        val client = fakeClient(seen) { 302 to "http://169.254.169.254/latest/meta-data/" }
        val request = Request.Builder().url("https://api.example.com/a").build()
        try {
            WebFetchTool.executeFollowingRedirects(
                client, request, emptySet(),
                onRedirectEvent = { result, origin -> events += result to origin },
            )
            fail("blocked hop must throw")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Blocked redirect"))
        }
        // Only the first request was ever made: the metadata hop was
        // refused from the Location header, before any socket.
        assertEquals(1, seen.size)
        assertEquals("redirect_blocked", events.single().first)
    }

    @Test
    fun manualRedirect303DropsBodyAnd307KeepsIt() {
        for ((status, expectMethod, expectBody) in listOf(
            Triple(303, "GET", false),
            Triple(307, "POST", true),
        )) {
            val seen = ArrayList<Request>()
            val client = fakeClient(seen) { req ->
                if (req.url.encodedPath == "/a") status to "/b" else 200 to null
            }
            val request = Request.Builder()
                .url("https://api.example.com/a")
                .header("Content-Type", "application/json")
                .post("{}".toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            WebFetchTool.executeFollowingRedirects(client, request).use {
                assertEquals(200, it.code)
            }
            assertEquals(expectMethod, seen[1].method)
            assertEquals(expectBody, seen[1].body != null)
            if (!expectBody) assertNull(seen[1].header("Content-Type"))
        }
    }

    // ── scrub encodings ─────────────────────────────────────────────────────

    @Test
    fun scrubCoversBase32Base58QuotedPrintableHtmlReversedUnicode() {
        val value = "foobar1234"
        val cases = listOf(
            "MZXW6YTBOIYTEMZU", // base32
            "mzxw6ytboiytemzu", // base32 lower, unpadded form is same length here
            "CPNMUOJ1E8OJ4CPK", // base32hex
            "6knpiKjKZSbyTH", // base58
            value.reversed(),
            value.map { "&#${it.code};" }.joinToString(""),
            value.map { "&#x${it.code.toString(16)};" }.joinToString(""),
            value.map { "\\u%04x".format(it.code) }.joinToString(""),
        )
        for (encoded in cases) {
            val out = VaultScrubber.scrub("echo: $encoded done", listOf(value))
            assertFalse(encoded, out.contains(encoded))
            assertTrue(encoded, out.contains(VaultScrubber.MASK))
        }
        // Quoted-printable of a value with specials (upper and lower hex).
        val special = "p@ss w=rd!42"
        for (encoded in listOf("p@ss w=3Drd!42", "p@ss=20w=3drd!42")) {
            val out = VaultScrubber.scrub("x $encoded y", listOf(special))
            assertFalse(encoded, out.contains(encoded))
        }
        // HTML specials-only escaping.
        val htmlSpecial = "a<b>&\"c12345"
        val escaped = "a&lt;b&gt;&amp;&quot;c12345"
        assertFalse(
            VaultScrubber.scrub("x $escaped y", listOf(htmlSpecial)).contains(escaped),
        )
        // Mixed-case hex and percent-every-byte via flexible patterns.
        val hex = value.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val mixedHex = hex.mapIndexed { i, c -> if (i % 2 == 0) c.uppercaseChar() else c }
            .joinToString("")
        assertFalse(VaultScrubber.scrub("x $mixedHex y", listOf(value)).contains(mixedHex))
        val percent = value.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%%%02x".format(it.toInt() and 0xff) }
        val mixedPercent = percent.mapIndexed { i, c ->
            if (i % 3 == 0) c.uppercaseChar() else c
        }.joinToString("")
        assertFalse(
            VaultScrubber.scrub("x $mixedPercent y", listOf(value)).contains(mixedPercent),
        )
        // Wrapped base32 (whitespace-insensitive pattern).
        val wrapped = "MZXW6YTB\nOIYTEMZU"
        assertFalse(VaultScrubber.scrub("x $wrapped y", listOf(value)).contains("MZXW6YTB"))
    }

    @Test
    fun scrubDoesNotMaskOrdinaryText() {
        // A plain lowercase word's reverse is a real word: not masked.
        assertEquals(
            "desserts for everyone",
            VaultScrubber.scrub("desserts for everyone", listOf("stressed")),
        )
        // Ordinary prose survives a token-like secret's derived forms.
        val prose = "The quick brown fox jumps over 13 lazy dogs. " +
            "Meeting at 10:30, bring the report (final v2)."
        assertEquals(prose, VaultScrubber.scrub(prose, listOf(secretValue)))
        // Short secrets: no derived forms beyond exact/base64 — the hex
        // of "abc" is an ordinary-looking number and stays readable.
        assertEquals(
            "code 616263 ok",
            VaultScrubber.scrub("code 616263 ok", listOf("abc")),
        )
    }

    @Test
    fun flexiblePatternsAreCached() {
        val value = "cache-test-" + "z9".repeat(6)
        val before = VaultScrubber.cachedPatternSetsForTest()
        val first = VaultScrubber.flexiblePatterns(value)
        val second = VaultScrubber.flexiblePatterns(value)
        assertTrue(first.isNotEmpty())
        assertTrue(first === second)
        assertEquals(before + 1, VaultScrubber.cachedPatternSetsForTest())
    }

    @Test
    fun scrubAfterRestartCoversStoredEntries() {
        val vault = store()
        vault.put(
            "Key", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = secretValue),
        )
        // Simulate a fresh process: nothing registered yet.
        VaultSessionSecrets.clearForTest()
        assertTrue(VaultSessionSecrets.scrub("echo $secretValue").contains(secretValue))
        val registered = vault.registerAllForScrub()
        assertEquals(1, registered)
        val b64 = java.util.Base64.getEncoder()
            .encodeToString(secretValue.toByteArray(Charsets.UTF_8))
        val out = VaultSessionSecrets.scrub("echo $secretValue and $b64")
        assertFalse(out.contains(secretValue))
        assertFalse(out.contains(b64))
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun scrubAfterRestartShortSecretExactHeldBackEncodedCovered() {
        val vault = store()
        vault.put("Short", VaultKind.PASSWORD, "", VaultSecret(secret = "test"))
        VaultSessionSecrets.clearForTest()
        vault.registerAllForScrub()
        // Pre-use registration must not mask every "test" in output…
        assertEquals(
            "run the test suite",
            VaultSessionSecrets.scrub("run the test suite"),
        )
        // …but its distinctive encoded form is covered.
        val b64 = java.util.Base64.getEncoder()
            .encodeToString("test".toByteArray(Charsets.UTF_8))
        assertFalse(VaultSessionSecrets.scrub("x $b64 y").contains(b64))
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun scrubAfterRestartDeletedEntryNotRetained() {
        // Stated limit: nothing is persisted for scrubbing, so a deleted
        // (or consumed use-once) entry is not scrubbed after a restart.
        val vault = store()
        val entry = vault.put(
            "Once", VaultKind.TOKEN, "", VaultSecret(secret = secretValue),
            useOnce = true,
        )
        assertTrue(vault.delete(entry.id))
        VaultSessionSecrets.clearForTest()
        assertEquals(0, vault.registerAllForScrub())
        assertTrue(VaultSessionSecrets.scrub("echo $secretValue").contains(secretValue))
        VaultSessionSecrets.clearForTest()
    }

    // ── header refs + login Basic ───────────────────────────────────────────

    private fun fetchTarget() = VaultOrigin("https", "api.example.com", 443)

    @Test
    fun headerRefCaseInsensitiveAndUnknownFailsClearly() = runBlocking {
        val vault = store()
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = secretValue),
        )
        assertTrue(VaultTools.headersUseVault(mapOf("Authorization" to "Bearer Vault:${entry.id}")))
        val ok = VaultTools.resolveFetchHeaders(
            vault, "s1",
            mapOf("Authorization" to "Bearer Vault:${entry.id}"),
            fetchTarget(), isSubAgent = false,
        )
        assertNull(ok.error)
        assertEquals("Bearer $secretValue", ok.headers?.get("Authorization"))

        val unknown = VaultTools.resolveFetchHeaders(
            vault, "s1",
            mapOf("Authorization" to "Bearer vault:no-such-entry"),
            fetchTarget(), isSubAgent = false,
        )
        assertNotNull(unknown.error)
        assertTrue(unknown.error!!.contains("no vault entry"))
        assertNull(unknown.headers)
        // The denial is in the audit ledger.
        assertTrue(
            vault.auditEvents().any { it.event == "use_denied" && it.scope == "fetch" },
        )
        Unit
    }

    @Test
    fun headerMalformedRefFailsInsteadOfSendingLiteral() = runBlocking {
        val vault = store()
        vault.put(
            "Key", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = secretValue),
        )
        for (bad in listOf("Bearer vault:", "Bearer vault: ", "Vault: <id>")) {
            assertTrue(bad, VaultTools.headersUseVault(mapOf("Authorization" to bad)))
            val res = VaultTools.resolveFetchHeaders(
                vault, "s1", mapOf("Authorization" to bad),
                fetchTarget(), isSubAgent = false,
            )
            assertNotNull(bad, res.error)
            assertTrue(bad, res.error!!.contains("malformed vault reference"))
            assertNull(res.headers)
        }
        Unit
    }

    @Test
    fun headerSubstitutionNeverChainsIntoSecretText() = runBlocking {
        val vault = store()
        val other = vault.put(
            "Other", VaultKind.API_KEY, "https://other.example.com",
            VaultSecret(secret = "other-secret-value-123"),
        )
        // This secret's text contains the other entry's ref. Substituting
        // must not resolve it (that would send the other credential to
        // this origin, past its binding).
        val tricky = vault.put(
            "Tricky", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = "pre vault:${other.id} post"),
        )
        val res = VaultTools.resolveFetchHeaders(
            vault, "s1",
            mapOf("Authorization" to "Bearer vault:${tricky.id}"),
            fetchTarget(), isSubAgent = false,
        )
        assertNull(res.error)
        assertEquals(
            "Bearer pre vault:${other.id} post",
            res.headers?.get("Authorization"),
        )
        assertEquals(listOf(tricky.id), res.uses.map { it.entry.id })
        Unit
    }

    @Test
    fun headerCrLfAndNonAsciiSecretsRefusedClearly() = runBlocking {
        val vault = store()
        val crlf = vault.put(
            "Crlf", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = "abc\r\nInjected: 1"),
        )
        val res = VaultTools.resolveFetchHeaders(
            vault, "s1", mapOf("X-Api-Key" to "vault:${crlf.id}"),
            fetchTarget(), isSubAgent = false,
        )
        assertNotNull(res.error)
        assertTrue(res.error!!.contains("line break"))
        assertNull(res.headers)

        val unicode = vault.put(
            "Unicode", VaultKind.API_KEY, "https://api.example.com",
            VaultSecret(secret = "pässwörd-123456"),
        )
        val res2 = VaultTools.resolveFetchHeaders(
            vault, "s1", mapOf("X-Api-Key" to "vault:${unicode.id}"),
            fetchTarget(), isSubAgent = false,
        )
        assertNotNull(res2.error)
        assertTrue(res2.error!!.contains("non-ASCII"))
        Unit
    }

    @Test
    fun loginEntryBuildsBasicAuthForBoundOrigin() = runBlocking {
        val vault = store()
        val login = vault.put(
            "Site login", VaultKind.LOGIN, "https://api.example.com",
            VaultSecret(username = "hung", secret = "correct horse 42"),
        )
        val expected = "Basic " + java.util.Base64.getEncoder()
            .encodeToString("hung:correct horse 42".toByteArray(Charsets.UTF_8))
        for (value in listOf("vault:${login.id}", "Basic vault:${login.id}", "basic Vault:${login.id}")) {
            val res = VaultTools.resolveFetchHeaders(
                vault, "s1", mapOf("Authorization" to value),
                fetchTarget(), isSubAgent = false,
            )
            assertNull(value, res.error)
            assertEquals(value, expected, res.headers?.get("Authorization"))
        }
        // Bearer with a login is refused with the fix, never sent bare.
        val bearer = VaultTools.resolveFetchHeaders(
            vault, "s1", mapOf("Authorization" to "Bearer vault:${login.id}"),
            fetchTarget(), isSubAgent = false,
        )
        assertNotNull(bearer.error)
        assertTrue(bearer.error!!.contains("HTTP Basic"))
        assertNull(bearer.headers)
        // Wrong origin still refused (binding holds for Basic too).
        val wrong = VaultTools.resolveFetchHeaders(
            vault, "s1", mapOf("Authorization" to "vault:${login.id}"),
            VaultOrigin("https", "evil.example.com", 443), isSubAgent = false,
        )
        assertNotNull(wrong.error)
        // The base64 combo is scrubbed from output.
        VaultSessionSecrets.clearForTest()
        vault.registerAllForScrub()
        val combo = expected.removePrefix("Basic ")
        assertFalse(VaultSessionSecrets.scrub("auth: $expected").contains(combo))
        VaultSessionSecrets.clearForTest()
        Unit
    }

    // ── store atomicity / corrupt metadata / limits ─────────────────────────

    @Test
    fun corruptMetadataQuarantinedAndNeverOverwritten() {
        val metadata = FakePrefs()
        val secrets = FakePrefs()
        val vault = store(metadata, secrets)
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        val sealedBefore = secrets.map[entry.id]
        metadata.map[SecureVaultStore.KEY_ENTRIES] = "{not json"
        assertTrue(vault.metadataCorrupt())
        assertTrue(vault.entries().isEmpty())
        assertTrue(vault.quarantineCorruptMetadata())
        // Quarantine copy preserved, sealed secret untouched.
        assertTrue(
            metadata.map.keys.any {
                it.startsWith(SecureVaultStore.KEY_ENTRIES_QUARANTINE_PREFIX)
            },
        )
        assertEquals(sealedBefore, secrets.map[entry.id])
        // Mutations refuse instead of overwriting the corrupt blob.
        try {
            vault.put("New", VaultKind.TOKEN, "", VaultSecret(secret = "x".repeat(16)))
            fail("put over corrupt metadata must refuse")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("corrupted"))
        }
        assertEquals("{not json", metadata.map[SecureVaultStore.KEY_ENTRIES])
        assertEquals(sealedBefore, secrets.map[entry.id])
        assertTrue(
            vault.auditEvents().any { it.event == "store_corrupt" },
        )
    }

    @Test
    fun replaceSecretUsesVersionedKeyAndRemovesOld() {
        val secrets = FakePrefs()
        val vault = store(secrets = secrets)
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        assertTrue(vault.replaceSecret(entry.id, VaultSecret(secret = "new-value-123456")))
        val after = vault.entry(entry.id)!!
        assertTrue(after.secretKey.isNotEmpty())
        assertEquals("new-value-123456", vault.secret(after)?.secret)
        // Old sealed key gone; exactly one sealed payload remains.
        assertFalse(secrets.map.containsKey(entry.id))
        assertEquals(setOf(after.secretKey), secrets.map.keys)
        // Update with a secret versions again.
        val updated = vault.update(
            entry.id, "Key", VaultKind.API_KEY, "",
            VaultSecret(secret = "third-value-123"), useOnce = false,
        )!!
        assertEquals("third-value-123", vault.secret(updated)?.secret)
        assertEquals(setOf(updated.secretKey), secrets.map.keys)
    }

    @Test
    fun commitFailureRollsBackPut() {
        val metadata = FakePrefs()
        val secrets = FakePrefs(failCommit = true)
        val vault = store(metadata, secrets)
        try {
            vault.put("Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue))
            fail("failed sealed commit must throw")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("nothing was saved"))
        }
        assertTrue(vault.entries().isEmpty())
        assertTrue(secrets.map.isEmpty())
    }

    @Test
    fun orphanSealedBlobsSweptAtRegisterAll() {
        val secrets = FakePrefs()
        val vault = store(secrets = secrets)
        val entry = vault.put(
            "Key", VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
        )
        secrets.map["orphan-id"] = "sealed-orphan"
        secrets.map[entry.id + "#vold"] = "sealed-old-version"
        vault.registerAllForScrub()
        assertEquals(setOf(entry.id), secrets.map.keys)
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun sizeAndCountLimitsRefuseClearly() {
        val vault = store()
        try {
            vault.put(
                "Big", VaultKind.API_KEY, "",
                VaultSecret(secret = "x".repeat(SecureVaultStore.MAX_SECRET_BYTES + 1)),
            )
            fail("oversize secret must refuse")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("too large"))
        }
        try {
            vault.put(
                "n".repeat(SecureVaultStore.MAX_NAME_CHARS + 1),
                VaultKind.API_KEY, "", VaultSecret(secret = secretValue),
            )
            fail("oversize name must refuse")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("at most"))
        }
        // A PEM-sized secret still fits.
        val pem = "-----BEGIN PRIVATE KEY-----\n" + "A".repeat(3_000) +
            "\n-----END PRIVATE KEY-----"
        vault.put("Pem", VaultKind.TOKEN, "", VaultSecret(secret = pem))
        assertEquals(1, vault.entries().size)
        VaultSessionSecrets.clearForTest()
    }

    @Test
    fun entryCountLimitRefusesClearly() {
        val vault = store()
        repeat(SecureVaultStore.MAX_ENTRIES) { i ->
            vault.put("Entry $i", VaultKind.TOKEN, "", VaultSecret(secret = "v$i"))
        }
        try {
            vault.put("One more", VaultKind.TOKEN, "", VaultSecret(secret = "v"))
            fail("entry count limit must refuse")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("delete one first"))
        }
        VaultSessionSecrets.clearForTest()
    }
}
