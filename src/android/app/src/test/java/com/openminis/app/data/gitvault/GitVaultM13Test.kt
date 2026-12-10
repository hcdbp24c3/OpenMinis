package com.openminis.app.data.gitvault

import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m13-vault] The pure half of the Git vault upgrade: host validation
 * and the "which entry is used" preview, the token test's request/answer logic
 * (driven by a fake transport, no network), expiry maths, the stored status, and
 * SSH key inspection / generation.
 *
 * Every credential-looking string below is an obvious placeholder, and every SSH
 * key is generated inside the test: there is no real secret in this file.
 */
class GitVaultM13Test {

    private val placeholderToken = "placeholder-token-not-real-0001"

    private fun entry(
        id: String,
        host: String,
        kind: GitVaultKind = GitVaultKind.TOKEN,
        enabled: Boolean = true,
        note: String = "",
    ) = GitVaultEntry(id = id, host = host, kind = kind, note = note, enabled = enabled)

    private fun answer(code: Int, body: String, headers: Map<String, String> = emptyMap()) =
        GitVaultHttpAnswer(code, body, headers)

    /** Records what was asked (never the auth value) and replays canned answers by URL. */
    private class FakeTransport(private val answers: Map<String, GitVaultHttpAnswer>) : GitVaultTransport {
        val urls = mutableListOf<String>()
        val headerNames = mutableListOf<String>()
        val authValues = mutableListOf<String>()
        var failWith: GitVaultTransportFailure? = null

        override fun get(url: String, authHeader: String, authValue: String): GitVaultHttpAnswer {
            urls += url
            headerNames += authHeader
            authValues += authValue
            val failure = failWith
            if (failure != null) throw GitVaultTransportException(failure)
            return answers[url] ?: GitVaultHttpAnswer(404, "", emptyMap())
        }
    }

    // ── host validation ─────────────────────────────────────────────────────

    @Test
    fun `host check accepts the usual forms and normalises a pasted url`() {
        assertNull(GitVaultHosts.check("github.com").error)
        assertNull(GitVaultHosts.check("*.corp.example").error)
        assertNull(GitVaultHosts.check("192.168.1.20").error)
        val pasted = GitVaultHosts.check("https://Git.Corp.Example/team/app.git")
        assertNull(pasted.error)
        assertEquals("git.corp.example", pasted.normalized)
    }

    @Test
    fun `host check rejects empty, spaced, mid-wildcard and malformed hosts`() {
        assertNotNull(GitVaultHosts.check("   ").error)
        assertNotNull(GitVaultHosts.check("git hub.com").error)
        assertNotNull(GitVaultHosts.check("git.*.example").error)
        assertNotNull(GitVaultHosts.check("*.").error)
        assertNotNull(GitVaultHosts.check("git..example").error)
        assertNotNull(GitVaultHosts.check("-bad.example").error)
        assertNotNull(GitVaultHosts.check("git!.example").error)
    }

    @Test
    fun `host check warns about catch-all and whole-tld wildcards without blocking`() {
        val any = GitVaultHosts.check("*")
        assertNull(any.error)
        assertNotNull(any.warning)
        val tld = GitVaultHosts.check("*.com")
        assertNull(tld.error)
        assertNotNull(tld.warning)
        assertNull(GitVaultHosts.check("*.corp.example").warning)
        assertNull(GitVaultHosts.check("github.com").warning)
    }

    @Test
    fun `duplicateOf finds another entry of the same kind and host only`() {
        val entries = listOf(
            entry("a", "github.com"),
            entry("b", "github.com", kind = GitVaultKind.SSH_KEY),
        )
        assertEquals("a", GitVaultHosts.duplicateOf(entries, "new", "GitHub.com", GitVaultKind.TOKEN)?.id)
        assertNull(GitVaultHosts.duplicateOf(entries, "a", "github.com", GitVaultKind.TOKEN))
        assertNull(GitVaultHosts.duplicateOf(entries, "new", "gitlab.com", GitVaultKind.TOKEN))
    }

    @Test
    fun `forge guess and concrete host`() {
        assertEquals(GitVaultForge.GITHUB, GitVaultHosts.forgeFor("github.com"))
        assertEquals(GitVaultForge.GITLAB, GitVaultHosts.forgeFor("gitlab.corp.example"))
        assertEquals(GitVaultForge.GITEA, GitVaultHosts.forgeFor("codeberg.org"))
        assertEquals(GitVaultForge.BITBUCKET, GitVaultHosts.forgeFor("bitbucket.org"))
        assertEquals(GitVaultForge.UNKNOWN, GitVaultHosts.forgeFor("git.corp.example"))
        assertEquals("git.corp.example", GitVaultHosts.concreteHost("git.corp.example"))
        assertNull(GitVaultHosts.concreteHost("*.corp.example"))
        assertNull(GitVaultHosts.concreteHost("*"))
    }

    // ── preview and token choice ────────────────────────────────────────────

    @Test
    fun `preview names the token and the key that would be used`() {
        val entries = listOf(
            entry("wild-token", "*.corp.example"),
            entry("exact-token", "git.corp.example"),
            entry("wild-key", "*.corp.example", kind = GitVaultKind.SSH_KEY),
            entry("exact-key", "git.corp.example", kind = GitVaultKind.SSH_KEY),
        )
        val all: (String) -> Boolean = { true }
        val exact = GitVaultHosts.preview(entries, "https://git.corp.example/team/app", all)
        assertNotNull(exact)
        assertEquals("git.corp.example", exact!!.host)
        assertEquals("exact-token", exact.token?.entry?.id)
        assertEquals(true, exact.token?.reachesShellGit)
        assertEquals("exact-key", exact.sshKey?.entry?.id)

        val other = GitVaultHosts.preview(entries, "ci.corp.example", all)
        assertEquals("wild-token", other!!.token?.entry?.id)
        // git's credential store matches literal hosts, so a wildcard token is API-only.
        assertEquals(false, other.token?.reachesShellGit)
        assertEquals("wild-key", other.sshKey?.entry?.id)

        val none = GitVaultHosts.preview(entries, "github.com", all)
        assertNull(none!!.token)
        assertNull(none.sshKey)
        assertNull(GitVaultHosts.preview(entries, "   ", all))
    }

    @Test
    fun `preview skips disabled and secretless entries`() {
        val entries = listOf(
            entry("off", "git.corp.example", enabled = false),
            entry("empty", "git.corp.example"),
            entry("wild", "*.corp.example"),
        )
        val preview = GitVaultHosts.preview(entries, "git.corp.example") { it != "empty" }
        assertEquals("wild", preview!!.token?.entry?.id)
    }

    @Test
    fun `preview text never mentions an entry id or a secret, only host and note`() {
        val entries = listOf(entry("id-1", "github.com", note = "personal"))
        val text = GitVaultHosts.previewText(GitVaultHosts.preview(entries, "github.com") { true })
        assertTrue(text, text.contains("github.com (personal)"))
        assertTrue(text, text.contains("SSH key for github.com: none"))
        assertFalse(text, text.contains("id-1"))
    }

    @Test
    fun `an ssh key entry no longer hides a wildcard token for the same host`() {
        val entries = listOf(
            entry("key", "git.corp.example", kind = GitVaultKind.SSH_KEY),
            entry("token", "*.corp.example"),
        )
        assertEquals(listOf("token"), GitVault.tokenCandidates(entries, "git.corp.example").map { it.id })
    }

    @Test
    fun `token candidates are ordered best match first and leave out disabled entries`() {
        val entries = listOf(
            entry("any", "*"),
            entry("off", "git.corp.example", enabled = false),
            entry("wild", "*.corp.example"),
            entry("exact", "git.corp.example"),
        )
        assertEquals(
            listOf("exact", "wild", "any"),
            GitVault.tokenCandidates(entries, "git.corp.example").map { it.id },
        )
        assertEquals(emptyList<String>(), GitVault.tokenCandidates(emptyList(), "git.corp.example").map { it.id })
    }

    @Test
    fun `ssh config lists exact hosts before wildcards so the specific key wins`() {
        val block = GitVaultMaterializer.sshConfigBlock(
            pairs = listOf(
                entry("any", "*", kind = GitVaultKind.SSH_KEY) to "K",
                entry("wild", "*.corp.example", kind = GitVaultKind.SSH_KEY) to "K",
                entry("exact", "git.corp.example", kind = GitVaultKind.SSH_KEY) to "K",
            ),
            keyFiles = emptyMap(),
        )
        val exact = block.indexOf("Host git.corp.example")
        val wild = block.indexOf("Host *.corp.example")
        val any = block.indexOf("Host *\n")
        assertTrue(block, exact >= 0 && wild > exact && any > wild)
        assertTrue(GitVaultHosts.sshPatternMatches("*.corp.example", "a.b.corp.example"))
        assertFalse(GitVaultHosts.sshPatternMatches("*.corp.example", "corp.example"))
        // ssh, unlike the token rules, does not extend a bare domain to its subdomains.
        assertFalse(GitVaultHosts.sshPatternMatches("corp.example", "git.corp.example"))
    }

    // ── token test: requests ────────────────────────────────────────────────

    @Test
    fun `each forge gets its own endpoint and auth header`() {
        val gh = GitVaultTokenCheck.probes("github.com", "")
        assertEquals(listOf("https://api.github.com/user"), gh.map { it.url })
        assertEquals("Authorization", GitVaultTokenCheck.authHeader(gh[0].auth))
        assertEquals("Bearer $placeholderToken", GitVaultTokenCheck.authValue(gh[0].auth, "", placeholderToken))

        val gl = GitVaultTokenCheck.probes("gitlab.com", "")
        assertEquals(listOf("https://gitlab.com/api/v4/user"), gl.map { it.url })
        assertEquals("PRIVATE-TOKEN", GitVaultTokenCheck.authHeader(gl[0].auth))
        assertEquals(placeholderToken, GitVaultTokenCheck.authValue(gl[0].auth, "", placeholderToken))

        val gt = GitVaultTokenCheck.probes("codeberg.org", "")
        assertEquals(listOf("https://codeberg.org/api/v1/user"), gt.map { it.url })
        assertEquals("token $placeholderToken", GitVaultTokenCheck.authValue(gt[0].auth, "", placeholderToken))

        assertEquals(
            listOf(
                "https://git.corp.example/api/v1/user",
                "https://git.corp.example/api/v4/user",
                "https://git.corp.example/api/v3/user",
            ),
            GitVaultTokenCheck.probes("git.corp.example", "").map { it.url },
        )
        assertEquals(
            "https://gitlab.com/api/v4/personal_access_tokens/self",
            GitVaultTokenCheck.gitlabSelfProbe("gitlab.com").url,
        )
    }

    @Test
    fun `bitbucket is tested with basic auth and only when a real username is set`() {
        assertTrue(GitVaultTokenCheck.probes("bitbucket.org", "").isEmpty())
        assertTrue(GitVaultTokenCheck.probes("bitbucket.org", "x-token-auth").isEmpty())
        val probes = GitVaultTokenCheck.probes("bitbucket.org", "ada")
        assertEquals(listOf("https://api.bitbucket.org/2.0/user"), probes.map { it.url })
        val value = GitVaultTokenCheck.authValue(probes[0].auth, "ada", "pw")
        assertEquals("Basic " + Base64.getEncoder().encodeToString("ada:pw".toByteArray()), value)

        val result = GitVaultTokenCheck.run("bitbucket.org", "", placeholderToken, FakeTransport(emptyMap()))
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("username"))
    }

    // ── token test: answers ─────────────────────────────────────────────────

    @Test
    fun `github success reports account, scopes and expiry`() {
        val transport = FakeTransport(
            mapOf(
                "https://api.github.com/user" to answer(
                    200,
                    "{\"login\":\"octocat\",\"id\":1}",
                    mapOf(
                        "x-oauth-scopes" to "repo, read:org",
                        "github-authentication-token-expiration" to "2027-01-31 08:00:00 UTC",
                    ),
                ),
            ),
        )
        val result = GitVaultTokenCheck.run("github.com", "", placeholderToken, transport)
        assertTrue(result.message, result.ok)
        assertEquals(GitVaultForge.GITHUB, result.forge)
        assertEquals("octocat", result.account)
        assertTrue(result.scopesReported)
        assertEquals(listOf("repo", "read:org"), result.scopes)
        assertEquals(java.time.Instant.parse("2027-01-31T08:00:00Z").toEpochMilli(), result.expiresAtMillis)
        assertEquals(listOf("https://api.github.com/user"), transport.urls)
        assertEquals(listOf("Bearer $placeholderToken"), transport.authValues)
    }

    @Test
    fun `github fine-grained token has no scope header and no expiry`() {
        val transport = FakeTransport(mapOf("https://api.github.com/user" to answer(200, "{\"login\":\"octocat\"}")))
        val result = GitVaultTokenCheck.run("github.com", "", placeholderToken, transport)
        assertTrue(result.ok)
        assertFalse(result.scopesReported)
        assertNull(result.expiresAtMillis)
        val details = GitVaultTokenCheck.details(result, 0L)
        assertTrue(details, details.contains("Scopes: not reported"))
        assertTrue(details, details.contains("Expiry: none reported"))
    }

    @Test
    fun `gitlab success merges scopes and expiry from the self endpoint`() {
        val transport = FakeTransport(
            mapOf(
                "https://gitlab.com/api/v4/user" to answer(200, "{\"username\":\"ada\",\"id\":7}"),
                "https://gitlab.com/api/v4/personal_access_tokens/self" to answer(
                    200,
                    "{\"id\":1,\"name\":\"ci\",\"revoked\":false,\"active\":true," +
                        "\"scopes\":[\"api\",\"read_repository\"],\"expires_at\":\"2027-03-01\"}",
                ),
            ),
        )
        val result = GitVaultTokenCheck.run("gitlab.com", "", placeholderToken, transport)
        assertTrue(result.message, result.ok)
        assertEquals("ada", result.account)
        assertEquals(listOf("api", "read_repository"), result.scopes)
        assertEquals(java.time.Instant.parse("2027-03-01T00:00:00Z").toEpochMilli(), result.expiresAtMillis)
        assertEquals(listOf("PRIVATE-TOKEN", "PRIVATE-TOKEN"), transport.headerNames)
    }

    @Test
    fun `gitlab without the self endpoint is still a success`() {
        val transport = FakeTransport(mapOf("https://gitlab.com/api/v4/user" to answer(200, "{\"username\":\"ada\"}")))
        val result = GitVaultTokenCheck.run("gitlab.com", "", placeholderToken, transport)
        assertTrue(result.ok)
        assertFalse(result.scopesReported)
        assertNull(result.expiresAtMillis)
    }

    @Test
    fun `gitlab self endpoint reporting a revoked token fails the test`() {
        val base = GitVaultTokenCheck.run(
            "gitlab.com",
            "",
            placeholderToken,
            FakeTransport(mapOf("https://gitlab.com/api/v4/user" to answer(200, "{\"username\":\"ada\"}"))),
        )
        val merged = GitVaultTokenCheck.mergeGitlabSelf(base, answer(200, "{\"revoked\":true,\"scopes\":[\"api\"]}"))
        assertFalse(merged.ok)
        // A non-2xx or non-JSON answer changes nothing.
        assertEquals(base, GitVaultTokenCheck.mergeGitlabSelf(base, answer(404, "{\"message\":\"404 Not Found\"}")))
        assertEquals(base, GitVaultTokenCheck.mergeGitlabSelf(base, answer(200, "<html>")))
    }

    @Test
    fun `an unknown host is probed as gitea then gitlab then github enterprise`() {
        val transport = FakeTransport(
            mapOf(
                // A single-page app answering 200 with HTML must not count as Gitea.
                "https://git.corp.example/api/v1/user" to answer(200, "<!doctype html><html></html>"),
                "https://git.corp.example/api/v4/user" to answer(200, "{\"username\":\"ada\"}"),
            ),
        )
        val result = GitVaultTokenCheck.run("git.corp.example", "", placeholderToken, transport)
        assertTrue(result.message, result.ok)
        assertEquals(GitVaultForge.GITLAB, result.forge)
        assertEquals("https://git.corp.example/api/v1/user", transport.urls[0])
        assertEquals("https://git.corp.example/api/v4/user", transport.urls[1])
    }

    @Test
    fun `an unknown host answering no api path is reported as unknown host type`() {
        val transport = FakeTransport(emptyMap())
        val result = GitVaultTokenCheck.run("git.corp.example", "", placeholderToken, transport)
        assertFalse(result.ok)
        assertEquals(GitVaultForge.UNKNOWN, result.forge)
        assertEquals(3, transport.urls.size)
        assertTrue(result.message, result.message.contains("Could not tell what kind of git host"))
    }

    @Test
    fun `401 and 403 are explained and rate limiting is told apart`() {
        val unauthorized = GitVaultTokenCheck.run(
            "github.com", "", placeholderToken,
            FakeTransport(mapOf("https://api.github.com/user" to answer(401, "{\"message\":\"Bad credentials\"}"))),
        )
        assertFalse(unauthorized.ok)
        assertEquals(401, unauthorized.httpCode)
        assertTrue(unauthorized.message, unauthorized.message.contains("rejected the token (401)"))
        assertTrue(unauthorized.message, unauthorized.message.contains("Bad credentials"))

        val forbidden = GitVaultTokenCheck.run(
            "github.com", "", placeholderToken,
            FakeTransport(mapOf("https://api.github.com/user" to answer(403, "{}"))),
        )
        assertTrue(forbidden.message, forbidden.message.contains("refused the token (403)"))

        val limited = GitVaultTokenCheck.run(
            "github.com", "", placeholderToken,
            FakeTransport(
                mapOf("https://api.github.com/user" to answer(403, "{}", mapOf("x-ratelimit-remaining" to "0"))),
            ),
        )
        assertTrue(limited.message, limited.message.contains("rate-limiting"))

        val redirected = GitVaultTokenCheck.run(
            "gitlab.com", "", placeholderToken,
            FakeTransport(mapOf("https://gitlab.com/api/v4/user" to answer(302, ""))),
        )
        assertTrue(redirected.message, redirected.message.contains("redirected"))
    }

    @Test
    fun `transport failures become readable messages without a stack or secret`() {
        for (kind in GitVaultTransportFailure.values()) {
            val transport = FakeTransport(emptyMap())
            transport.failWith = kind
            val result = GitVaultTokenCheck.run("github.com", "", placeholderToken, transport)
            assertFalse(kind.name, result.ok)
            assertTrue(kind.name, result.message.isNotBlank())
            assertFalse(kind.name, result.message.contains(placeholderToken))
            assertFalse(kind.name, result.message.contains("Exception"))
        }
        assertTrue(GitVaultTokenCheck.transportMessage(GitVaultTransportFailure.TIMEOUT, "h").contains("in time"))
        assertTrue(GitVaultTokenCheck.transportMessage(GitVaultTransportFailure.TLS, "h").contains("TLS"))
        assertTrue(GitVaultTokenCheck.transportMessage(GitVaultTransportFailure.DNS, "h").contains("resolved"))
    }

    @Test
    fun `a server that echoes the token back cannot put it in the result`() {
        val echo = "{\"message\":\"invalid token $placeholderToken supplied\"}"
        val failed = GitVaultTokenCheck.run(
            "github.com", "", placeholderToken,
            FakeTransport(mapOf("https://api.github.com/user" to answer(401, echo))),
        )
        assertFalse(failed.message, failed.message.contains(placeholderToken))
        assertFalse(failed.toString(), failed.toString().contains(placeholderToken))

        val ok = GitVaultTokenCheck.run(
            "github.com", "", placeholderToken,
            FakeTransport(mapOf("https://api.github.com/user" to answer(200, "{\"login\":\"$placeholderToken\"}"))),
        )
        assertFalse(ok.toString(), ok.toString().contains(placeholderToken))
        assertEquals("a *** b", GitVaultTokenCheck.scrub("a $placeholderToken b", placeholderToken))
    }

    @Test
    fun `nothing is sent for an empty token or a wildcard host`() {
        val transport = FakeTransport(emptyMap())
        assertFalse(GitVaultTokenCheck.run("github.com", "", "", transport).ok)
        assertFalse(GitVaultTokenCheck.run("*.corp.example", "", placeholderToken, transport).ok)
        assertTrue(transport.urls.isEmpty())
    }

    // ── expiry maths ────────────────────────────────────────────────────────

    @Test
    fun `expiry header and date forms parse, unknown forms give null`() {
        val expected = java.time.Instant.parse("2026-03-05T08:00:00Z").toEpochMilli()
        assertEquals(expected, GitVaultTokenCheck.parseGithubExpiry("2026-03-05 08:00:00 UTC"))
        assertEquals(expected, GitVaultTokenCheck.parseGithubExpiry("2026-03-05 08:00:00 +0000"))
        assertEquals(expected, GitVaultTokenCheck.parseGithubExpiry("2026-03-05 10:00:00 +0200"))
        assertNull(GitVaultTokenCheck.parseGithubExpiry(null))
        assertNull(GitVaultTokenCheck.parseGithubExpiry(""))
        assertNull(GitVaultTokenCheck.parseGithubExpiry("next tuesday"))
        assertEquals(
            java.time.Instant.parse("2026-12-31T00:00:00Z").toEpochMilli(),
            GitVaultTokenCheck.parseDateOnly("2026-12-31"),
        )
        assertNull(GitVaultTokenCheck.parseDateOnly(null))
        assertNull(GitVaultTokenCheck.parseDateOnly("null"))
        assertNull(GitVaultTokenCheck.parseDateOnly("soon"))
    }

    @Test
    fun `expiry state and labels`() {
        val day = 86_400_000L
        val now = java.time.Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()
        assertEquals(GitVaultTokenCheck.ExpiryState.NONE, GitVaultTokenCheck.expiryState(null, now))
        assertEquals(GitVaultTokenCheck.ExpiryState.EXPIRED, GitVaultTokenCheck.expiryState(now, now))
        assertEquals(GitVaultTokenCheck.ExpiryState.SOON, GitVaultTokenCheck.expiryState(now + 14 * day, now))
        assertEquals(GitVaultTokenCheck.ExpiryState.OK, GitVaultTokenCheck.expiryState(now + 14 * day + 1, now))

        assertEquals("", GitVaultTokenCheck.expiryLabel(null, now))
        assertEquals("expired 3 days ago", GitVaultTokenCheck.expiryLabel(now - 3 * day, now))
        assertEquals("expired today", GitVaultTokenCheck.expiryLabel(now - 1000L, now))
        assertEquals("expires today", GitVaultTokenCheck.expiryLabel(now + 1000L, now))
        assertEquals("expires in 1 day", GitVaultTokenCheck.expiryLabel(now + day + 1000L, now))
        assertEquals("expires in 5 days", GitVaultTokenCheck.expiryLabel(now + 5 * day + 1000L, now))
        assertEquals("expires 2027-01-31", GitVaultTokenCheck.expiryLabel(
            java.time.Instant.parse("2027-01-31T08:00:00Z").toEpochMilli(), now,
        ))

        assertEquals("just now", GitVaultTokenCheck.agoLabel(now - 5_000L, now))
        assertEquals("5 min ago", GitVaultTokenCheck.agoLabel(now - 5 * 60_000L, now))
        assertEquals("3 h ago", GitVaultTokenCheck.agoLabel(now - 3 * 3_600_000L, now))
        assertEquals("2 d ago", GitVaultTokenCheck.agoLabel(now - 2 * day, now))
    }

    // ── stored status ───────────────────────────────────────────────────────

    @Test
    fun `status survives a json round trip and tolerates junk`() {
        val status = GitVaultStatus(
            ok = true,
            atMillis = 1_000L,
            host = "github.com",
            forge = "GITHUB",
            account = "octocat",
            scopesReported = true,
            scopes = listOf("repo", "read:org"),
            expiresAtMillis = 5_000L,
        )
        assertEquals(status, GitVaultStatus.fromJson(status.toJson()))
        val noExpiry = status.copy(expiresAtMillis = null, scopes = emptyList())
        assertEquals(noExpiry, GitVaultStatus.fromJson(noExpiry.toJson()))
        assertNull(GitVaultStatus.fromJson(null))
        assertNull(GitVaultStatus.fromJson(""))
        assertNull(GitVaultStatus.fromJson("not json"))
        assertNull(GitVaultStatus.fromJson("{}"))
    }

    @Test
    fun `status line and attention flag`() {
        val day = 86_400_000L
        val now = 100L * day
        val fine = GitVaultStatus(ok = true, atMillis = now - 5 * 60_000L, host = "github.com", account = "octocat")
        assertEquals("OK 5 min ago · octocat", fine.line(now))
        assertFalse(fine.needsAttention(now))

        val expiring = fine.copy(expiresAtMillis = now + 3 * day + 1000L)
        assertEquals("OK 5 min ago · octocat · expires in 3 days", expiring.line(now))
        assertTrue(expiring.needsAttention(now))

        val failed = GitVaultStatus(ok = false, atMillis = now - 1000L, host = "github.com", message = "rejected (401)")
        assertEquals("failed just now · rejected (401)", failed.line(now))
        assertTrue(failed.needsAttention(now))

        val result = GitVaultTokenCheck.run(
            "github.com", "", placeholderToken,
            FakeTransport(mapOf("https://api.github.com/user" to answer(200, "{\"login\":\"octocat\"}"))),
        )
        val stored = GitVaultStatus.ofToken(result, "GitHub.com", now)
        assertEquals("github.com", stored.host)
        assertFalse(stored.toJson(), stored.toJson().contains(placeholderToken))
    }

    // ── ssh keys ────────────────────────────────────────────────────────────

    private fun hex(s: String): ByteArray {
        val out = ByteArray(s.length / 2)
        for (i in out.indices) out[i] = s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    @Test
    fun `ed25519 public key derivation matches the rfc 8032 test vectors`() {
        // RFC 8032 section 7.1, TEST 1 and TEST 2: published vectors, not real keys.
        assertEquals(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            toHex(GitVaultSshKeys.ed25519PublicKey(hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"))),
        )
        assertEquals(
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
            toHex(GitVaultSshKeys.ed25519PublicKey(hex("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"))),
        )
    }

    private fun testSeed(): ByteArray {
        val seed = ByteArray(32)
        for (i in seed.indices) seed[i] = (i + 1).toByte()
        return seed
    }

    @Test
    fun `a generated key is a well-formed openssh key that inspects back to itself`() {
        val key = GitVaultSshKeys.ed25519FromSeed(testSeed(), byteArrayOf(1, 2, 3, 4), "openminis")
        assertTrue(key.privateKey.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n"))
        assertTrue(key.privateKey.endsWith("-----END OPENSSH PRIVATE KEY-----\n"))
        assertTrue(key.privateKey.lines().all { it.length <= 70 })
        assertTrue(key.publicKeyLine, key.publicKeyLine.startsWith("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA"))
        assertTrue(key.publicKeyLine, key.publicKeyLine.endsWith(" openminis"))
        assertTrue(key.fingerprint, key.fingerprint.startsWith("SHA256:"))
        assertEquals(key.fingerprint, GitVaultSshKeys.fingerprintOfPublicLine(key.publicKeyLine))
        // The private half must not leak through toString.
        assertFalse(key.toString().contains("BEGIN"))

        val info = GitVaultSshKeys.inspect(key.privateKey)
        assertTrue(info.problem, info.ok)
        assertEquals("OpenSSH", info.format)
        assertEquals("ED25519", info.type)
        assertEquals(256, info.bits)
        assertFalse(info.encrypted)
        assertEquals(key.fingerprint, info.fingerprint)
        assertEquals(key.publicKeyLine.substringBeforeLast(' '), info.publicKeyLine)
        assertTrue(info.summary(), info.summary().contains("not encrypted"))
    }

    @Test
    fun `generation uses fresh randomness each time`() {
        val random = java.security.SecureRandom()
        val a = GitVaultSshKeys.generateEd25519(random, "")
        val b = GitVaultSshKeys.generateEd25519(random, "")
        assertFalse(a.fingerprint == b.fingerprint)
        // No comment was asked for, so the line is exactly "type base64".
        assertEquals(2, a.publicKeyLine.split(" ").size)
        assertTrue(GitVaultSshKeys.inspect(a.privateKey).ok)
    }

    @Test
    fun `crlf line endings and surrounding blank lines do not break inspection`() {
        val key = GitVaultSshKeys.ed25519FromSeed(testSeed(), byteArrayOf(9, 9, 9, 9), "")
        val windows = "\r\n" + key.privateKey.replace("\n", "\r\n") + "\r\n"
        val info = GitVaultSshKeys.inspect(windows)
        assertTrue(info.problem, info.ok)
        assertEquals(key.fingerprint, info.fingerprint)
    }

    private fun sshString(out: ByteArrayOutputStream, bytes: ByteArray) {
        val n = bytes.size
        out.write((n ushr 24) and 0xFF)
        out.write((n ushr 16) and 0xFF)
        out.write((n ushr 8) and 0xFF)
        out.write(n and 0xFF)
        out.write(bytes)
    }

    @Test
    fun `an encrypted openssh key is recognised from its clear header`() {
        // Synthetic container: real header fields, zero bytes where ciphertext would be.
        val publicBlob = ByteArrayOutputStream()
        sshString(publicBlob, "ssh-ed25519".toByteArray())
        sshString(publicBlob, ByteArray(32))
        val out = ByteArrayOutputStream()
        out.write("openssh-key-v1".toByteArray())
        out.write(0)
        sshString(out, "aes256-ctr".toByteArray())
        sshString(out, "bcrypt".toByteArray())
        sshString(out, ByteArray(24))
        out.write(byteArrayOf(0, 0, 0, 1))
        sshString(out, publicBlob.toByteArray())
        sshString(out, ByteArray(64))
        val text = "-----BEGIN OPENSSH PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(out.toByteArray()) +
            "\n-----END OPENSSH PRIVATE KEY-----\n"
        val info = GitVaultSshKeys.inspect(text)
        assertTrue(info.problem, info.ok)
        assertTrue(info.encrypted)
        assertEquals("ED25519", info.type)
        assertEquals(GitVaultSshKeys.fingerprint(publicBlob.toByteArray()), info.fingerprint)
        assertTrue(info.summary(), info.summary().contains("passphrase-protected"))
    }

    @Test
    fun `a pkcs8 rsa key reports its size and a fingerprint`() {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val pair = generator.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"
        val info = GitVaultSshKeys.inspect(pem)
        assertTrue(info.problem, info.ok)
        assertEquals("RSA", info.type)
        assertEquals(2048, info.bits)
        assertFalse(info.encrypted)
        assertTrue(info.publicKeyLine, info.publicKeyLine.startsWith("ssh-rsa AAAAB3NzaC1yc2E"))
        assertEquals(info.fingerprint, GitVaultSshKeys.fingerprintOfPublicLine(info.publicKeyLine))
        // The summary and toString describe the key without reproducing it.
        assertFalse(info.toString().contains("BEGIN"))
    }

    @Test
    fun `things that are not usable private keys get a readable reason`() {
        assertFalse(GitVaultSshKeys.inspect("").ok)
        val public = GitVaultSshKeys.inspect("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIA== me@host")
        assertFalse(public.ok)
        assertTrue(public.problem, public.problem.contains("PUBLIC key"))
        val putty = GitVaultSshKeys.inspect("PuTTY-User-Key-File-3: ssh-ed25519\nEncryption: none\n")
        assertFalse(putty.ok)
        assertTrue(putty.problem, putty.problem.contains("PuTTY"))
        assertFalse(GitVaultSshKeys.inspect("hello world").ok)
        val cut = GitVaultSshKeys.inspect("-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA\n")
        assertFalse(cut.ok)
        assertTrue(cut.problem, cut.problem.contains("cut off"))
        val garbage = GitVaultSshKeys.inspect(
            "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAAAAAA\n-----END OPENSSH PRIVATE KEY-----",
        )
        assertFalse(garbage.ok)
        val encryptedPem = GitVaultSshKeys.inspect(
            "-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-128-CBC,00\n\nAAAA\n" +
                "-----END RSA PRIVATE KEY-----",
        )
        assertTrue(encryptedPem.ok)
        assertTrue(encryptedPem.encrypted)
        assertEquals("RSA", encryptedPem.type)
    }
}
