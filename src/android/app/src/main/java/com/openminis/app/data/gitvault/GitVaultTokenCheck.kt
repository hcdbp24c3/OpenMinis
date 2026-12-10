package com.openminis.app.data.gitvault

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * [T-coding-m13-vault] The pure half of the per-entry "Test" for HTTPS tokens:
 * which API call proves a token works on which forge, and how to read the answer.
 *
 * Secret handling, which every function here is written around:
 *  - a [GitVaultProbe] describes a request WITHOUT the token; the token is joined
 *    to it only by [authValue], at the moment the transport sends;
 *  - no result type holds the token, and every piece of server text that reaches
 *    a message goes through [scrub], so a server that echoes the credential back
 *    cannot put it on screen;
 *  - transport failures are reported by kind, never by exception message.
 */
enum class GitVaultAuthStyle {
    /** `Authorization: Bearer <token>` (GitHub, GitHub Enterprise). */
    BEARER,

    /** `Authorization: token <token>` (Gitea, Forgejo, Gogs). */
    TOKEN_PREFIX,

    /** `PRIVATE-TOKEN: <token>` (GitLab). */
    PRIVATE_TOKEN,

    /** `Authorization: Basic base64(user:token)` (Bitbucket app password). */
    BASIC,
}

/** One request of a test. Holds no secret. */
data class GitVaultProbe(
    val forge: GitVaultForge,
    val url: String,
    val auth: GitVaultAuthStyle,
)

/** What the transport hands back. Header names are lower-cased by the transport. */
class GitVaultHttpAnswer(
    val code: Int,
    val body: String,
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

enum class GitVaultTransportFailure { TIMEOUT, TLS, DNS, CONNECT, BAD_HOST, CANCELLED, OTHER }

/** Thrown by a transport. Carries only the kind: never a URL, header or message. */
class GitVaultTransportException(val kind: GitVaultTransportFailure) : Exception(kind.name)

/**
 * Sends one GET. [authHeader]/[authValue] are the only place the token travels.
 * Implementations must not log either argument.
 */
fun interface GitVaultTransport {
    fun get(url: String, authHeader: String, authValue: String): GitVaultHttpAnswer
}

/** The outcome of a token test. Never contains the token. */
data class GitVaultTokenCheckResult(
    val ok: Boolean,
    val forge: GitVaultForge,
    /** Account the token belongs to, or "" when unknown. */
    val account: String,
    /** True when the API said which scopes the token has (the list may still be empty). */
    val scopesReported: Boolean,
    val scopes: List<String>,
    /** Expiry in epoch millis, or null when the API reported none. */
    val expiresAtMillis: Long?,
    /** One readable sentence. On failure this is the whole explanation. */
    val message: String,
    /** HTTP status of the deciding answer, or 0 when no answer arrived. */
    val httpCode: Int,
)

object GitVaultTokenCheck {

    /** Warn this many days before a token expires. */
    const val EXPIRY_WARNING_DAYS = 14L

    private const val DAY_MS = 86_400_000L

    // ─── requests ──────────────────────────────────────────────────────────────

    /**
     * The "who am I" probes for [host], in the order to try them. A recognised
     * forge has exactly one. An unrecognised host gets the three self-hosted API
     * shapes in turn; [interpretUser] returns null for "this is not that forge".
     * Empty for Bitbucket without a username (see [run]).
     */
    fun probes(host: String, username: String): List<GitVaultProbe> {
        val h = GitVault.normalizeHost(host)
        return when (GitVaultHosts.forgeFor(h)) {
            GitVaultForge.GITHUB ->
                listOf(GitVaultProbe(GitVaultForge.GITHUB, "https://api.github.com/user", GitVaultAuthStyle.BEARER))
            GitVaultForge.GITLAB ->
                listOf(GitVaultProbe(GitVaultForge.GITLAB, "https://$h/api/v4/user", GitVaultAuthStyle.PRIVATE_TOKEN))
            GitVaultForge.GITEA ->
                listOf(GitVaultProbe(GitVaultForge.GITEA, "https://$h/api/v1/user", GitVaultAuthStyle.TOKEN_PREFIX))
            GitVaultForge.BITBUCKET ->
                if (bitbucketUser(username).isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        GitVaultProbe(GitVaultForge.BITBUCKET, "https://api.bitbucket.org/2.0/user", GitVaultAuthStyle.BASIC),
                    )
                }
            GitVaultForge.UNKNOWN -> listOf(
                GitVaultProbe(GitVaultForge.GITEA, "https://$h/api/v1/user", GitVaultAuthStyle.TOKEN_PREFIX),
                GitVaultProbe(GitVaultForge.GITLAB, "https://$h/api/v4/user", GitVaultAuthStyle.PRIVATE_TOKEN),
                GitVaultProbe(GitVaultForge.GITHUB, "https://$h/api/v3/user", GitVaultAuthStyle.BEARER),
            )
        }
    }

    /** GitLab only: the endpoint that reports the token's own scopes and expiry. */
    fun gitlabSelfProbe(host: String): GitVaultProbe = GitVaultProbe(
        GitVaultForge.GITLAB,
        "https://${GitVault.normalizeHost(host)}/api/v4/personal_access_tokens/self",
        GitVaultAuthStyle.PRIVATE_TOKEN,
    )

    fun authHeader(style: GitVaultAuthStyle): String =
        if (style == GitVaultAuthStyle.PRIVATE_TOKEN) "PRIVATE-TOKEN" else "Authorization"

    /** The header value carrying [token]. The one function that formats a secret for the wire. */
    fun authValue(style: GitVaultAuthStyle, username: String, token: String): String = when (style) {
        GitVaultAuthStyle.BEARER -> "Bearer $token"
        GitVaultAuthStyle.TOKEN_PREFIX -> "token $token"
        GitVaultAuthStyle.PRIVATE_TOKEN -> token
        GitVaultAuthStyle.BASIC -> {
            val raw = "${bitbucketUser(username)}:$token".toByteArray(Charsets.UTF_8)
            "Basic " + java.util.Base64.getEncoder().encodeToString(raw)
        }
    }

    /** `x-token-auth` is git's placeholder user for access tokens, not an account name. */
    private fun bitbucketUser(username: String): String {
        val u = username.trim()
        return if (u.equals("x-token-auth", ignoreCase = true)) "" else u
    }

    // ─── answers ───────────────────────────────────────────────────────────────

    /**
     * Read the "who am I" answer of one probe.
     *
     * Returns null only when [tolerant] is set (host type unknown, several API
     * shapes being tried) and the answer says "no such API here": a 404/405, or a
     * 2xx that is not this forge's user object.
     */
    fun interpretUser(
        probe: GitVaultProbe,
        answer: GitVaultHttpAnswer,
        host: String,
        token: String,
        tolerant: Boolean,
    ): GitVaultTokenCheckResult? {
        val code = answer.code
        val json = parseObject(answer.body)
        if (code in 200..299) {
            val account = accountOf(json)
            if (account.isEmpty()) {
                if (tolerant) return null
                return failure(
                    probe.forge,
                    code,
                    "$host answered $code but not with a ${probe.forge.label} account. Is the host type right?",
                )
            }
            val scopeHeader = answer.header("x-oauth-scopes")
            val scopes = splitScopes(scopeHeader)
            val expiry = parseGithubExpiry(answer.header("github-authentication-token-expiration"))
            return GitVaultTokenCheckResult(
                ok = true,
                forge = probe.forge,
                account = scrub(account, token).take(80),
                scopesReported = scopeHeader != null,
                scopes = scopes,
                expiresAtMillis = expiry,
                message = "Signed in as ${scrub(account, token).take(80)} on ${probe.forge.label}.",
                httpCode = code,
            )
        }
        if (tolerant && (code == 404 || code == 405)) return null
        val detail = serverDetail(json, token)
        val text = when {
            code == 401 ->
                "$host rejected the token (401): it is wrong, revoked or expired."
            code == 403 && answer.header("x-ratelimit-remaining") == "0" ->
                "$host is rate-limiting this address (403). Try again later."
            code == 403 ->
                "$host refused the token (403): it may lack permission, need SSO authorisation, or the account is blocked."
            code == 404 ->
                "$host has no ${probe.forge.label} API at the expected path (404)."
            code == 429 ->
                "$host is rate-limiting requests (429). Try again later."
            code in 300..399 ->
                "$host redirected the API call ($code), usually to a sign-in page. The token was not sent on."
            code in 500..599 ->
                "$host had a server error ($code). Try again later."
            else -> "$host answered $code."
        }
        return failure(probe.forge, code, if (detail.isEmpty()) text else "$text Server said: $detail")
    }

    /**
     * Fold GitLab's `/personal_access_tokens/self` answer into a successful
     * result. Any answer that is not a 2xx token object leaves [base] unchanged:
     * older GitLab versions and non-personal tokens do not have the endpoint, and
     * that must not turn a working token into a failure.
     */
    fun mergeGitlabSelf(base: GitVaultTokenCheckResult, answer: GitVaultHttpAnswer): GitVaultTokenCheckResult {
        if (answer.code !in 200..299) return base
        val json = parseObject(answer.body) ?: return base
        val array = json.optJSONArray("scopes")
        val scopes = mutableListOf<String>()
        if (array != null) {
            for (i in 0 until array.length()) {
                val s = array.optString(i, "").trim()
                if (s.isNotEmpty()) scopes += s.take(60)
            }
        }
        val expiry = parseDateOnly(if (json.isNull("expires_at")) null else json.optString("expires_at", ""))
        val revoked = json.optBoolean("revoked", false) || (json.has("active") && !json.optBoolean("active", true))
        if (revoked) {
            return base.copy(
                ok = false,
                scopesReported = array != null,
                scopes = scopes,
                expiresAtMillis = expiry,
                message = "GitLab reports this token as revoked or inactive.",
            )
        }
        return base.copy(scopesReported = array != null, scopes = scopes, expiresAtMillis = expiry)
    }

    fun transportMessage(kind: GitVaultTransportFailure, host: String): String = when (kind) {
        GitVaultTransportFailure.TIMEOUT -> "$host did not answer in time. Check the connection, proxy or host name."
        GitVaultTransportFailure.TLS ->
            "Could not make a secure (TLS) connection to $host: its certificate was not accepted, or it does not speak HTTPS."
        GitVaultTransportFailure.DNS -> "The name $host could not be resolved. Check the spelling and the connection."
        GitVaultTransportFailure.CONNECT -> "Could not connect to $host (connection refused or unreachable)."
        GitVaultTransportFailure.BAD_HOST -> "\"$host\" is not a host name that can be called."
        GitVaultTransportFailure.CANCELLED -> "Test cancelled."
        GitVaultTransportFailure.OTHER -> "The connection to $host failed."
    }

    // ─── the whole test ────────────────────────────────────────────────────────

    /**
     * Run the test for one token against [host]. Blocking: call it off the main
     * thread. [transport] is the only thing that touches the network, so tests
     * drive this with a fake.
     */
    fun run(host: String, username: String, token: String, transport: GitVaultTransport): GitVaultTokenCheckResult {
        val h = GitVault.normalizeHost(host)
        val forge = GitVaultHosts.forgeFor(h)
        if (token.isEmpty()) return failure(forge, 0, "There is no token to test yet.")
        if (h.isEmpty() || h.contains('*')) {
            return failure(forge, 0, "A wildcard entry has no single host to call. Test an exact-host entry instead.")
        }
        val list = probes(h, username)
        if (list.isEmpty()) {
            return failure(
                forge,
                0,
                "Bitbucket can only be tested with an app password: fill in the account username. " +
                    "Repository and workspace access tokens cannot be checked from here.",
            )
        }
        val tolerant = list.size > 1
        try {
            for (probe in list) {
                val answer = transport.get(probe.url, authHeader(probe.auth), authValue(probe.auth, username, token))
                val result = interpretUser(probe, answer, h, token, tolerant) ?: continue
                if (!result.ok || result.forge != GitVaultForge.GITLAB) return result
                val self = gitlabSelfProbe(h)
                val selfAnswer = try {
                    transport.get(self.url, authHeader(self.auth), authValue(self.auth, username, token))
                } catch (e: GitVaultTransportException) {
                    if (e.kind == GitVaultTransportFailure.CANCELLED) throw e
                    return result
                }
                return mergeGitlabSelf(result, selfAnswer)
            }
        } catch (e: GitVaultTransportException) {
            return failure(forge, 0, transportMessage(e.kind, h))
        }
        return failure(
            GitVaultForge.UNKNOWN,
            0,
            "Could not tell what kind of git host $h is: it answered none of the Gitea/Forgejo, GitLab or " +
                "GitHub Enterprise API paths over HTTPS.",
        )
    }

    /**
     * The result as lines for the editor. A success lists account, scopes and
     * expiry; a failure is its message alone.
     */
    fun details(result: GitVaultTokenCheckResult, nowMillis: Long): String {
        if (!result.ok) return result.message
        val lines = mutableListOf(result.message)
        lines += when {
            !result.scopesReported -> "Scopes: not reported by this host (fine-grained tokens are not listed either)."
            result.scopes.isEmpty() -> "Scopes: none (public access only)."
            else -> "Scopes: " + result.scopes.joinToString(", ")
        }
        val expiry = expiryLabel(result.expiresAtMillis, nowMillis)
        lines += if (expiry.isEmpty()) "Expiry: none reported." else "Expiry: $expiry (${dateUtc(result.expiresAtMillis ?: 0L)} UTC)."
        return lines.joinToString("\n")
    }

    private fun failure(forge: GitVaultForge, code: Int, message: String) = GitVaultTokenCheckResult(
        ok = false,
        forge = forge,
        account = "",
        scopesReported = false,
        scopes = emptyList(),
        expiresAtMillis = null,
        message = message,
        httpCode = code,
    )

    // ─── parsing helpers ───────────────────────────────────────────────────────

    private fun parseObject(body: String): JSONObject? {
        val t = body.trim()
        if (!t.startsWith("{")) return null
        return try {
            JSONObject(t)
        } catch (_: Exception) {
            null
        }
    }

    /** GitHub and Gitea say `login`, GitLab and Bitbucket say `username`. */
    private fun accountOf(json: JSONObject?): String {
        if (json == null) return ""
        for (key in listOf("login", "username")) {
            if (json.has(key) && !json.isNull(key)) {
                val v = json.optString(key, "").trim()
                if (v.isNotEmpty()) return v
            }
        }
        return ""
    }

    private fun serverDetail(json: JSONObject?, token: String): String {
        if (json == null) return ""
        for (key in listOf("message", "error_description", "error")) {
            if (json.has(key) && !json.isNull(key)) {
                val v = json.opt(key)
                if (v is String && v.isNotBlank()) return scrub(v.trim(), token).take(200)
            }
        }
        return ""
    }

    /** `repo, read:org` → [repo, read:org]. Null or blank → empty. */
    fun splitScopes(header: String?): List<String> {
        if (header == null) return emptyList()
        return header.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.take(60) }
    }

    /** Remove every occurrence of [secret] (and of its halves, for long secrets) from [text]. */
    fun scrub(text: String, secret: String): String {
        if (secret.length < 4) return text
        var out = text.replace(secret, "***")
        if (secret.length >= 16) {
            val half = secret.length / 2
            out = out.replace(secret.substring(0, half), "***").replace(secret.substring(half), "***")
        }
        return out
    }

    // ─── expiry maths ──────────────────────────────────────────────────────────

    private val githubExpiryUtc: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val githubExpiryOffset: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xx")

    /**
     * GitHub's `github-authentication-token-expiration` header, e.g.
     * `2026-03-05 08:00:00 UTC` or `2026-03-05 08:00:00 +0000`. Null when absent
     * or in a form this does not know (never a guess).
     */
    fun parseGithubExpiry(header: String?): Long? {
        val v = header?.trim().orEmpty()
        if (v.isEmpty()) return null
        if (v.endsWith(" UTC")) {
            return try {
                LocalDateTime.parse(v.removeSuffix(" UTC"), githubExpiryUtc).toInstant(ZoneOffset.UTC).toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
        return try {
            OffsetDateTime.parse(v, githubExpiryOffset).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    /** GitLab's `expires_at`, a date such as `2026-12-31`: the token stops working at 00:00 UTC that day. */
    fun parseDateOnly(value: String?): Long? {
        val v = value?.trim().orEmpty()
        if (v.isEmpty() || v == "null") return null
        return try {
            LocalDate.parse(v.take(10)).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    enum class ExpiryState { NONE, OK, SOON, EXPIRED }

    fun expiryState(expiresAtMillis: Long?, nowMillis: Long): ExpiryState {
        if (expiresAtMillis == null) return ExpiryState.NONE
        return when {
            expiresAtMillis <= nowMillis -> ExpiryState.EXPIRED
            expiresAtMillis - nowMillis <= EXPIRY_WARNING_DAYS * DAY_MS -> ExpiryState.SOON
            else -> ExpiryState.OK
        }
    }

    /** "expired 3 days ago", "expires today", "expires in 5 days", "expires 2027-01-31"; "" for no expiry. */
    fun expiryLabel(expiresAtMillis: Long?, nowMillis: Long): String {
        if (expiresAtMillis == null) return ""
        val diff = expiresAtMillis - nowMillis
        return when (expiryState(expiresAtMillis, nowMillis)) {
            ExpiryState.NONE -> ""
            ExpiryState.EXPIRED -> {
                val days = (-diff) / DAY_MS
                if (days <= 0L) "expired today" else if (days == 1L) "expired 1 day ago" else "expired $days days ago"
            }
            ExpiryState.SOON -> {
                val days = diff / DAY_MS
                if (days <= 0L) "expires today" else if (days == 1L) "expires in 1 day" else "expires in $days days"
            }
            ExpiryState.OK -> "expires " + dateUtc(expiresAtMillis)
        }
    }

    fun dateUtc(millis: Long): String =
        Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate().toString()

    /** "just now", "5 min ago", "3 h ago", "2 d ago", then the date. */
    fun agoLabel(atMillis: Long, nowMillis: Long): String {
        val diff = nowMillis - atMillis
        return when {
            diff < 60_000L -> "just now"
            diff < 3_600_000L -> "${diff / 60_000L} min ago"
            diff < DAY_MS -> "${diff / 3_600_000L} h ago"
            diff < 30L * DAY_MS -> "${diff / DAY_MS} d ago"
            else -> "on " + dateUtc(atMillis)
        }
    }
}
