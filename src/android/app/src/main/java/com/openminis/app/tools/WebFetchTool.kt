package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * [T-android-web-fetch] Fetch a URL and return its content, formatted for a model
 * to read — the tool that replaces "curl through the terminal" and "open it in the
 * browser and copy the text".
 *
 * Ported from tall-1997/OpenMinis-Linux (GPL-3, same licence family as this repo)
 * where it is a plain GET + regex text extraction, then extended to what the two
 * manual routes were actually being used for:
 *
 *  - **headers** — API calls, auth tokens, `Accept-Language`, a site-specific
 *    `Referer`. Parsed from a JSON object or from `Key: value` lines.
 *  - **method / body** — POST (and HEAD) with an optional content type, so a
 *    documented JSON endpoint can be queried directly instead of via curl.
 *  - **JavaScript** — `render: true` drives the real browser engine (the same one
 *    `browser_use` uses) so a client-rendered page yields its actual content, with
 *    a settle delay; when the engine is unavailable the call still returns the
 *    plain HTML rather than failing.
 *  - **format** — `text` (readable), `markdown` (structure kept, links absolute),
 *    `html` (raw) or `json` (pretty-printed).
 *
 * [T-web-m5] additions, all optional so an existing call behaves as before:
 *
 *  - **main-content Markdown** — `format: markdown` goes through [HtmlMarkdown]:
 *    navigation, sidebars, cookie banners and footers are dropped and tables,
 *    nested lists and code languages survive. `extract: full` keeps the whole
 *    page; `extract: main` applies the same detection to `format: text`.
 *  - **paging** — `offset` continues a long page where the previous window
 *    ended ([WebPaging]); the converted page is kept in a small in-memory
 *    cache ([WebCache]) so the next window does not download it again.
 *  - **retry** — GET/HEAD are retried (bounded) on 429/502/503/504
 *    ([HttpRetryPolicy]).
 *  - **clear refusals** — binary content is refused with its type and size
 *    instead of being decoded into noise; guard blocks, timeouts and DNS
 *    failures say which one happened.
 *
 * Everything is bounded: SSRF via [FetchUrlGuard] (the URL, the address every
 * hop resolves to, and every redirect hop before its request is written),
 * response size, and an explicit output window, because a model that cannot
 * see the cut will quote it as if it were the whole page.
 */
object WebFetchTool {
    const val NAME = "web_fetch"
    private const val DEFAULT_MAX_CHARS = 8_000
    private const val HARD_MAX_CHARS = 32_000

    /** Absolute ceiling before extraction: what we are willing to hold in memory. */
    private const val MAX_BODY_BYTES = 2_000_000

    private const val CACHE_TTL_MS = 10L * 60L * 1000L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // [T-android-web-fetch] The DNS guard, not just the URL check: it sees
            // the address actually connected to, and runs again for each redirect.
            .dns(FetchUrlGuard.publicInternetDns())
            // Validate the initial URL before any socket is opened
            // (host rules, port rule, vault bound-origin exception).
            .addInterceptor(FetchUrlGuard.applicationGuard())
            // Second line only: redirects are followed MANUALLY
            // (followRedirects=false below) so FetchUrlGuard.redirectDecision
            // vets every hop — host rules, port rule, bound origin,
            // credential strip, https downgrade — BEFORE a socket to that
            // hop opens. These network interceptors re-check each hop that
            // does go out, in case automatic following ever returns.
            .addNetworkInterceptor(FetchUrlGuard.hopGuard())
            .addNetworkInterceptor(FetchUrlGuard.sensitiveHeaderGuard())
            // Record that the request reached the wire, so a vault
            // use-once entry is consumed only when actually sent.
            .addNetworkInterceptor(FetchUrlGuard.dispatchMarkGuard())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** Converted pages, so `offset` windows and `fetch_top` excerpts share one download. */
    private val pageCache: WebCache<LoadedPage> = WebCache(
        maxEntries = 12,
        maxWeight = 3_000_000L,
        ttlMs = CACHE_TTL_MS,
        sizeOf = { it.content.length.toLong() },
    )

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Fetch a public http(s) URL and return its content as readable text " +
            "(or markdown, raw HTML, or pretty JSON). PREFERRED tool for reading a known URL: " +
            "use web_search first to find URLs, then this instead of shelling out to curl via " +
            "shell_execute or opening the page in browser_use. Supports custom " +
            "request headers, POST bodies, and `render: true` to run the page's JavaScript in the " +
            "real browser engine — use that only when the plain fetch returns an app shell or empty " +
            "content, since it is much slower. Private/loopback/metadata hosts are blocked. " +
            "For articles and docs prefer `format: markdown`: it keeps only the main content " +
            "(no navigation, sidebars or footers) with headings, lists, links, code and tables. " +
            "Long pages come in windows: when the output ends with `offset=N`, call again with " +
            "the same url and that offset to read on. If a plain GET returns a JavaScript shell, a " +
            "bot-wall (403) or a PDF, the tool automatically escalates to a public reader service " +
            "(Jina Reader / Parallel fetch, Settings → Web search can disable it) and says so in the " +
            "output; that never happens for POST, custom headers, or private hosts.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 5-10 word summary shown to the user (e.g. 'Fetch FastAPI changelog'). Use the same language as the user.",
            ),
            "url" to AgentToolParam("string", "Absolute http or https URL."),
            "method" to AgentToolParam(
                "string",
                "HTTP method (default GET). Use POST with `body` for documented JSON endpoints, or HEAD to check existence/headers cheaply.",
                enumValues = listOf("GET", "POST", "HEAD"),
            ),
            "headers" to AgentToolParam(
                "string",
                "Extra request headers, as a JSON object ({\"X-Api-Key\":\"…\"}) or as `Name: value` lines. Use this for Accept, Accept-Language, Referer. For a credential, put a secure-vault reference instead of the value — {\"Authorization\":\"Bearer vault:<id>\"} from vault_request/vault_list; the app substitutes it for that origin only and you never see it. Never paste a literal secret here.",
            ),
            "body" to AgentToolParam("string", "Request body for POST."),
            "content_type" to AgentToolParam("string", "Content-Type for `body` (default application/json)."),
            "format" to AgentToolParam(
                "string",
                "How to return the content: text (default, readable), markdown (main content with headings/links/lists/code/tables), html (raw), json (pretty-printed when it parses).",
                enumValues = listOf("text", "markdown", "html", "json"),
            ),
            "extract" to AgentToolParam(
                "string",
                "HTML pages only. main = keep the main content and drop navigation/sidebars/footers; full = the whole page. Default (auto): main for format=markdown, full for format=text.",
                enumValues = listOf("auto", "main", "full"),
            ),
            "max_chars" to AgentToolParam(
                "integer",
                "Maximum characters to return (default 8000, maximum 32000). The output says when it was cut.",
            ),
            "offset" to AgentToolParam(
                "integer",
                "Character offset to start from (default 0). Use the offset=N printed at the end of a previous window, with the same url, format and extract, to continue a long page.",
            ),
            "render" to AgentToolParam(
                "boolean",
                "Run the page in the browser engine so its JavaScript executes before extraction. Slower (a real page load plus `wait_ms`), and it loads the page from your device, so use it for client-rendered sites only.",
            ),
            "wait_ms" to AgentToolParam("integer", "render only: how long to let the page settle after load (default 1500)."),
            "timeout_seconds" to AgentToolParam("integer", "Request timeout in seconds (default 45, maximum 120)."),
        ),
        required = listOf("tool_title", "url"),
        propertyOrdering = listOf("tool_title", "url", "method", "headers", "body", "format", "render"),
    )

    /** One fetched and converted page: what a window is cut from. */
    internal data class LoadedPage(
        val finalUrl: String,
        val status: Int,
        val statusMessage: String,
        val contentType: String,
        val byteCount: Int,
        val capped: Boolean,
        /** The full converted content, before any window is applied. */
        val content: String,
        /** Human-readable note about extraction, or empty. */
        val note: String,
        /** Title / published / author when the page declares them, else empty. */
        val metadata: String = "",
    )

    internal sealed class LoadResult {
        /** [dispatched]: the request reached the wire (see FetchUrlGuard.DispatchMark). */
        class Ok(val page: LoadedPage, val dispatched: Boolean = false) : LoadResult()

        /**
         * [httpCode] when the server answered; [readerWorthTrying] for the
         * failures a reader service can plausibly get past (bot wall, PDF).
         * [dispatched] distinguishes "sent and refused" from "never sent"
         * (DNS/connect/TLS/guard), which decides use-once consumption.
         */
        class Fail(
            val message: String,
            val httpCode: Int? = null,
            val readerWorthTrying: Boolean = false,
            val dispatched: Boolean = false,
        ) : LoadResult()
    }

    /**
     * @param render supplied by the caller when the browser engine is available:
     *   `(url, waitMs, wantHtml) -> rendered content`, or null when it is not.
     */
    suspend fun execute(
        argsJson: String,
        context: Context? = null,
        render: (suspend (url: String, waitMs: Int, wantHtml: Boolean) -> String?)? = null,
        // [T-secure-vault] For vault-header approval: which conversation is
        // asking, and whether it may ask at all.
        sessionId: String? = null,
        isSubAgent: Boolean = false,
        // False in a headless/scheduled run: vault headers are refused,
        // matching the vault_request gate.
        userPresent: Boolean = true,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return ToolExecutionResult("Error: arguments were not a JSON object", false, toolTitle = NAME)
        }
        val toolTitle = args.optString("tool_title", NAME)
        // A fragment never reaches the server; dropping it here lets a link
        // copied with `#section` work instead of being refused by the guard.
        val url = stripFragment(args.optString("url", "").trim())

        FetchUrlGuard.blockedReason(url)?.let {
            return ToolExecutionResult(guardMessage(url, it), false, toolTitle = toolTitle)
        }

        val method = args.optString("method", "GET").uppercase().ifBlank { "GET" }
        val format = args.optString("format", "text").lowercase().ifBlank { "text" }
        val extract = normalizeExtract(args.optString("extract", "auto"))
        val maxChars = args.optInt("max_chars", DEFAULT_MAX_CHARS).coerceIn(200, HARD_MAX_CHARS)
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val wantHtml = format == "html"
        val rawHeaders = parseHeaders(args.optString("headers", ""))
        val body = args.optString("body", "")
        val contentType = args.optString("content_type", "application/json")
        val timeoutSeconds = args.optInt("timeout_seconds", 45).coerceIn(5, 120)
        // [T-secure-vault] Substitute vault references app-side, bound to
        // this URL's host. The cache key and every log line keep the
        // reference form; a credentialed page is never cached or rendered
        // (the browser path would not send the header anyway).
        val usesVault = VaultTools.headersUseVault(rawHeaders)
        val headers: Map<String, String>
        var vaultResolution: VaultTools.FetchResolution? = null
        if (usesVault) {
            if (context == null) {
                return ToolExecutionResult(
                    "Error: vault headers need the app context; this call cannot resolve them.",
                    false, toolTitle = toolTitle,
                )
            }
            val target = com.openminis.app.data.vault.VaultOrigin.ofUrl(url)
                ?: return ToolExecutionResult(
                    "Error: vault headers need an http(s) URL with a host.",
                    false, toolTitle = toolTitle,
                )
            val resolution = VaultTools.resolveFetchHeaders(
                context, sessionId, rawHeaders, target, isSubAgent,
                userPresent = userPresent,
                method = method,
                path = runCatching { java.net.URI(url).path.orEmpty() }.getOrDefault(""),
            )
            if (resolution.error != null || resolution.headers == null) {
                return ToolExecutionResult(
                    resolution.error ?: "Error: vault use refused.",
                    false, toolTitle = toolTitle,
                )
            }
            headers = resolution.headers
            vaultResolution = resolution
        } else {
            headers = rawHeaders
        }
        val wantRender = args.optBoolean("render", false) && render != null && !usesVault
        val cacheable = method == "GET" && !usesVault
        val cacheKey = cacheKey(url, format, extract, rawHeaders, wantRender)

        // [T-web-m5] A continuation (offset > 0) reads the page the previous
        // window was cut from. A first read (offset 0) always goes to the
        // network: a status endpoint polled twice must not answer from memory.
        if (cacheable && offset > 0) {
            val hit = pageCache.get(cacheKey)
            if (hit != null) {
                return pageResult(hit.value, offset, maxChars, toolTitle, cachedAgeMs = hit.ageMs)
            }
        }

        // [T-android-web-fetch] JavaScript first when asked for, but never as a
        // hard dependency: if the engine is missing or the load fails we fall
        // through to the plain request, because a degraded answer beats no answer.
        if (wantRender && render != null) {
            val waitMs = args.optInt("wait_ms", 1500).coerceIn(0, 15_000)
            // Markdown needs the markup too: converting the engine's flat text
            // would lose every heading and link.
            val needMarkup = wantHtml || format == "markdown" || extract == "main"
            val rendered = try {
                render(url, waitMs, needMarkup)
            } catch (e: Exception) {
                null
            }
            if (!rendered.isNullOrBlank()) {
                val looksLikeMarkup = rendered.contains('<') && rendered.contains('>')
                var note = "Rendered with JavaScript (${waitMs}ms settle)."
                val content: String = when {
                    wantHtml || !looksLikeMarkup -> rendered
                    else -> {
                        val converted = convertHtml(rendered, url, format, extract)
                        if (converted.second.isNotEmpty()) note += " " + converted.second
                        converted.first
                    }
                }
                val page = LoadedPage(
                    finalUrl = url,
                    status = 200,
                    statusMessage = "",
                    contentType = "",
                    byteCount = rendered.length,
                    capped = false,
                    content = content.trim(),
                    note = note,
                )
                if (cacheable) pageCache.put(cacheKey, page)
                return pageResult(page, offset, maxChars, toolTitle, cachedAgeMs = null, rendered = true)
            }
        }

        // [audit-p0a] Headers that must not follow a redirect off this
        // host: vault-substituted ones, plus credential-named custom ones.
        val sensitiveHeaders = VaultTools.vaultHeaderNames(rawHeaders) +
            rawHeaders.keys.filter { FetchUrlGuard.isSensitiveHeaderName(it) }
        val result = load(
            url, method, headers, body, contentType, format, extract, timeoutSeconds,
            // A vault header is never retried blind: one dispatch per
            // approved use, so a use-once credential cannot be sent
            // three times by the 429/5xx retry loop.
            retries = !usesVault,
            sensitiveHeaders = sensitiveHeaders,
            allowedOrigin = vaultResolution?.allowedOrigin?.let {
                FetchUrlGuard.AllowedOrigin(it.scheme, it.host, it.port)
            },
            // Audit trail for redirect handling: a credential stripped
            // at an origin change, or a hop refused before connecting.
            onRedirectEvent = if (context != null && vaultResolution != null) {
                { result, origin ->
                    val store = com.openminis.app.data.vault.SecureVault.store(context)
                    vaultResolution.uses.forEach { use ->
                        store.recordAudit(
                            event = "redirect", entry = use.entry, scope = "fetch",
                            result = result, approvalMode = use.approvalMode,
                            target = origin,
                        )
                    }
                }
            } else {
                null
            },
        )
        // [T-secure-vault] Settle the vault uses by whether the secret
        // actually went out: dispatched consumes a use-once entry, a
        // failure before the wire (DNS/TLS/guard) releases its claim.
        if (context != null && vaultResolution != null && vaultResolution.uses.isNotEmpty()) {
            val store = com.openminis.app.data.vault.SecureVault.store(context)
            val dispatched = when (result) {
                is LoadResult.Ok -> result.dispatched
                is LoadResult.Fail -> result.dispatched
            }
            vaultResolution.uses.forEach { use ->
                if (dispatched) {
                    com.openminis.app.agent.vault.VaultRequestCenter.markDispatched(store, use)
                } else {
                    com.openminis.app.agent.vault.VaultRequestCenter.releaseUndispatched(store, use)
                }
            }
        }
        val readerEnabled = context?.let { WebSearchSettings.readerFallbackEnabled(it) } ?: true
        val eligible = readerEligible(
            url = url, method = method, headers = rawHeaders, body = body,
            format = format, rendered = wantRender, enabled = readerEnabled,
        )
        return when (result) {
            is LoadResult.Fail -> {
                val readerPage = if (eligible && result.readerWorthTrying) readerFetch(url) else null
                if (readerPage != null) {
                    if (cacheable) pageCache.put(cacheKey, readerPage)
                    pageResult(readerPage, offset, maxChars, toolTitle, cachedAgeMs = null)
                } else {
                    val tried = if (eligible && result.readerWorthTrying) {
                        "\nReader fallback (Jina/Parallel) was also tried and returned nothing usable."
                    } else {
                        ""
                    }
                    ToolExecutionResult(
                        result.message + tried + "\n" + failureTaxonomy(result.httpCode, result.message),
                        false,
                        toolTitle = toolTitle,
                    )
                }
            }
            is LoadResult.Ok -> {
                // A shell page (near-empty main content) is escalated; the
                // reader answer only replaces it when it actually has more.
                val page = if (eligible && looksLikeShell(result.page.content)) {
                    val readerPage = readerFetch(url)
                    if (readerPage != null && readerPage.content.length > result.page.content.length) {
                        readerPage
                    } else {
                        result.page
                    }
                } else {
                    result.page
                }
                if (cacheable) pageCache.put(cacheKey, page)
                pageResult(page, offset, maxChars, toolTitle, cachedAgeMs = null)
            }
        }
    }

    /**
     * Whether [url] may be handed to a public reader service. Only a bare
     * public GET: never POST/custom headers/body (they can carry credentials
     * the reader must not see), never a private host, never a URL whose query
     * looks credentialed, and only for readable formats (raw HTML/JSON callers
     * want the origin's bytes, not a reader's rendering).
     */
    internal fun readerEligible(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String,
        format: String,
        rendered: Boolean,
        enabled: Boolean,
    ): Boolean {
        if (!enabled || rendered) return false
        if (!method.equals("GET", ignoreCase = true)) return false
        if (headers.isNotEmpty() || body.isNotEmpty()) return false
        if (format != "text" && format != "markdown") return false
        if (FetchUrlGuard.blockedReason(url) != null) return false
        val query = url.substringAfter('?', "")
        if (Regex("(?i)(^|&)(token|api[_-]?key|access[_-]?token|auth|password|secret|signature|sig)=") 
                .containsMatchIn(query)
        ) {
            return false
        }
        return true
    }

    /** Near-empty main content: a JS app shell, a consent wall, or a stub. */
    internal fun looksLikeShell(content: String): Boolean = content.trim().length < 300

    /** Retryable or not, in one line the model can act on. */
    internal fun failureTaxonomy(httpCode: Int?, message: String): String {
        val retryable = when {
            httpCode == 429 || httpCode == 503 || httpCode == 502 || httpCode == 504 -> true
            httpCode != null -> false
            message.contains("timed out") || message.contains("connection refused") ||
                message.contains("unreachable") -> true
            else -> false
        }
        return if (retryable) {
            "Retryable: yes — this describes the moment, not the URL; retry later or use another source."
        } else {
            "Retryable: no — retrying the same request will not help; change the URL, headers or source."
        }
    }

    /**
     * The reader chain: Jina Reader, then Parallel's keyless MCP fetch.
     * Public URLs only (checked by [readerEligible] before this is called);
     * each step is time-boxed and the whole chain has one deadline. Returns
     * null when neither produced usable text.
     */
    internal fun readerFetch(url: String): LoadedPage? {
        val deadline = System.currentTimeMillis() + READER_DEADLINE_MS
        readerViaJina(url, deadline)?.let { return it }
        if (System.currentTimeMillis() > deadline) return null
        return readerViaParallel(url, deadline)
    }

    private const val READER_DEADLINE_MS = 25_000L
    private const val READER_TIMEOUT_SECONDS = 15L

    private fun readerClient(): OkHttpClient = client.newBuilder()
        .callTimeout(READER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private fun readerViaJina(url: String, deadlineMs: Long): LoadedPage? {
        return try {
            val request = Request.Builder()
                .url("https://r.jina.ai/" + url)
                .header("User-Agent", "OpenMinis-Android")
                .header("Accept", "text/plain, text/markdown")
                .get()
                .build()
            executeFollowingRedirects(
                readerClient(), request,
                sensitiveHeaders = request.headers.names()
                    .filter { FetchUrlGuard.isSensitiveHeaderName(it) }.toSet(),
                // The reader chain's one deadline covers every hop,
                // not READER_TIMEOUT_SECONDS per hop.
                deadlineMs = minOf(
                    deadlineMs,
                    System.currentTimeMillis() + READER_TIMEOUT_SECONDS * 1000,
                ),
            ).use { response ->
                if (!response.isSuccessful) return null
                val bytes = HttpBodyReader.readCapped(response.body, MAX_BODY_BYTES)
                val raw = String(bytes, Charsets.UTF_8)
                val parsed = parseJinaReader(raw) ?: return null
                LoadedPage(
                    finalUrl = url,
                    status = 200,
                    statusMessage = "",
                    contentType = "text/markdown (reader)",
                    byteCount = bytes.size,
                    capped = bytes.size >= MAX_BODY_BYTES,
                    content = parsed.second.trim(),
                    note = "Reader fallback: direct fetch was a shell/bot-wall/PDF, so this text " +
                        "came from Jina Reader (r.jina.ai), not the origin.",
                    metadata = parsed.first,
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readerViaParallel(url: String, deadlineMs: Long): LoadedPage? {
        return try {
            val payload = WebSearchAuto.mcpRequest(
                "web_fetch",
                JSONObject()
                    .put("urls", JSONArray().put(url))
                    .put("full_content", true),
            )
            val request = Request.Builder()
                .url("https://mcp.parallel.ai/mcp")
                .header("User-Agent", "OpenMinis-Android")
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            executeFollowingRedirects(
                readerClient(), request,
                sensitiveHeaders = request.headers.names()
                    .filter { FetchUrlGuard.isSensitiveHeaderName(it) }.toSet(),
                deadlineMs = minOf(
                    deadlineMs,
                    System.currentTimeMillis() + READER_TIMEOUT_SECONDS * 1000,
                ),
            ).use { response ->
                if (!response.isSuccessful) return null
                val bytes = HttpBodyReader.readCapped(response.body, MAX_BODY_BYTES)
                val answer = WebSearchAuto.parseMcp(String(bytes, Charsets.UTF_8))
                if (answer.error != null) return null
                val parsed = parseParallelFetch(answer.text) ?: return null
                LoadedPage(
                    finalUrl = url,
                    status = 200,
                    statusMessage = "",
                    contentType = "text/markdown (reader)",
                    byteCount = bytes.size,
                    capped = bytes.size >= MAX_BODY_BYTES,
                    content = parsed.second.trim(),
                    note = "Reader fallback: direct fetch was a shell/bot-wall/PDF, so this text " +
                        "came from Parallel fetch (mcp.parallel.ai), not the origin.",
                    metadata = parsed.first,
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Jina Reader's envelope: `Title:` / `URL Source:` / `Published Time:` / `Markdown Content:`. */
    internal fun parseJinaReader(raw: String): Pair<String, String>? {
        val marker = "Markdown Content:"
        val idx = raw.indexOf(marker)
        val head = if (idx >= 0) raw.substring(0, idx) else ""
        val content = (if (idx >= 0) raw.substring(idx + marker.length) else raw).trim()
        if (content.length < 80) return null
        val meta = ArrayList<String>()
        for (line in head.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("Title:") || t.startsWith("Published Time:")) meta += t
        }
        return Pair(meta.joinToString(" · "), content)
    }

    /** Parallel fetch MCP text: JSON `{results:[{url,title,excerpts:[…]}]}`. */
    internal fun parseParallelFetch(text: String): Pair<String, String>? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val results = JSONObject(trimmed).optJSONArray("results") ?: return null
            val first = results.optJSONObject(0) ?: return null
            val parts = ArrayList<String>()
            first.optString("full_content").takeIf { it.isNotBlank() }?.let { parts += it }
            first.optString("content").takeIf { it.isNotBlank() }?.let { parts += it }
            val excerpts = first.optJSONArray("excerpts")
            if (excerpts != null) {
                for (i in 0 until excerpts.length()) {
                    val e = excerpts.optString(i).trim()
                    if (e.isNotEmpty()) parts += e
                }
            }
            val content = parts.joinToString("\n\n").trim()
            if (content.length < 80) return null
            val title = first.optString("title").trim()
            Pair(if (title.isNotEmpty()) "Title: $title" else "", content)
        } catch (_: Exception) {
            null
        }
    }

    private fun pageResult(
        page: LoadedPage,
        offset: Int,
        maxChars: Int,
        toolTitle: String,
        cachedAgeMs: Long?,
        rendered: Boolean = false,
    ): ToolExecutionResult {
        WebPaging.offsetError(offset, page.content.length)?.let {
            return ToolExecutionResult("Error: $it", false, toolTitle = toolTitle)
        }
        val window = WebPaging.window(page.content, offset, maxChars)
        val header = buildString {
            appendLine("URL: ${page.finalUrl}")
            if (!rendered) {
                appendLine("Status: ${page.status} ${page.statusMessage}".trimEnd())
                if (page.contentType.isNotBlank()) appendLine("Content-Type: ${page.contentType}")
                appendLine("Bytes: ${page.byteCount}${if (page.capped) " (capped)" else ""}")
            }
            if (page.metadata.isNotBlank()) appendLine(page.metadata)
            if (page.note.isNotBlank()) appendLine(page.note)
            if (cachedAgeMs != null) {
                appendLine("Continuing the page fetched ${cachedAgeMs / 1000}s ago (not re-downloaded).")
            }
        }
        return ToolExecutionResult(
            "$header\n${window.content}${WebPaging.trailer(window)}",
            true,
            toolTitle = toolTitle,
        )
    }

    /**
     * [T-web-m5] Excerpt for `web_search`'s `fetch_top`: the first [maxChars] of
     * the page as main-content Markdown, through exactly the same guarded client
     * as a normal fetch. Blocking; returns null on any failure (an excerpt is a
     * bonus, never a reason to fail the search). The converted page is cached
     * under the key a later `web_fetch(url, format=markdown, offset=N)` uses.
     */
    internal fun excerpt(
        url: String,
        maxChars: Int,
        timeoutSeconds: Int,
        readerFallback: Boolean = true,
    ): WebPaging.Window? {
        val clean = stripFragment(url.trim())
        if (FetchUrlGuard.blockedReason(clean) != null) return null
        val key = cacheKey(clean, "markdown", "auto", emptyMap(), false)
        val cached = pageCache.get(key)
        val page: LoadedPage = if (cached != null) {
            cached.value
        } else {
            val loaded = try {
                load(clean, "GET", emptyMap(), "", "application/json", "markdown", "auto", timeoutSeconds, retries = false)
            } catch (_: Exception) {
                return null
            }
            val direct = (loaded as? LoadResult.Ok)?.page
            val readerWorth = loaded is LoadResult.Fail && loaded.readerWorthTrying
            val page = when {
                direct != null && !looksLikeShell(direct.content) -> direct
                readerFallback && (readerWorth || direct != null) &&
                    readerEligible(clean, "GET", emptyMap(), "", "markdown", false, true) -> {
                    val readerPage = readerFetch(clean)
                    when {
                        readerPage != null &&
                            (direct == null || readerPage.content.length > direct.content.length) -> readerPage
                        else -> direct ?: return null
                    }
                }
                else -> direct ?: return null
            }
            pageCache.put(key, page)
            page
        }
        if (page.content.isBlank()) return null
        return WebPaging.window(page.content, 0, maxChars)
    }

    /**
     * Execute [request], following redirects MANUALLY: every hop is
     * decided by [FetchUrlGuard.redirectDecision] from the Location
     * header before any socket to that hop opens, so a redirect to a
     * private/metadata host, an odd port, or an https→http downgrade
     * with a credential in flight is refused without ever connecting to
     * it. Credential headers are stripped on an origin change; the
     * caller hears about strips and blocks via [onRedirectEvent]
     * (audit). Throws [java.io.IOException] on a blocked hop. The
     * returned response is the final one; the caller closes it.
     *
     * [deadlineMs] is ONE deadline for the whole chain: each hop's
     * call timeout is the time remaining, so a 10-hop chain cannot
     * hold the tool for 11x the caller's timeout. The final hop's
     * call timeout also covers reading its body. Null keeps the
     * client's own per-call timeout (test fakes).
     */
    internal fun executeFollowingRedirects(
        httpClient: OkHttpClient,
        request: Request,
        sensitiveHeaders: Set<String> = emptySet(),
        allowedOrigin: FetchUrlGuard.AllowedOrigin? = null,
        onRedirectEvent: ((result: String, origin: String) -> Unit)? = null,
        deadlineMs: Long? = null,
        nowMs: () -> Long = System::currentTimeMillis,
    ): okhttp3.Response {
        var current = request
        var hops = 0
        while (true) {
            val hopClient = if (deadlineMs == null) {
                httpClient
            } else {
                val remaining = remainingMs(deadlineMs, nowMs())
                if (remaining <= 0) {
                    throw java.io.InterruptedIOException(
                        "timed out: redirect chain exceeded its total deadline",
                    )
                }
                // newBuilder shares the pool/dispatcher; only the
                // per-call timeout shrinks to the time left.
                httpClient.newBuilder()
                    .callTimeout(remaining, TimeUnit.MILLISECONDS)
                    .build()
            }
            val response = hopClient.newCall(current).execute()
            val presentSensitive = sensitiveHeaders.filter { name ->
                current.header(name) != null
            }.toSet()
            val decision = FetchUrlGuard.redirectDecision(
                status = response.code,
                method = current.method,
                currentUrl = current.url.toString(),
                location = response.header("Location"),
                hopsSoFar = hops,
                sensitiveHeaders = sensitiveHeaders,
                hasCredential = presentSensitive.isNotEmpty(),
                allowedOrigin = allowedOrigin,
                hasBody = current.body != null,
            )
            when (decision) {
                is FetchUrlGuard.RedirectDecision.NotRedirect -> return response
                is FetchUrlGuard.RedirectDecision.Block -> {
                    response.close()
                    onRedirectEvent?.invoke("redirect_blocked", decision.origin)
                    throw java.io.IOException("Blocked redirect: ${decision.reason}")
                }
                is FetchUrlGuard.RedirectDecision.Follow -> {
                    response.close()
                    hops += 1
                    val stripped = decision.stripHeaders.filter { name ->
                        current.header(name) != null
                    }
                    if (stripped.isNotEmpty()) {
                        onRedirectEvent?.invoke("redirect_stripped", decision.origin)
                    }
                    val builder = current.newBuilder().url(decision.url)
                    for (name in decision.stripHeaders) builder.removeHeader(name)
                    if (decision.keepBody) {
                        builder.method(decision.method, current.body)
                    } else {
                        builder.method(decision.method, null)
                        // Every header describing the dropped body goes,
                        // not just Type/Length: a stale Content-Encoding
                        // or Digest on a bodyless GET misleads the hop.
                        for (name in listOf(
                            "Content-Type", "Content-Length",
                            "Content-Encoding", "Content-Digest",
                            "Content-MD5", "Content-Language",
                        )) {
                            builder.removeHeader(name)
                        }
                    }
                    current = builder.build()
                }
            }
        }
    }

    /**
     * One guarded request (plus bounded retries) and the conversion to the
     * requested format. Blocking: call it off the main thread.
     * [onRedirectEvent] hears ("redirect_stripped"/"redirect_blocked",
     * origin) for the vault audit ledger; a vault fetch is never retried
     * ([retries] false), so one approved use is at most one dispatch
     * chain and the use-once consume keys off the dispatch mark.
     */
    internal fun load(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String,
        bodyContentType: String,
        format: String,
        extract: String,
        timeoutSeconds: Int,
        retries: Boolean = true,
        // [audit-p0a] Header names bound to this URL's host (see
        // FetchUrlGuard.SensitiveHeaders); stripped on cross-host hops.
        sensitiveHeaders: Set<String> = emptySet(),
        // Vault-bound origin allowed a non-standard port (exact match).
        allowedOrigin: FetchUrlGuard.AllowedOrigin? = null,
        onRedirectEvent: ((result: String, origin: String) -> Unit)? = null,
    ): LoadResult {
        val dispatchMark = FetchUrlGuard.DispatchMark()
        // One total deadline for the whole call (connect + every
        // redirect hop + body, retries included), not a fresh
        // callTimeout per hop: a slow 10-hop chain must not hold the
        // tool for ~11x timeout_seconds. executeFollowingRedirects
        // shrinks each hop's call timeout to the time remaining.
        val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000L
        val effectiveClient = client.newBuilder()
            .callTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
            .connectTimeout(minOf(15L, timeoutSeconds.toLong()), TimeUnit.SECONDS)
            .build()

        val request: Request = try {
            val builder = Request.Builder().url(url)
            val userAgent = com.openminis.app.browser.UserAgentProfile.MOBILE_CHROME.userAgentString
                ?: "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
            builder.header("User-Agent", userAgent)
            for ((name, value) in headers) {
                // A caller-supplied UA wins; every other header is additive.
                builder.header(name, value)
            }
            if (!headers.keys.any { it.equals("Accept", ignoreCase = true) }) {
                builder.header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
            }
            if (!headers.keys.any { it.equals("Accept-Language", ignoreCase = true) }) {
                builder.header("Accept-Language", "en,zh-CN;q=0.8")
            }
            when (method) {
                "POST" -> builder.post(body.toRequestBody(bodyContentType.toMediaTypeOrNull()))
                "HEAD" -> builder.head()
                else -> builder.get()
            }
            if (sensitiveHeaders.isNotEmpty() || allowedOrigin != null) {
                val uri = java.net.URI(url)
                builder.tag(
                    FetchUrlGuard.SensitiveHeaders::class.java,
                    FetchUrlGuard.SensitiveHeaders(
                        scheme = uri.scheme.orEmpty().lowercase(),
                        // URI.host keeps IPv6 brackets; OkHttp's does not.
                        host = FetchUrlGuard.normalizeHost(uri.host.orEmpty()),
                        port = if (uri.port > 0) uri.port
                        else if (uri.scheme.equals("http", ignoreCase = true)) 80 else 443,
                        names = sensitiveHeaders,
                        allowedOrigin = allowedOrigin,
                        dispatch = dispatchMark,
                    ),
                )
            }
            builder.build()
        } catch (e: Exception) {
            return LoadResult.Fail("Error fetching $url: ${e.message ?: e.javaClass.simpleName}")
        }

        var attempt = 0
        while (true) {
            val outcome: LoadResult? = try {
                executeFollowingRedirects(
                    effectiveClient, request, sensitiveHeaders, allowedOrigin,
                    onRedirectEvent, deadlineMs = deadlineMs,
                ).use { response ->
                    val finalUrl = stripFragment(response.request.url.toString())
                    val finalPort = response.request.url.port
                    // [T-android-web-fetch] A redirect is a NEW URL, and the model
                    // never saw it: re-check the destination explicitly, even though
                    // the DNS guard and the hop guard already vetted it.
                    val blocked = FetchUrlGuard.blockedReason(finalUrl)
                    if (blocked != null) {
                        return@use LoadResult.Fail("Error after redirect: " + guardMessage(finalUrl, blocked).removePrefix("Error: "))
                    }
                    if (finalPort != 80 && finalPort != 443 &&
                        FetchUrlGuard.hopBlockedReason(finalUrl, finalPort, allowedOrigin) != null
                    ) {
                        return@use LoadResult.Fail(
                            "Error: refusing to read a non-standard port ($finalPort) — $finalUrl",
                            dispatched = dispatchMark.sent,
                        )
                    }

                    val contentTypeHeader = response.header("Content-Type").orEmpty()
                    val code = response.code

                    if (retries && HttpRetryPolicy.isRetryableStatus(code) && HttpRetryPolicy.isRetryableMethod(method)) {
                        val wait = HttpRetryPolicy.delayMs(attempt + 1, response.header("Retry-After"))
                        if (wait != null) {
                            attempt += 1
                            try {
                                Thread.sleep(wait)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return@use LoadResult.Fail("Error fetching $url: interrupted")
                            }
                            return@use null
                        }
                    }

                    // Refuse binary before draining it: 2MB of PDF decoded as
                    // UTF-8 is noise the model would try to read.
                    if (response.isSuccessful && method != "HEAD" && isBinaryContentType(contentTypeHeader)) {
                        val declared = response.header("Content-Length")?.trim()?.toLongOrNull()
                        return@use LoadResult.Fail(
                            binaryMessage(finalUrl, contentTypeHeader, declared),
                            readerWorthTrying = isPdf(finalUrl, contentTypeHeader),
                        )
                    }

                    // [T-http-body-read] Bounded drain, never an exact-count read: a
                    // compressed or chunked body reports contentLength() == -1, and
                    // `readByteArray(n)` then demanded the whole ceiling and threw
                    // EOFException on every gzip'd page.
                    val bytes = HttpBodyReader.readCapped(response.body, MAX_BODY_BYTES)

                    if (response.isSuccessful && method != "HEAD" && looksBinary(bytes)) {
                        return@use LoadResult.Fail(
                            binaryMessage(finalUrl, contentTypeHeader.ifBlank { "binary data" }, bytes.size.toLong()),
                            readerWorthTrying = isPdf(finalUrl, contentTypeHeader),
                        )
                    }
                    val raw = String(bytes, detectCharset(contentTypeHeader, bytes)).removePrefix("\uFEFF")

                    if (!response.isSuccessful) {
                        // Include the body: an API error explains itself there, and the
                        // model can act on it instead of retrying blindly.
                        val detail = truncateWithNote(raw.trim(), 1200)
                        val retried = if (attempt > 0) " (after $attempt ${if (attempt == 1) "retry" else "retries"})" else ""
                        val hint = HttpRetryPolicy.describe(code, response.header("Retry-After"))
                        return@use LoadResult.Fail(
                            "HTTP $code ${response.message} for $finalUrl$retried — $hint\n$contentTypeHeader\n\n$detail",
                            httpCode = code,
                            // A bot wall / rate limit is exactly what a reader
                            // service may get past; a 404/400 is not.
                            readerWorthTrying = code == 401 || code == 403 || code == 429,
                        )
                    }

                    val isJson = contentTypeHeader.contains("json", ignoreCase = true) ||
                        raw.trimStart().startsWith("{") || raw.trimStart().startsWith("[")
                    val isHtml = contentTypeHeader.contains("html", ignoreCase = true) ||
                        (contentTypeHeader.isBlank() && looksLikeHtml(raw))

                    var note = ""
                    val content: String = when (format) {
                        "html" -> raw
                        "json" -> prettyJsonIfPossible(raw) ?: raw
                        else -> when {
                            isHtml -> {
                                val converted = convertHtml(raw, finalUrl, format, extract)
                                note = converted.second
                                converted.first
                            }
                            format == "markdown" -> raw
                            isJson -> prettyJsonIfPossible(raw) ?: raw
                            else -> raw
                        }
                    }

                    LoadResult.Ok(
                        LoadedPage(
                            finalUrl = finalUrl,
                            status = code,
                            statusMessage = response.message,
                            contentType = contentTypeHeader,
                            byteCount = bytes.size,
                            capped = bytes.size >= MAX_BODY_BYTES,
                            content = content.trim(),
                            note = note,
                            metadata = if (isHtml) htmlMetadata(raw) else "",
                        ),
                    )
                }
            } catch (e: Exception) {
                LoadResult.Fail(describeFailure(url, e, timeoutSeconds))
            }
            if (outcome != null) {
                // Stamp whether the request reached the wire; a vault
                // use-once entry is consumed only when it did.
                return when (outcome) {
                    is LoadResult.Ok -> LoadResult.Ok(outcome.page, dispatchMark.sent)
                    is LoadResult.Fail -> LoadResult.Fail(
                        outcome.message, outcome.httpCode,
                        outcome.readerWorthTrying, dispatchMark.sent,
                    )
                }
            }
        }
    }

    /**
     * HTML to the requested readable format. Returns the content and a one-line
     * note about what was kept (empty for the unchanged legacy text path).
     */
    internal fun convertHtml(raw: String, baseUrl: String?, format: String, extract: String): Pair<String, String> {
        val markdown = format == "markdown"
        // auto: main-content Markdown, whole-page text — text stays what it was.
        val mainOnly = extract == "main" || (extract == "auto" && markdown)
        if (!markdown && !mainOnly) return Pair(htmlToText(raw), "")
        return try {
            val page = HtmlMarkdown.convert(raw, baseUrl, mainOnly = mainOnly, markdown = markdown)
            val note = when {
                !mainOnly -> ""
                page.mode == "full" -> "Extraction: no main content detected, whole page returned."
                else -> "Extraction: main content (${page.mode}); pass extract=full for the whole page."
            }
            if (page.content.isBlank()) {
                Pair(if (markdown) htmlToMarkdown(raw, baseUrl) else htmlToText(raw), "")
            } else {
                Pair(page.content, note)
            }
        } catch (_: Exception) {
            // The converter must never be the reason a page cannot be read.
            Pair(if (markdown) htmlToMarkdown(raw, baseUrl) else htmlToText(raw), "")
        } catch (_: StackOverflowError) {
            Pair(if (markdown) htmlToMarkdown(raw, baseUrl) else htmlToText(raw), "")
        }
    }

    // ── pure helpers (unit-tested) ──────────────────────────────────────────

    internal fun normalizeExtract(raw: String): String = when (raw.trim().lowercase()) {
        "main", "article", "readable" -> "main"
        "full", "all", "page" -> "full"
        else -> "auto"
    }

    /** Milliseconds left until [deadlineMs] at [nowMs]; <= 0 = expired. */
    internal fun remainingMs(deadlineMs: Long, nowMs: Long): Long =
        deadlineMs - nowMs

    /** The URL without its `#fragment`; everything else untouched. */
    internal fun stripFragment(url: String): String {
        val hash = url.indexOf('#')
        return if (hash >= 0) url.substring(0, hash) else url
    }

    /**
     * Cache identity of a converted page: everything that changes what the
     * windows are cut from. Header VALUES go in by hash, so a token is never
     * held as a map key.
     */
    internal fun cacheKey(
        url: String,
        format: String,
        extract: String,
        headers: Map<String, String>,
        rendered: Boolean,
    ): String {
        val headerPart = if (headers.isEmpty()) {
            "-"
        } else {
            headers.entries
                .map { it.key.lowercase() + ":" + it.value }
                .sorted()
                .joinToString("\n")
                .hashCode()
                .toString(16)
        }
        return listOf(if (rendered) "render" else "plain", format, extract, headerPart, url).joinToString("|")
    }

    internal fun guardMessage(url: String, reason: String): String =
        "Error: blocked by the URL guard — $reason. web_fetch only reads public http(s) pages; " +
            "local, private-network and cloud-metadata addresses are refused. " +
            "For a service inside the sandbox use shell_execute (curl) instead."

    private val BINARY_TYPE = Regex(
        "(?i)^\\s*(application/(pdf|zip|gzip|x-gzip|x-tar|x-7z-compressed|x-rar-compressed|" +
            "x-bzip2|x-xz|msword|vnd\\.[a-z0-9.+-]+|x-protobuf|protobuf|wasm|java-archive|" +
            "x-apple-diskimage|x-msdownload|epub\\+zip|x-sqlite3)|image/|audio/|video/|font/)",
    )

    /** Declared types that are never text. `image/svg+xml` and `*+json`/`*+xml` vendor types are text. */
    internal fun isBinaryContentType(header: String): Boolean {
        val type = header.substringBefore(';').trim().lowercase()
        if (type.isEmpty()) return false
        if (type == "image/svg+xml" || type.endsWith("+json") || type.endsWith("+xml")) return false
        return BINARY_TYPE.containsMatchIn(type)
    }

    /** A NUL in the first kilobyte: no text encoding we decode produces one. */
    internal fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 1024)
        for (i in 0 until n) if (bytes[i].toInt() == 0) return true
        return false
    }

    /** A PDF the reader chain can extract text from, by type or by name. */
    internal fun isPdf(url: String, contentType: String): Boolean =
        contentType.contains("pdf", ignoreCase = true) ||
            url.substringBefore('?').endsWith(".pdf", ignoreCase = true)

    /**
     * Title / published / author from the page head, when declared. Cheap
     * regexes over the first chunk only — enough for the model to cite and
     * date the page without a DOM.
     */
    internal fun htmlMetadata(raw: String): String {
        val head = raw.take(65_536)
        fun meta(vararg keys: String): String {
            for (key in keys) {
                val patterns = listOf(
                    Regex("(?is)<meta[^>]+(?:property|name)=[\"'']" + Regex.escape(key) +
                        "[\"''][^>]+content=[\"'']([^\"'']+)[\"'']"),
                    Regex("(?is)<meta[^>]+content=[\"'']([^\"'']+)[\"''][^>]+(?:property|name)=[\"'']" +
                        Regex.escape(key) + "[\"'']"),
                )
                for (pattern in patterns) {
                    val value = pattern.find(head)?.groupValues?.get(1)?.trim().orEmpty()
                    if (value.isNotEmpty()) return HtmlText.decodeEntities(value)
                }
            }
            return ""
        }
        val title = meta("og:title", "twitter:title").ifBlank {
            Regex("(?is)<title[^>]*>(.*?)</title>").find(head)?.groupValues?.get(1)
                ?.let { HtmlText.decodeEntities(it.replace(Regex("\\s+"), " ").trim()) }.orEmpty()
        }
        val published = meta("article:published_time", "datePublished", "pubdate", "date")
        val author = meta("author", "article:author")
        val parts = ArrayList<String>()
        if (title.isNotBlank()) parts += "Title: " + title.take(200)
        if (published.isNotBlank()) parts += "Published: " + published.take(40)
        if (author.isNotBlank()) parts += "Author: " + author.take(80)
        return parts.joinToString(" · ")
    }

    internal fun binaryMessage(url: String, contentType: String, size: Long?): String {
        val sizePart = if (size != null && size >= 0) "${size} bytes" else "size unknown"
        return "Error: $url is ${contentType.substringBefore(';').trim()} ($sizePart), not text — web_fetch only returns text. " +
            "Download it in the sandbox with shell_execute (curl -L -o <file> '<url>') and inspect it there " +
            "(for an image use read_image; for a PDF extract its text with a tool such as pdftotext)."
    }

    internal fun looksLikeHtml(raw: String): Boolean {
        val head = raw.take(512).trimStart().lowercase()
        return head.startsWith("<!doctype html") || head.startsWith("<html") || head.contains("<head") || head.contains("<body")
    }

    /**
     * Charset from the `Content-Type` header, else from a `<meta charset>` in
     * the first 2KB, else UTF-8. An unknown name is UTF-8 too: a wrong label
     * must not turn into a thrown exception.
     */
    internal fun detectCharset(contentTypeHeader: String, bytes: ByteArray): Charset {
        // A byte-order mark outranks every label: it is the bytes themselves.
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return Charsets.UTF_16LE
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return Charsets.UTF_16BE
        }
        val fromHeader = Regex("(?i)charset\\s*=\\s*\"?([a-z0-9._:-]+)")
            .find(contentTypeHeader)?.groupValues?.get(1)
        val name = fromHeader ?: run {
            val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
            Regex("(?i)<meta[^>]+charset\\s*=\\s*[\"'']?([a-z0-9._:-]+)").find(head)?.groupValues?.get(1)
                ?: Regex("(?i)<\\?xml[^>]+encoding\\s*=\\s*[\"'']([a-z0-9._:-]+)")
                    .find(head)?.groupValues?.get(1)
        }
        if (name.isNullOrBlank()) return Charsets.UTF_8
        return try {
            Charset.forName(name)
        } catch (_: Exception) {
            Charsets.UTF_8
        }
    }

    /** Which of the things that can go wrong went wrong, in words the model can act on. */
    internal fun describeFailure(url: String, e: Throwable, timeoutSeconds: Int): String {
        val message = e.message.orEmpty()
        return when {
            message.contains("Blocked request hop") || message.contains("Blocked redirect") ||
                message.contains("Blocked non-public DNS answer") ->
                "Error fetching $url: blocked by the URL guard — $message. " +
                    "The address (or a redirect from it) points at a local, private or metadata host."
            e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException ->
                "Error fetching $url: timed out after ${timeoutSeconds}s. The site may be slow or unreachable from this network; " +
                    "retry with a larger timeout_seconds, or try another source."
            e is java.net.UnknownHostException ->
                "Error fetching $url: host not found (DNS) — check the spelling of the domain."
            e is javax.net.ssl.SSLException ->
                "Error fetching $url: TLS failure — ${message.ifBlank { e.javaClass.simpleName }}"
            e is java.net.ConnectException ->
                "Error fetching $url: connection refused or unreachable — ${message.ifBlank { e.javaClass.simpleName }}"
            else -> "Error fetching $url: ${message.ifBlank { e.javaClass.simpleName }}"
        }
    }

    /**
     * Headers, from a JSON object or from `Name: value` lines.
     *
     * Both spellings exist because the model writes whichever comes naturally for
     * the call at hand, and rejecting one of them produces a tool call that looks
     * right and silently drops the credential. Blank names, names containing a
     * space or newline (header-splitting), and hop-by-hop headers the client owns
     * are skipped.
     */
    internal fun parseHeaders(raw: String): Map<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        fun put(name: String, value: String) {
            val key = name.trim()
            if (key.isEmpty() || key.any { it == '\n' || it == '\r' || it == ' ' || it == ':' }) return
            if (IGNORED_HEADERS.contains(key.lowercase())) return
            out[key] = value.trim()
        }
        if (trimmed.startsWith("{")) {
            val obj = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                return emptyMap()
            }
            for (key in obj.keys()) put(key, obj.optString(key, ""))
            return out
        }
        for (line in trimmed.split('\n', '\r')) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            put(line.substring(0, idx), line.substring(idx + 1))
        }
        return out
    }

    /** Headers the HTTP client owns; letting the model set them breaks the request. */
    private val IGNORED_HEADERS = setOf(
        "host", "content-length", "connection", "transfer-encoding",
        "expect", "upgrade", "te", "trailer", "proxy-connection",
    )

    /**
     * Pretty-print when the body is JSON; null when it is not.
     *
     * Own printer rather than `JSONObject.toString(2)`, which only indents nested
     * ARRAYS: measured against org.json 20231013 (this module's test classpath),
     * `{"a":{"b":1}}` came back as a single line while `[1,2]` was already
     * indented. A model reading `format=json` should get the shape either way, and
     * the iOS twin always line-breaks (JSONSerialization's `.prettyPrinted`).
     *
     * Key order follows whatever the payload's parser produced; org.json does not
     * promise source order, so this does not either.
     */
    internal fun prettyJsonIfPossible(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val out = StringBuilder()
            when (trimmed.first()) {
                '{' -> writeJson(JSONObject(trimmed), out, 0)
                '[' -> writeJson(JSONArray(trimmed), out, 0)
                else -> return null
            }
            out.toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun writeJson(value: Any?, out: StringBuilder, indent: Int) {
        val pad = "  ".repeat(indent)
        val childPad = "  ".repeat(indent + 1)
        when (value) {
            is JSONObject -> {
                if (value.length() == 0) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                val keys = value.keys().asSequence().toList()
                keys.forEachIndexed { index, key ->
                    out.append(childPad).append(JSONObject.quote(key)).append(": ")
                    writeJson(value.opt(key), out, indent + 1)
                    if (index != keys.lastIndex) out.append(',')
                    out.append('\n')
                }
                out.append(pad).append('}')
            }
            is JSONArray -> {
                if (value.length() == 0) {
                    out.append("[]")
                    return
                }
                out.append("[\n")
                for (index in 0 until value.length()) {
                    out.append(childPad)
                    writeJson(value.opt(index), out, indent + 1)
                    if (index != value.length() - 1) out.append(',')
                    out.append('\n')
                }
                out.append(pad).append(']')
            }
            is String -> out.append(JSONObject.quote(value))
            null -> out.append("null")
            else -> out.append(value.toString())
        }
    }

    /**
     * Readable text: scripts/styles dropped, block tags turned into line breaks so
     * paragraphs and list items do not run together, entities decoded, whitespace
     * collapsed per line. Adapted from the OpenMinis-Linux extractor (GPL-3).
     */
    internal fun htmlToText(raw: String): String {
        var s = raw
        s = Regex("(?is)<script[^>]*>.*?</script>").replace(s, " ")
        s = Regex("(?is)<style[^>]*>.*?</style>").replace(s, " ")
        s = Regex("(?is)<noscript[^>]*>.*?</noscript>").replace(s, " ")
        s = Regex("(?is)<head[^>]*>.*?</head>").replace(s, " ")
        // Block boundaries become newlines BEFORE tags are stripped, otherwise
        // every paragraph boundary is lost and the whole page reads as one line.
        s = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
        s = s.replace(Regex("(?i)</(p|div|section|article|li|tr|h[1-6]|blockquote|pre)>"), "\n")
        s = s.replace(Regex("(?i)<li[^>]*>"), "\n- ")
        s = Regex("(?is)<[^>]+>").replace(s, " ")
        s = HtmlText.decodeEntities(s)
        return s.split('\n')
            .map { it.replace(Regex("[ \\t\\u00a0]+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    /**
     * Markdown: the same text with the structure a model can still see — headings,
     * list items, links (absolute, resolved against [baseUrl]), fenced code blocks
     * and inline emphasis.
     *
     * Deliberately not a full HTML→Markdown engine: tables, images and nested
     * lists degrade to text. The value here is that links survive (the model can
     * fetch them next) without shipping a converter dependency.
     */
    internal fun htmlToMarkdown(raw: String, baseUrl: String? = null): String {
        var s = raw
        s = Regex("(?is)<script[^>]*>.*?</script>").replace(s, " ")
        s = Regex("(?is)<style[^>]*>.*?</style>").replace(s, " ")
        s = Regex("(?is)<noscript[^>]*>.*?</noscript>").replace(s, " ")
        s = Regex("(?is)<head[^>]*>.*?</head>").replace(s, " ")
        s = Regex("(?is)<pre[^>]*>(.*?)</pre>").replace(s) { m ->
            "\n```\n" + HtmlText.decodeEntities(Regex("(?is)<[^>]+>").replace(m.groupValues[1], "")) + "\n```\n"
        }
        for (level in 1..6) {
            s = s.replace(Regex("(?is)<h$level[^>]*>(.*?)</h$level>")) { m ->
                "\n" + "#".repeat(level) + " " + collapseSpaces(m.groupValues[1]) + "\n"
            }
        }
        s = s.replace(Regex("(?is)<a\\s[^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>")) { m ->
            val text = collapseSpaces(m.groupValues[2])
            val href = absoluteUrl(m.groupValues[1], baseUrl)
            if (text.isBlank()) href else if (href.isBlank()) text else "[$text]($href)"
        }
        s = s.replace(Regex("(?is)</?(strong|b)(\\s[^>]*)?>"), "**")
        s = s.replace(Regex("(?is)</?(em|i)(\\s[^>]*)?>"), "*")
        s = s.replace(Regex("(?is)<code[^>]*>(.*?)</code>")) { m -> "`" + collapseSpaces(m.groupValues[1]) + "`" }
        s = s.replace(Regex("(?i)<li[^>]*>"), "\n- ")
        s = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
        s = s.replace(Regex("(?i)</(p|div|section|article|li|tr|h[1-6]|blockquote)>"), "\n")
        s = Regex("(?is)<[^>]+>").replace(s, " ")
        s = HtmlText.decodeEntities(s)
        return s.split('\n')
            .map { it.replace(Regex("[ \\t\\u00a0]+"), " ").trimEnd() }
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    /** Relative links keep their meaning once resolved against the page URL. */
    internal fun absoluteUrl(href: String, baseUrl: String?): String {
        val raw = href.trim()
        if (raw.isEmpty() || baseUrl.isNullOrBlank()) return raw
        if (raw.startsWith("#") || raw.startsWith("data:") || raw.startsWith("javascript:")) return raw
        return try {
            URI(baseUrl).resolve(raw).toString()
        } catch (_: Exception) {
            raw
        }
    }

    /** Says explicitly that content was cut — a silent cut gets quoted as the whole page. */
    internal fun truncateWithNote(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        return text.take(maxChars) +
            "\n\n[truncated: showing $maxChars of ${text.length} characters — request a narrower page or a larger max_chars]"
    }

    private fun collapseSpaces(raw: String): String =
        HtmlText.decodeEntities(Regex("(?is)<[^>]+>").replace(raw, " "))
            .replace(Regex("\\s+"), " ")
            .trim()


}
