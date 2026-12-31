package com.openminis.app.tools

import okhttp3.Dns
import okhttp3.Interceptor
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * [T-android-web-fetch] URL and DNS guards for public fetches.
 *
 * Ported from tall-1997/OpenMinis-Linux (GPL-3, same licence family as this
 * repo). Two layers, because either alone is insufficient:
 *
 *  - [blockedReason] inspects the URL the model asked for: scheme, literal host,
 *    and dotted-quad / IPv6 literals. It cannot see a name that RESOLVES to a
 *    private address.
 *  - [publicInternetDns] is installed on the OkHttp client, so every address the
 *    connection actually used is checked — and it is consulted again for each
 *    redirect hop, which is exactly how "public URL that 302s to 169.254.169.254"
 *    (cloud metadata) gets stopped.
 *  - [T-web-m5] [hopGuard] is a network interceptor on the same client: it runs
 *    [blockedReason] and the port rule on EVERY hop's URL before that hop's
 *    request is written. It closes the one gap the DNS layer has — OkHttp does
 *    not ask a custom `Dns` about an IP-literal host, so a redirect straight to
 *    `http://169.254.169.254/` or `http://10.0.0.1/` was only noticed after the
 *    response had come back.
 *
 * This matters because the caller is a language model reading untrusted content:
 * a page can tell it to fetch a cloud-metadata endpoint, and without this the
 * tool would happily hand over instance credentials.
 */
object FetchUrlGuard {

    /** Non-null = refuse before any socket is opened. */
    fun blockedReason(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return "url is required"
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return "invalid URL"
        }
        val scheme = uri.scheme?.lowercase() ?: return "URL must include a scheme"
        if (scheme != "http" && scheme != "https") {
            return "only http/https URLs are allowed"
        }
        val host = uri.host?.lowercase()?.trim('.') ?: return "URL is missing a host"
        if (uri.rawUserInfo != null || uri.rawFragment != null) return "userinfo and fragments are not allowed"
        if (host.isEmpty() || host == "localhost" || host.endsWith(".localhost") ||
            host == "0.0.0.0" || host == "::1" || host == "[::1]" ||
            host == "metadata.google.internal" || host.endsWith(".internal") ||
            host.endsWith(".local")
        ) {
            return "blocked host: $host"
        }
        if (isPrivateOrLoopbackIp(host)) return "blocked private/loopback address: $host"
        // Numeric host forms that are not a dotted quad (2130706433,
        // 127.1, 0x7f000001) are inet_aton spellings of an address, not
        // names; refuse them rather than guess what they resolve to.
        if (isNumericHostForm(host)) return "blocked numeric host form: $host"
        return null
    }

    /** OkHttp DNS that refuses any non-public answer, redirects included. */
    internal fun publicInternetDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = InetAddress.getAllByName(hostname).toList()
            if (resolved.isEmpty() || resolved.any(::isUnsafeAddress)) {
                throw UnknownHostException("Blocked non-public DNS answer for $hostname")
            }
            return resolved
        }
    }

    /**
     * [T-web-m5] Non-null = this hop must not be requested. [blockedReason] on
     * the hop URL (fragment ignored: it is never sent) plus the port rule the
     * fetch tool applies to the final URL, so an odd port is refused before the
     * request rather than after the response.
     *
     * [allowedOrigin] is the one exception to the port rule: a vault entry
     * explicitly bound to that exact origin (scheme + host + port) may be
     * fetched on its bound non-standard port. The exception matches the
     * whole origin, so a redirect to another host or port is judged by the
     * plain rule again (and its sensitive headers are stripped).
     */
    internal fun hopBlockedReason(
        url: String,
        port: Int,
        allowedOrigin: AllowedOrigin? = null,
    ): String? {
        val hash = url.indexOf('#')
        val bare = if (hash >= 0) url.substring(0, hash) else url
        blockedReason(bare)?.let { return it }
        if (port != 80 && port != 443) {
            val uri = runCatching { URI(bare) }.getOrNull()
            val matchesBound = allowedOrigin != null && uri != null &&
                uri.scheme?.lowercase() == allowedOrigin.scheme &&
                normalizeHost(uri.host.orEmpty()) == normalizeHost(allowedOrigin.host) &&
                port == allowedOrigin.port
            if (!matchesBound) return "non-standard port $port"
        }
        return null
    }

    /** An origin a vault entry explicitly pinned, port included. */
    internal data class AllowedOrigin(val scheme: String, val host: String, val port: Int)

    /** Host comparison form: lowercase, no IPv6 brackets, no trailing dot. */
    internal fun normalizeHost(host: String): String =
        host.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')

    // ── manual redirect policy ──────────────────────────────────────────────
    //
    // The fetch client runs with followRedirects=false and asks this pure
    // policy about every 3xx BEFORE opening a socket to the next hop. The
    // old shape (OkHttp follows, network interceptors vet each hop) still
    // TCP/TLS-connected to a redirect target — private/metadata host, odd
    // port — before the guard could refuse it: a connect-scan/timing/SNI
    // oracle into the local network. Deciding here, from the Location
    // header alone, means a refused hop is never connected to at all.

    /** Redirect hops one fetch may follow before it is refused as a loop. */
    internal const val MAX_REDIRECT_HOPS = 10

    internal sealed class RedirectDecision {
        /** Not a redirect we follow; the response is the answer. */
        object NotRedirect : RedirectDecision()

        /**
         * Follow to [url] with [method]; [keepBody] false drops the body
         * (and its Content-Type/Length). [stripHeaders] names credential
         * headers that must not travel to the new origin. [origin] is the
         * new origin in audit-safe form (scheme://host[:port]).
         */
        class Follow(
            val url: String,
            val method: String,
            val keepBody: Boolean,
            val stripHeaders: Set<String>,
            val origin: String,
        ) : RedirectDecision()

        /** Refuse before connecting; [reason] is model/audit readable. */
        class Block(val reason: String, val origin: String) : RedirectDecision()
    }

    /**
     * Decide one redirect hop, pure and unit-tested. [currentUrl] is the
     * URL that was just requested, [location] the raw Location header,
     * [hopsSoFar] how many redirects this fetch already followed,
     * [sensitiveHeaders] the credential header names bound to the FIRST
     * origin, [hasCredential] whether any of them is actually present on
     * the current request (a vault/caller credential is in flight).
     *
     * Rules: 301/302/303/307/308 only; the target is resolved against the
     * current URL, fragment dropped, and judged by [hopBlockedReason]
     * (host rules + port rule + bound-origin exception) before any
     * connect; an https→http downgrade while a credential is in flight is
     * refused outright rather than stripped-and-continued (the bound
     * origin asked for the secret in clear); any other origin change
     * strips the sensitive headers (plus Authorization/Cookie and the
     * caller-set Host/Referer/Origin, which name the old origin) and the
     * fetch continues without them. Method semantics follow browsers /
     * RFC 9110: 303 becomes GET (HEAD stays HEAD) without a body, 301/302
     * turn POST into GET without a body, 307/308 keep method and body —
     * except across origins, where resending the caller's body to a new
     * origin is refused instead (the caller can re-issue it explicitly).
     * A query-only Location keeps the current path (RFC 3986; Java's
     * URI.resolve drops the last segment), and a fragment-only Location
     * is refused rather than re-requesting the same URL with the
     * credential until the hop cap.
     */
    internal fun redirectDecision(
        status: Int,
        method: String,
        currentUrl: String,
        location: String?,
        hopsSoFar: Int,
        sensitiveHeaders: Set<String>,
        hasCredential: Boolean,
        allowedOrigin: AllowedOrigin? = null,
        hasBody: Boolean = false,
    ): RedirectDecision {
        if (status !in intArrayOf(301, 302, 303, 307, 308)) {
            return RedirectDecision.NotRedirect
        }
        val rawLocation = location?.trim().orEmpty()
        if (rawLocation.isEmpty()) return RedirectDecision.NotRedirect
        if (hopsSoFar >= MAX_REDIRECT_HOPS) {
            return RedirectDecision.Block(
                "too many redirects (over $MAX_REDIRECT_HOPS hops)",
                originOf(currentUrl),
            )
        }
        val current = runCatching { URI(currentUrl) }.getOrNull()
            ?: return RedirectDecision.Block("unparseable current URL", "")
        if (rawLocation.startsWith("#")) {
            return RedirectDecision.Block(
                "redirect blocked: fragment-only Location names the same URL",
                originOf(currentUrl),
            )
        }
        // Query-only Location: RFC 3986 keeps the current path and
        // replaces the query. URI.resolve follows RFC 2396 here and
        // drops the last path segment, so build it by hand.
        val resolved = if (rawLocation.startsWith("?")) {
            val query = rawLocation.substring(1).substringBefore('#')
            val base = buildString {
                append(current.scheme.orEmpty()).append("://")
                append(current.rawAuthority.orEmpty())
                append(current.rawPath.orEmpty().ifEmpty { "/" })
                append('?').append(query)
            }
            runCatching { URI(base) }.getOrNull()
        } else {
            runCatching { current.resolve(rawLocation) }.getOrNull()
        } ?: return RedirectDecision.Block("unparseable redirect target", "")
        val scheme = resolved.scheme?.lowercase().orEmpty()
        val host = normalizeHost(resolved.host.orEmpty())
        val port = if (resolved.port > 0) resolved.port
        else if (scheme == "http") 80 else 443
        val origin = originOf(scheme, host, port)
        // Rebuild without fragment/userinfo so nothing downstream has to
        // re-derive what was vetted; hopBlockedReason judges the result.
        // Raw path/query are kept verbatim: decoding %2F to / (or %20 to
        // a space) would silently retarget the hop.
        val shownHost = if (host.contains(':')) "[$host]" else host
        val target = buildString {
            append(scheme).append("://").append(shownHost)
            if (resolved.port > 0) append(':').append(resolved.port)
            append(resolved.rawPath.orEmpty())
            resolved.rawQuery?.let { append('?').append(it) }
        }
        if (runCatching { URI(target) }.isFailure) {
            return RedirectDecision.Block("unparseable redirect target", origin)
        }
        hopBlockedReason(target, port, allowedOrigin)?.let { reason ->
            return RedirectDecision.Block("redirect blocked: $reason", origin)
        }
        val currentScheme = current.scheme?.lowercase().orEmpty()
        val currentHost = normalizeHost(current.host.orEmpty())
        val currentPort = if (current.port > 0) current.port
        else if (currentScheme == "http") 80 else 443
        if (hasCredential && currentScheme == "https" && scheme == "http") {
            return RedirectDecision.Block(
                "redirect blocked: https to http downgrade while a credential is in flight",
                origin,
            )
        }
        val crossOrigin = shouldStripSensitive(
            currentScheme, currentHost, scheme, host,
            originalPort = currentPort, port = port,
        )
        // 307/308 preserve the body; across origins that would hand
        // the caller's payload (which credential stripping does not
        // cover) to a new origin. Refuse before connecting — the
        // caller can re-issue the request to the new origin itself.
        if (crossOrigin && hasBody && (status == 307 || status == 308)) {
            return RedirectDecision.Block(
                "redirect blocked: cross-origin $status would resend " +
                    "the request body to a new origin",
                origin,
            )
        }
        val strip = if (crossOrigin) {
            // Host/Referer/Origin name the OLD origin: a caller-set
            // Host would misroute virtual hosting, and Referer/Origin
            // would tell the new origin where the credential came from.
            sensitiveHeaders + setOf(
                "Authorization", "Cookie", "Proxy-Authorization",
                "Host", "Referer", "Origin",
            )
        } else {
            emptySet()
        }
        val upperMethod = method.uppercase()
        val (nextMethod, keepBody) = when (status) {
            303 -> (if (upperMethod == "HEAD") "HEAD" else "GET") to false
            301, 302 ->
                if (upperMethod == "POST") "GET" to false else upperMethod to true
            else -> upperMethod to true // 307/308 preserve method and body
        }
        return RedirectDecision.Follow(target, nextMethod, keepBody, strip, origin)
    }

    /** Audit-safe origin rendering: scheme://host[:port], IPv6 bracketed. */
    internal fun originOf(scheme: String, host: String, port: Int): String {
        if (scheme.isEmpty() || host.isEmpty()) return ""
        val shown = if (host.contains(':')) "[$host]" else host
        val defaultPort = if (scheme == "http") 80 else 443
        return if (port == defaultPort) "$scheme://$shown" else "$scheme://$shown:$port"
    }

    internal fun originOf(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase().orEmpty()
        val port = if (uri.port > 0) uri.port else if (scheme == "http") 80 else 443
        return originOf(scheme, normalizeHost(uri.host.orEmpty()), port)
    }

    /**
     * Application interceptor: validates the initial URL (host rules,
     * port rule, bound-origin exception) before any socket is opened.
     * Redirect hops are decided by [redirectDecision] before their
     * socket opens too; the network [hopGuard]/[sensitiveHeaderGuard]
     * stay installed as a second line if a future client re-enables
     * automatic following.
     */
    internal fun applicationGuard(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val tag = request.tag(SensitiveHeaders::class.java)
        val reason = hopBlockedReason(
            request.url.toString(), request.url.port, tag?.allowedOrigin,
        )
        if (reason != null) throw IOException("Blocked request: $reason")
        chain.proceed(request)
    }

    /** OkHttp network interceptor applying [hopBlockedReason] to every hop, redirects included. */
    internal fun hopGuard(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val tag = request.tag(SensitiveHeaders::class.java)
        val reason = hopBlockedReason(
            request.url.toString(), request.url.port, tag?.allowedOrigin,
        )
        if (reason != null) throw IOException("Blocked request hop: $reason")
        chain.proceed(request)
    }

    /**
     * Network interceptor that records that the request reached the wire
     * (connection + TLS done, request about to be written). A vault
     * use-once entry is consumed only when this fired; a DNS/connect/TLS
     * failure before it releases the claim instead of losing the entry.
     */
    internal fun dispatchMarkGuard(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        request.tag(SensitiveHeaders::class.java)?.dispatch?.sent = true
        chain.proceed(request)
    }

    /** Set by [dispatchMarkGuard] when the first hop reaches the wire. */
    internal class DispatchMark {
        @Volatile
        var sent: Boolean = false
    }

    /**
     * [audit-p0a] Tag a request carries when some of its headers must only
     * reach the original host: vault-substituted headers (host-bound at
     * substitution time) and caller-supplied credential headers. OkHttp
     * strips only `Authorization` on a cross-host redirect, so a custom
     * `X-Api-Key: vault:<id>` used to be forwarded to the redirect target.
     */
    internal class SensitiveHeaders(
        val scheme: String,
        val host: String,
        /** Effective port of the first hop; -1 when unknown (host-only rule). */
        val port: Int = -1,
        val names: Set<String>,
        /** Vault-bound origin allowed a non-standard port, if any. */
        val allowedOrigin: AllowedOrigin? = null,
        /** Records whether the request actually reached the wire. */
        val dispatch: DispatchMark? = null,
    )

    /**
     * Header names that carry credentials by convention. Underscores
     * normalise to hyphens first, so `api_key` matches like `api-key`;
     * subscription/password/private-key spellings count too. A false
     * positive only strips the header on a cross-origin redirect.
     */
    internal fun isSensitiveHeaderName(name: String): Boolean {
        val n = name.lowercase().replace('_', '-')
        return n == "authorization" || n == "cookie" || n == "proxy-authorization" ||
            n.contains("api-key") || n.contains("apikey") || n.contains("auth") ||
            n.contains("token") || n.contains("secret") || n.contains("credential") ||
            n.contains("subscription") || n.contains("password") ||
            n.contains("passwd") || n.contains("private-key") ||
            n.contains("access-key") || n.contains("session-key")
    }

    /**
     * [audit-p0a] True when this hop must not carry the tagged headers:
     * any origin change from the one they were bound to — a different
     * host, a scheme change (https-to-http downgrade included: the
     * secret would travel in clear), or a different port. Ports of -1
     * (unknown) fall back to the scheme+host rule.
     */
    internal fun shouldStripSensitive(
        originalScheme: String,
        originalHost: String,
        scheme: String,
        host: String,
        originalPort: Int = -1,
        port: Int = -1,
    ): Boolean =
        normalizeHost(host) != normalizeHost(originalHost) ||
            !scheme.equals(originalScheme, ignoreCase = true) ||
            (originalPort >= 0 && port >= 0 && originalPort != port)

    /**
     * Network interceptor: runs on every hop, redirect hops included, and
     * removes the tagged headers before the request is written when
     * [shouldStripSensitive] says this hop is not their host. The fetch
     * continues without them; the credential never leaves its bound host.
     */
    internal fun sensitiveHeaderGuard(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val tag = request.tag(SensitiveHeaders::class.java)
        if (tag == null || tag.names.isEmpty() ||
            !shouldStripSensitive(
                tag.scheme, tag.host, request.url.scheme, request.url.host,
                originalPort = tag.port, port = request.url.port,
            )
        ) {
            chain.proceed(request)
        } else {
            val builder = request.newBuilder()
            for (name in tag.names) builder.removeHeader(name)
            // Belt and braces: the standard credential headers and the
            // old-origin naming headers go too.
            for (name in listOf(
                "Authorization", "Cookie", "Proxy-Authorization",
                "Host", "Referer", "Origin",
            )) {
                builder.removeHeader(name)
            }
            chain.proceed(builder.build())
        }
    }

    /** True for anything that is not a globally routable unicast address. */
    internal fun isUnsafeAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true
        val bytes = address.address.map { it.toInt() and 0xff }
        if (bytes.size == 4) {
            val a = bytes[0]
            val b = bytes[1]
            val c = bytes[2]
            return a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 100 && b in 64..127) ||          // CGNAT
                (a == 168 && b == 63 && c == 129) ||   // AWS metadata
                (a == 169 && b == 254) ||              // link-local + cloud metadata
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 192 && b == 0 && c == 0) ||
                (a == 192 && b == 0 && c == 2) ||
                (a == 198 && b in 18..19) ||           // benchmarking
                (a == 198 && b == 51 && c == 100) ||
                (a == 203 && b == 0 && c == 113)
        }
        if (bytes.size == 16) {
            val first = bytes[0]
            val second = bytes[1]
            val globalUnicast = (first and 0xe0) == 0x20
            val uniqueLocal = (first and 0xfe) == 0xfc
            val documentation = first == 0x20 && second == 0x01 && bytes[2] == 0x0d && bytes[3] == 0xb8
            return !globalUnicast || uniqueLocal || documentation
        }
        return true
    }

    /**
     * True for inet_aton-style numeric hosts that are not a plain dotted
     * quad. A quad with a leading-zero octet ("0177.0.0.1") counts:
     * inet_aton reads it as octal (127.0.0.1) while a decimal parse sees
     * a public 177, so it must never reach a resolver that might
     * canonicalise it differently. Out-of-range octets count too.
     */
    internal fun isNumericHostForm(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]")
        if (h.contains(':')) return false
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }) {
            val plainQuad = parts.all { part ->
                (part.length == 1 || !part.startsWith("0")) &&
                    (part.toIntOrNull() ?: 256) in 0..255
            }
            return !plainQuad // a plain dotted quad; isPrivateOrLoopbackIp judges it
        }
        return parts.all { part ->
            part.isNotEmpty() &&
                (part.all { it.isDigit() } ||
                    (part.startsWith("0x") && part.length > 2 &&
                        part.substring(2).all { it in '0'..'9' || it in 'a'..'f' }))
        }
    }

    private fun isNonPublicIpv4(a: Int, b: Int, c: Int): Boolean =
        a == 0 || a == 10 || a == 127 || a >= 224 ||
            (a == 100 && b in 64..127) ||          // CGNAT
            (a == 168 && b == 63 && c == 129) ||   // AWS metadata
            (a == 169 && b == 254) ||              // link-local + cloud metadata
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 192 && b == 0 && c == 0) ||
            (a == 192 && b == 0 && c == 2) ||
            (a == 198 && b in 18..19) ||           // benchmarking
            (a == 198 && b == 51 && c == 100) ||
            (a == 203 && b == 0 && c == 113)

    /**
     * Literal-host SSRF check: non-public IPv4 ranges, and IPv6 forms
     * that are or embed a non-public address — loopback/unspecified,
     * link-local fe80::/10, unique-local fc00::/7, multicast,
     * documentation, IPv4-mapped/translated/compatible, 6to4, NAT64
     * and Teredo embeddings. A public DNS name that resolves private is
     * the DNS layer's job ([publicInternetDns]), not this one's.
     */
    internal fun isPrivateOrLoopbackIp(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]").lowercase()
        if (h.contains(':')) {
            // An IP literal never triggers a DNS lookup in getByName.
            val bytes = runCatching { InetAddress.getByName(h).address }
                .getOrNull()?.map { it.toInt() and 0xff } ?: return true
            if (bytes.size == 4) return isNonPublicIpv4(bytes[0], bytes[1], bytes[2])
            if (bytes.size != 16) return true
            if (bytes.all { it == 0 }) return true                    // ::
            if (bytes.dropLast(1).all { it == 0 } && bytes[15] == 1) return true // ::1
            if (bytes[0] == 0xfe && (bytes[1] and 0xc0) == 0x80) return true // fe80::/10
            if ((bytes[0] and 0xfe) == 0xfc) return true              // fc00::/7
            if (bytes[0] == 0xff) return true                         // multicast
            if (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x0d &&
                bytes[3] == 0xb8
            ) return true                                             // documentation
            // IPv4-mapped ::ffff:a.b.c.d, translated ::ffff:0:a.b.c.d,
            // compatible ::a.b.c.d: judge the embedded address.
            val mapped = bytes.take(10).all { it == 0 } &&
                bytes[10] == 0xff && bytes[11] == 0xff
            val translated = bytes.take(8).all { it == 0 } &&
                bytes[8] == 0xff && bytes[9] == 0xff && bytes[10] == 0 && bytes[11] == 0
            val compatible = bytes.take(12).all { it == 0 }
            if (mapped || translated || compatible) {
                return isNonPublicIpv4(bytes[12], bytes[13], bytes[14])
            }
            // 6to4 2002:XXXX:XXXX:: embeds the IPv4 in bytes 2..5;
            // NAT64 64:ff9b::/96 in the last four; Teredo 2001:0000::/32
            // is refused as a prefix (its embedded form is XOR-obscured).
            if (bytes[0] == 0x20 && bytes[1] == 0x02) {
                return isNonPublicIpv4(bytes[2], bytes[3], bytes[4])
            }
            if (bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xff &&
                bytes[3] == 0x9b && bytes.subList(4, 12).all { it == 0 }
            ) {
                return isNonPublicIpv4(bytes[12], bytes[13], bytes[14])
            }
            if (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0 && bytes[3] == 0) {
                return true
            }
            // Anything outside global unicast 2000::/3 is not public.
            return (bytes[0] and 0xe0) != 0x20
        }
        val parts = h.split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return isNonPublicIpv4(nums[0], nums[1], nums[2])
    }
}
