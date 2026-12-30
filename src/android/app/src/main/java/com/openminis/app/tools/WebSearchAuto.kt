package com.openminis.app.tools

import org.json.JSONArray
import org.json.JSONObject

/**
 * Auto mode + keyless tiers: the pure half.
 *
 * Several search vendors now run a metered free tier that needs no key at all
 * (the same endpoints OpenCode's web search uses): Exa / Parallel / TinyFish /
 * Keenable over MCP, Firecrawl's search REST, Tavily with a keyless access
 * header, AnySearch anonymously. On top of the scraped no-key engines
 * (DuckDuckGo, Bing HTML, Mojeek, Wikipedia) that makes a real free pool, so
 * the default mode no longer has to be "DuckDuckGo and hope": Auto orders the
 * pool for the query (script, recency), by observed health (EWMA latency and
 * success, in memory), fans out to the first few at once and only spends
 * keyed quota when the free wave came back thin.
 *
 * Everything here is deterministic and network-free (the MCP/block parsers
 * take recorded payloads), so the rules are unit-tested directly
 * (WebSearchAutoTest). The network halves live in [WebSearchTool].
 */
object WebSearchAuto {

    /** Providers asked at once in Auto's first (free) wave. */
    const val WAVE_ONE_SIZE = 4

    /** Deadline for the first wave, and for the whole Auto call. */
    const val WAVE_ONE_DEADLINE_MS = 12_000L
    const val TOTAL_BUDGET_MS = 25_000L

    /** A first wave with at least this many fused rows is accepted as-is. */
    fun minWaveResults(max: Int): Int = minOf(max, 4).coerceAtLeast(1)

    /**
     * Base order of the free pool, best first, from live behaviour: the MCP /
     * REST free tiers answer fast with real snippets; the scraped engines are
     * brittle (bot walls, rate limits) and Wikipedia is an encyclopedia, not
     * the web. Health reorders within this; it does not replace it.
     */
    val KEYLESS_PRIORITY: List<String> = listOf(
        "parallel", "firecrawl", "tinyfish", "anysearch", "keenable", "you",
        "bing_local", "exa", "tavily", "ddg", "mojeek", "wikipedia", "searxng",
    )

    /** Engines whose free tier understands a time filter well enough to lead a recency query. */
    private val RECENCY_CAPABLE: Set<String> = setOf("tavily", "firecrawl", "exa", "ddg", "bing_local", "searxng")

    /** Engines that do well on CJK queries (Bing's index, AnySearch's home turf). */
    private val CJK_STRONG: Set<String> = setOf("bing_local", "anysearch", "ddg")

    fun isCjkQuery(query: String): Boolean {
        var cjk = 0
        var letters = 0
        for (ch in query) {
            val c = ch.code
            if (ch.isLetter()) letters++
            if (c in 0x3040..0x30FF || c in 0x3400..0x9FFF || c in 0xAC00..0xD7AF) cjk++
        }
        return cjk >= 2 && cjk * 3 >= letters
    }

    // ── which tier a provider is asked on ───────────────────────────────────

    /** How one provider call is credentialed. */
    enum class Access {
        /** The user's key when one is configured, else the free tier. */
        KEY_OR_FREE,

        /** Free tier first; the key only as a retry when the free tier is refused. */
        FREE_FIRST,

        /** Free tier only, never the key (not used by the tool today; kept for tests/callers). */
        FREE_ONLY,
    }

    /** What a dispatch actually does, resolved from [Access] + key presence. */
    enum class Tier { KEYED, FREE, FREE_THEN_KEYED, NOT_CONFIGURED }

    /**
     * The tier rule in one place: a dual provider (keyed API + free tier) is
     * never "not configured". Outside Auto a configured key wins (the user
     * paid for that quota/quality); inside Auto's free wave the free tier
     * goes first and the key is only a retry on quota/auth/bot-wall, so Auto
     * does not burn quota a free answer would have covered.
     */
    fun resolveTier(access: Access, hasKey: Boolean, hasFreeTier: Boolean): Tier = when {
        access == Access.FREE_ONLY -> if (hasFreeTier) Tier.FREE else Tier.NOT_CONFIGURED
        access == Access.FREE_FIRST && hasFreeTier ->
            if (hasKey) Tier.FREE_THEN_KEYED else Tier.FREE
        hasKey -> Tier.KEYED
        hasFreeTier -> Tier.FREE
        else -> Tier.NOT_CONFIGURED
    }

    /** Free-tier failures worth retrying on the key: the free allowance, not the query, was refused. */
    fun retryKeyedAfterFree(failure: FailureClass): Boolean =
        failure == FailureClass.QUOTA || failure == FailureClass.AUTH || failure == FailureClass.BOT_WALL

    // ── failure classification + breaker policy ─────────────────────────────

    enum class FailureClass { QUOTA, AUTH, BOT_WALL, TRANSIENT, INVALID, EMPTY, NOT_CONFIGURED }

    /**
     * Classify one provider failure from its HTTP status (when known) and its
     * error text. The class decides the cooldown: quota honours Retry-After,
     * a bot wall rests a minute, a rejected key rests long (retrying it every
     * search helps nobody), transient failures need three in a row, and an
     * empty answer is not a failure at all — the next provider is simply asked.
     */
    fun classify(httpCode: Int?, error: String?): FailureClass {
        val text = error.orEmpty().lowercase()
        if (text.contains("not configured")) return FailureClass.NOT_CONFIGURED
        val code = httpCode ?: Regex("""\(http (\d{3})""").find(text)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            code == 429 || code == 402 ||
                text.contains("rate limit") || text.contains("quota") ||
                text.contains("free mcp rate") || text.contains("ip_rate_limit") ||
                text.contains("payment required") || text.contains("credit balance") ->
                FailureClass.QUOTA
            code == 401 || text.contains("unauthorized") || text.contains("invalid api key") ||
                text.contains("invalid access key") || text.contains("missing_api_key") ->
                FailureClass.AUTH
            code == 403 || code == 202 ||
                text.contains("blocked this client") || text.contains("bots use") ||
                text.contains("automated queries") || text.contains("captcha") ||
                text.contains("antibot") || text.contains("bot wall") || text.contains("forbidden") ->
                FailureClass.BOT_WALL
            code == 400 || code == 404 || code == 422 -> FailureClass.INVALID
            text.isBlank() || text.contains("no results") || text.contains("returned no") ||
                text.contains("empty response") ->
                FailureClass.EMPTY
            else -> FailureClass.TRANSIENT
        }
    }

    /** Cooldown a failure class earns, before Retry-After is considered. 0 = no rest. */
    fun cooldownMs(failure: FailureClass, retryAfterMs: Long? = null): Long = when (failure) {
        FailureClass.QUOTA -> (retryAfterMs ?: 60_000L).coerceIn(5_000L, 3_600_000L)
        FailureClass.BOT_WALL -> 60_000L
        FailureClass.AUTH -> 600_000L
        // TRANSIENT rests only after repeated failures (EngineCooldown's counter).
        FailureClass.TRANSIENT, FailureClass.INVALID, FailureClass.EMPTY,
        FailureClass.NOT_CONFIGURED -> 0L
    }

    // ── health (EWMA latency + success, in memory) ──────────────────────────

    /**
     * Per-provider observed health. In memory on purpose, like the key
     * rotator and the cooldowns: it describes this run's network, and a
     * persisted "slow" verdict from yesterday's café Wi-Fi would misorder
     * today's searches. A provider with no observations scores neutral, so
     * the base priority decides until evidence exists.
     */
    class Health {
        private class Stat(var latencyEwmaMs: Double = -1.0, var successEwma: Double = -1.0)

        private val stats = HashMap<String, Stat>()

        @Synchronized
        fun record(id: String, ok: Boolean, latencyMs: Long) {
            val s = stats.getOrPut(id) { Stat() }
            val alpha = 0.35
            val lat = latencyMs.coerceIn(50L, 30_000L).toDouble()
            s.latencyEwmaMs = if (s.latencyEwmaMs < 0) lat else s.latencyEwmaMs * (1 - alpha) + lat * alpha
            val succ = if (ok) 1.0 else 0.0
            s.successEwma = if (s.successEwma < 0) succ else s.successEwma * (1 - alpha) + succ * alpha
        }

        /**
         * Higher is better. Success dominates (a fast failure is worthless),
         * latency breaks ties on a log scale so 0.4s vs 0.8s matters less
         * than 2s vs 10s. Unknown providers get the neutral middle.
         */
        @Synchronized
        fun score(id: String): Double {
            val s = stats[id] ?: return 0.0
            val success = if (s.successEwma < 0) 0.5 else s.successEwma
            val latency = if (s.latencyEwmaMs < 0) 2_000.0 else s.latencyEwmaMs
            return (success - 0.5) * 4.0 - kotlin.math.log10(latency / 1_000.0)
        }

        @Synchronized
        fun reset() = stats.clear()
    }

    // ── pool construction + ordering ────────────────────────────────────────

    /**
     * The Auto pool, split by wave. [free] is every provider that can answer
     * without spending quota; [keyed] is configured key-only providers (plus
     * the user's custom endpoint), asked only when the free wave is thin —
     * unless the user explicitly enabled one, in which case it is promoted
     * into the free wave's candidate list ([promoted]) and may be asked in
     * wave one. Explicitly enabled free providers likewise lead the order.
     */
    data class Pool(val free: List<String>, val promoted: List<String>, val keyed: List<String>) {
        val all: List<String> get() = (free + promoted + keyed).distinct()
    }

    fun buildPool(
        freeCapable: List<String>,
        configuredKeyedOnly: List<String>,
        explicitlyEnabled: List<String>,
    ): Pool {
        val enabled = explicitlyEnabled.toSet()
        val promoted = configuredKeyedOnly.filter { it in enabled }
        val keyed = configuredKeyedOnly.filter { it !in enabled }
        return Pool(freeCapable.distinct(), promoted, keyed)
    }

    /**
     * Order wave-one candidates: explicitly enabled first (the user's list is
     * a preference even in Auto), then query fit (CJK / recency), then
     * health, then the base priority. Cooling-down providers sink to the end
     * rather than disappearing — if everything is resting, Auto still asks.
     */
    fun orderCandidates(
        candidates: List<String>,
        query: String,
        recency: String?,
        explicitlyEnabled: Set<String>,
        coolingDown: Set<String>,
        health: Health,
    ): List<String> {
        val cjk = isCjkQuery(query)
        fun baseRank(id: String): Int {
            val i = KEYLESS_PRIORITY.indexOf(id)
            return if (i >= 0) i else KEYLESS_PRIORITY.size + 10
        }
        return candidates.distinct().sortedWith(
            compareBy<String> { if (it in coolingDown) 1 else 0 }
                .thenBy { if (it in explicitlyEnabled) 0 else 1 }
                .thenBy {
                    when {
                        cjk && it in CJK_STRONG -> 0
                        recency != null && it in RECENCY_CAPABLE -> 0
                        else -> 1
                    }
                }
                .thenByDescending { health.score(it) }
                .thenBy { baseRank(it) },
        )
    }

    // ── MCP wire format ─────────────────────────────────────────────────────

    /** One MCP `tools/call` request body (JSON-RPC 2.0, single POST, no session). */
    fun mcpRequest(tool: String, arguments: JSONObject): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", 1)
        .put(
            "method", "tools/call",
        )
        .put("params", JSONObject().put("name", tool).put("arguments", arguments))
        .toString()

    /** What an MCP answer carries: joined text blocks, structured content, or an error. */
    data class McpAnswer(val text: String, val structured: JSONObject?, val error: String?)

    /**
     * Parse an MCP response body, which is either one JSON object or an SSE
     * stream of `data:` lines (Firecrawl and Parallel answer SSE even to a
     * plain POST). The last JSON-RPC message carrying a result or error wins.
     */
    fun parseMcp(body: String): McpAnswer {
        var root: JSONObject? = null
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            root = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                null
            }
        }
        if (root == null) {
            for (line in body.lineSequence()) {
                val t = line.trim()
                if (!t.startsWith("data:")) continue
                val payload = t.removePrefix("data:").trim()
                if (!payload.startsWith("{")) continue
                val obj = try {
                    JSONObject(payload)
                } catch (_: Exception) {
                    continue
                }
                if (obj.has("result") || obj.has("error")) root = obj
            }
        }
        if (root == null) return McpAnswer("", null, "unreadable MCP response")
        root.optJSONObject("error")?.let { err ->
            val message = err.optString("message").ifBlank { "MCP error ${err.optInt("code")}" }
            return McpAnswer("", null, message)
        }
        val result = root.optJSONObject("result")
            ?: return McpAnswer("", null, "MCP response without a result")
        if (result.optBoolean("isError", false)) {
            val text = mcpText(result)
            return McpAnswer("", null, text.ifBlank { "MCP tool error" })
        }
        return McpAnswer(mcpText(result), result.optJSONObject("structuredContent"), null)
    }

    private fun mcpText(result: JSONObject): String {
        val content = result.optJSONArray("content") ?: return ""
        val parts = ArrayList<String>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            val text = block.optString("text")
            if (text.isNotBlank()) parts += text
        }
        return parts.joinToString("\n")
    }

    // ── text-block results (Exa / Keenable) ─────────────────────────────────

    /**
     * Exa's and Keenable's MCP tools answer prose blocks, not JSON:
     *
     *     Title: Coroutines basics
     *     URL: https://kotlinlang.org/…
     *     Highlights:
     *     …snippet…
     *
     * Keenable prefixes each block with `[id.rank]` and calls the snippet
     * `Snippets:`. Both shapes parse here; blocks without a URL are dropped,
     * and preamble lines (Keenable's session id) are ignored.
     */
    fun parseTextBlocks(text: String, max: Int): List<WebSearchTool.Result> {
        val out = ArrayList<WebSearchTool.Result>()
        var title = ""
        var url = ""
        val snippet = StringBuilder()
        var inSnippet = false

        fun flush() {
            if (url.startsWith("http") && title.isNotBlank() && out.size < max) {
                out += WebSearchTool.Result(title, url, snippet.toString().trim())
            }
            title = ""
            url = ""
            snippet.setLength(0)
            inSnippet = false
        }

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            val titleMatch = TITLE_LINE.find(line)
            when {
                titleMatch != null -> {
                    flush()
                    title = titleMatch.groupValues[1].trim()
                }
                line.startsWith("URL:") -> url = line.removePrefix("URL:").trim()
                line.equals("Highlights:", true) || line.equals("Snippets:", true) ||
                    line.equals("Text:", true) || line.equals("Content:", true) -> inSnippet = true
                line.startsWith("Published:") || line.startsWith("Acquired:") ||
                    line.startsWith("Author:") || line.startsWith("session_id:") ||
                    line.startsWith("id:") -> Unit
                inSnippet && line.isNotEmpty() && line != "[...]" -> {
                    if (snippet.isNotEmpty()) snippet.append(' ')
                    snippet.append(line)
                }
            }
            if (out.size >= max) break
        }
        flush()
        return out.take(max)
    }

    private val TITLE_LINE = Regex("""^(?:\[[^\]]+\]\s*)?Title:\s*(.+)$""")

    /** Structured MCP content (`structuredContent.results`) as search rows, when present. */
    fun parseStructuredResults(structured: JSONObject?, max: Int): List<WebSearchTool.Result> {
        val arr: JSONArray = structured?.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<WebSearchTool.Result>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").trim()
            val title = o.optString("title").trim()
            if (url.isBlank() || title.isBlank()) continue
            val excerpts = o.optJSONArray("excerpts")
            val snippet = o.optString("snippet").ifBlank {
                if (excerpts != null && excerpts.length() > 0) excerpts.optString(0) else ""
            }
            out += WebSearchTool.Result(title, url, snippet.trim())
            if (out.size >= max) break
        }
        return out
    }
}
