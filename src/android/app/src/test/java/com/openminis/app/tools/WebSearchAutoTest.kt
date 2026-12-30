package com.openminis.app.tools

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auto mode + keyless tiers + reader fallback: parsers over recorded payload
 * shapes, tier/order/breaker rules, and the whole Auto call with fake
 * providers (no network).
 */
class WebSearchAutoTest {

    private fun row(title: String, url: String, snippet: String = ""): WebSearchTool.Result =
        WebSearchTool.Result(title, url, snippet)

    // ── MCP wire format ─────────────────────────────────────────────────────

    @Test
    fun `mcp json answer joins text blocks`() {
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[
            {"type":"text","text":"{\"results\":[{\"title\":\"T\",\"url\":\"https://t.example\",\"snippet\":\"s\"}]}"}
        ]}}"""
        val answer = WebSearchAuto.parseMcp(body)
        assertNull(answer.error)
        val rows = WebSearchTool.parseGenericSearchJson(answer.text, 5)
        assertEquals("https://t.example", rows.single().url)
    }

    @Test
    fun `mcp sse answer is read from data lines`() {
        val body = "event: message\r\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[" +
            "{\"type\":\"text\",\"text\":\"{\\\"success\\\":true,\\\"data\\\":{\\\"web\\\":[" +
            "{\\\"title\\\":\\\"FC\\\",\\\"url\\\":\\\"https://fc.example\\\",\\\"description\\\":\\\"d\\\"}]}}\"}]}}\r\n\r\n"
        val answer = WebSearchAuto.parseMcp(body)
        assertNull(answer.error)
        val rows = WebSearchTool.parseGenericSearchJson(answer.text, 5)
        assertEquals("https://fc.example", rows.single().url)
        assertEquals("d", rows.single().snippet)
    }

    @Test
    fun `mcp structured content wins and errors surface`() {
        val structured = """{"jsonrpc":"2.0","id":1,"result":{
            "content":[{"type":"text","text":"prose"}],
            "structuredContent":{"results":[
              {"title":"P","url":"https://p.example","excerpts":["excerpt one"]}
            ]}}}"""
        val answer = WebSearchAuto.parseMcp(structured)
        val rows = WebSearchAuto.parseStructuredResults(answer.structured, 5)
        assertEquals("excerpt one", rows.single().snippet)

        val error = WebSearchAuto.parseMcp(
            """{"jsonrpc":"2.0","error":{"code":-32000,"message":"You've hit Exa's free MCP rate limit."},"id":1}""",
        )
        assertTrue(error.error!!.contains("rate limit"))
        assertEquals(
            WebSearchAuto.FailureClass.QUOTA,
            WebSearchAuto.classify(null, error.error),
        )
    }

    @Test
    fun `mcp request is a single tools call`() {
        val req = JSONObject(WebSearchAuto.mcpRequest("web_search_exa", JSONObject().put("query", "q")))
        assertEquals("tools/call", req.getString("method"))
        assertEquals("web_search_exa", req.getJSONObject("params").getString("name"))
    }

    // ── text-block results (Exa / Keenable shapes) ──────────────────────────

    @Test
    fun `exa text blocks parse title url highlights`() {
        val text = """
            Title: Coroutines basics
            URL: https://kotlinlang.org/docs/coroutines-basics.html
            Published: 2026-12-01
            Highlights:
            A coroutine is a suspendable computation.
            [...]

            Title: Second
            URL: https://second.example/page
            Text:
            Second snippet here.
        """.trimIndent()
        val rows = WebSearchAuto.parseTextBlocks(text, 5)
        assertEquals(2, rows.size)
        assertEquals("Coroutines basics", rows[0].title)
        assertTrue(rows[0].snippet.contains("suspendable"))
        assertEquals("https://second.example/page", rows[1].url)
    }

    @Test
    fun `keenable blocks skip the session preamble`() {
        val text = """
            session_id: ks_abc (send this as session_id on your next Keenable search or fetch call)
            id: srh_xyz (this call's id)

            [srh_xyz.1] Title: Coroutines basics | Kotlin
            URL: https://kotlinlang.org/docs/coroutines-basics.html
            Acquired: 2026-12-15
            Snippets:
            To create applications that perform multiple tasks at once, a concept known as concurrency.
        """.trimIndent()
        val rows = WebSearchAuto.parseTextBlocks(text, 5)
        assertEquals(1, rows.size)
        assertEquals("Coroutines basics | Kotlin", rows[0].title)
        assertTrue(rows[0].snippet.contains("concurrency"))
    }

    @Test
    fun `anysearch non-zero code is an error not an empty page`() {
        val ok = """{"code":0,"message":"success","data":{"results":[
            {"title":"A","url":"https://a.example","snippet":"s"}]}}"""
        assertEquals("https://a.example", WebSearchTool.parseAnySearchJson(ok, 5).single().url)
        val bad = """{"code":1001,"message":"quota exhausted","data":null}"""
        val error = runCatching { WebSearchTool.parseAnySearchJson(bad, 5) }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("quota"))
    }

    @Test
    fun `mojeek html parses title links with snippets`() {
        val html = """
            <ul class="results-standard">
            <li><a class="title" href="https://mojeek.example/page">A <em>Title</em></a>
            <p class="s">The snippet text.</p></li>
            <li><a class="title" href="https://www.mojeek.com/about">Internal</a></li>
            </ul>
        """.trimIndent()
        val rows = WebSearchTool.parseMojeekHtml(html, 5)
        assertEquals(1, rows.size)
        assertEquals("A Title", rows[0].title)
        assertEquals("The snippet text.", rows[0].snippet)
    }

    // ── tier resolution ─────────────────────────────────────────────────────

    @Test
    fun `dual providers are never not configured`() {
        val free = WebSearchAuto.Access.KEY_OR_FREE
        assertEquals(WebSearchAuto.Tier.FREE, WebSearchAuto.resolveTier(free, hasKey = false, hasFreeTier = true))
        assertEquals(WebSearchAuto.Tier.KEYED, WebSearchAuto.resolveTier(free, hasKey = true, hasFreeTier = true))
        assertEquals(
            WebSearchAuto.Tier.NOT_CONFIGURED,
            WebSearchAuto.resolveTier(free, hasKey = false, hasFreeTier = false),
        )
        val auto = WebSearchAuto.Access.FREE_FIRST
        assertEquals(
            WebSearchAuto.Tier.FREE_THEN_KEYED,
            WebSearchAuto.resolveTier(auto, hasKey = true, hasFreeTier = true),
        )
        assertEquals(WebSearchAuto.Tier.FREE, WebSearchAuto.resolveTier(auto, hasKey = false, hasFreeTier = true))
        // No free tier (key-only provider promoted into Auto): the key is used.
        assertEquals(WebSearchAuto.Tier.KEYED, WebSearchAuto.resolveTier(auto, hasKey = true, hasFreeTier = false))
    }

    @Test
    fun `keyed retry only after quota auth or bot wall`() {
        assertTrue(WebSearchAuto.retryKeyedAfterFree(WebSearchAuto.FailureClass.QUOTA))
        assertTrue(WebSearchAuto.retryKeyedAfterFree(WebSearchAuto.FailureClass.AUTH))
        assertTrue(WebSearchAuto.retryKeyedAfterFree(WebSearchAuto.FailureClass.BOT_WALL))
        assertFalse(WebSearchAuto.retryKeyedAfterFree(WebSearchAuto.FailureClass.EMPTY))
        assertFalse(WebSearchAuto.retryKeyedAfterFree(WebSearchAuto.FailureClass.TRANSIENT))
    }

    @Test
    fun `every dual engine is flagged and keenable mojeek wikipedia exist`() {
        val byId = WebSearchSettings.Engine.entries.associateBy { it.id }
        for (id in listOf("exa", "parallel", "firecrawl", "tinyfish", "tavily", "anysearch", "keenable", "you")) {
            assertTrue(id, byId.getValue(id).keylessTier)
        }
        for (id in listOf("mojeek", "wikipedia", "keenable")) {
            assertFalse(id, byId.getValue(id).needsKey)
        }
        assertEquals(30, WebSearchSettings.Engine.entries.size)
    }

    // ── failure classification + breaker ────────────────────────────────────

    @Test
    fun `failures classify by status and text`() {
        assertEquals(WebSearchAuto.FailureClass.QUOTA, WebSearchAuto.classify(429, "rate limited (HTTP 429)"))
        assertEquals(WebSearchAuto.FailureClass.QUOTA, WebSearchAuto.classify(402, "payment required"))
        assertEquals(WebSearchAuto.FailureClass.AUTH, WebSearchAuto.classify(401, "unauthorized"))
        assertEquals(WebSearchAuto.FailureClass.BOT_WALL, WebSearchAuto.classify(403, "forbidden"))
        assertEquals(WebSearchAuto.FailureClass.BOT_WALL, WebSearchAuto.classify(202, "anomaly"))
        assertEquals(
            WebSearchAuto.FailureClass.BOT_WALL,
            WebSearchAuto.classify(null, "DuckDuckGo blocked this client."),
        )
        assertEquals(WebSearchAuto.FailureClass.INVALID, WebSearchAuto.classify(400, "bad request"))
        assertEquals(WebSearchAuto.FailureClass.EMPTY, WebSearchAuto.classify(null, "exa returned no results"))
        assertEquals(
            WebSearchAuto.FailureClass.NOT_CONFIGURED,
            WebSearchAuto.classify(null, "brave API key is not configured"),
        )
        assertEquals(WebSearchAuto.FailureClass.TRANSIENT, WebSearchAuto.classify(503, "server error (HTTP 503)"))
        // Status embedded in the error text is read when no code is carried.
        assertEquals(WebSearchAuto.FailureClass.QUOTA, WebSearchAuto.classify(null, "rate limited (HTTP 429, retry after 60s)"))
    }

    @Test
    fun `cooldowns follow the failure class`() {
        var now = 1_000_000L
        val cd = EngineCooldown(clock = { now })
        // Quota rests immediately, honouring Retry-After.
        cd.recordFailureClass("exa", WebSearchAuto.FailureClass.QUOTA, retryAfterMs = 120_000L)
        assertTrue(cd.isCooling("exa"))
        now += 61_000L
        assertTrue(cd.isCooling("exa"))
        now += 60_000L
        assertFalse(cd.isCooling("exa"))
        // Bot wall: a minute. Auth: ten minutes.
        cd.recordFailureClass("ddg", WebSearchAuto.FailureClass.BOT_WALL)
        assertTrue(cd.isCooling("ddg"))
        now += 61_000L
        assertFalse(cd.isCooling("ddg"))
        cd.recordFailureClass("brave", WebSearchAuto.FailureClass.AUTH)
        now += 61_000L
        assertTrue(cd.isCooling("brave"))
        // Empty / invalid / not-configured never rest an engine.
        cd.recordFailureClass("mojeek", WebSearchAuto.FailureClass.EMPTY)
        cd.recordFailureClass("kagi", WebSearchAuto.FailureClass.INVALID)
        assertFalse(cd.isCooling("mojeek"))
        assertFalse(cd.isCooling("kagi"))
        // Transient needs three in a row (the default threshold).
        cd.recordFailureClass("tavily", WebSearchAuto.FailureClass.TRANSIENT)
        cd.recordFailureClass("tavily", WebSearchAuto.FailureClass.TRANSIENT)
        assertFalse(cd.isCooling("tavily"))
        cd.recordFailureClass("tavily", WebSearchAuto.FailureClass.TRANSIENT)
        assertTrue(cd.isCooling("tavily"))
        // Success clears everything.
        cd.recordSuccess("brave")
        assertFalse(cd.isCooling("brave"))
    }

    // ── pool + ordering ─────────────────────────────────────────────────────

    @Test
    fun `pool promotes explicitly enabled keyed providers`() {
        val pool = WebSearchAuto.buildPool(
            freeCapable = listOf("parallel", "bing_local"),
            configuredKeyedOnly = listOf("brave", "serper"),
            explicitlyEnabled = listOf("brave", "ddg"),
        )
        assertEquals(listOf("brave"), pool.promoted)
        assertEquals(listOf("serper"), pool.keyed)
        assertEquals(listOf("parallel", "bing_local", "brave", "serper"), pool.all)
    }

    @Test
    fun `ordering follows base priority then health then query fit`() {
        val health = WebSearchAuto.Health()
        val candidates = listOf("ddg", "exa", "parallel", "bing_local", "anysearch")
        val plain = WebSearchAuto.orderCandidates(candidates, "kotlin coroutines", null, emptySet(), emptySet(), health)
        assertEquals(listOf("parallel", "anysearch", "bing_local", "exa", "ddg"), plain)
        // CJK query: Bing/AnySearch lead.
        val cjk = WebSearchAuto.orderCandidates(candidates, "协程 教程", null, emptySet(), emptySet(), health)
        assertTrue(cjk.take(2).toSet() == setOf("bing_local", "anysearch"))
        // Recency: time-capable engines lead.
        val fresh = WebSearchAuto.orderCandidates(candidates, "kotlin news", "day", emptySet(), emptySet(), health)
        assertTrue(fresh.take(3).containsAll(listOf("bing_local", "exa", "ddg")))
        // Explicitly enabled beats everything; cooling sinks to the end.
        val explicit = WebSearchAuto.orderCandidates(candidates, "kotlin", null, setOf("ddg"), setOf("parallel"), health)
        assertEquals("ddg", explicit.first())
        assertEquals("parallel", explicit.last())
        // Health: a repeatedly failing fast provider sinks below a healthy one.
        repeat(4) { health.record("parallel", ok = false, latencyMs = 300L) }
        repeat(4) { health.record("anysearch", ok = true, latencyMs = 900L) }
        val byHealth = WebSearchAuto.orderCandidates(
            listOf("parallel", "anysearch"), "kotlin", null, emptySet(), emptySet(), health,
        )
        assertEquals(listOf("anysearch", "parallel"), byHealth)
    }

    // ── the whole Auto call, fake providers ─────────────────────────────────

    private fun autoSetup(
        free: List<String>,
        keyed: List<String> = emptyList(),
        enabled: List<String> = listOf("ddg", "bing_local"),
    ): WebSearchTool.SearchSetup = WebSearchTool.SearchSetup(
        enabled = enabled,
        parallel = false,
        lastResort = false,
        timeoutSeconds = 10,
        mode = WebSearchMulti.MODE_AUTO,
        autoPool = WebSearchAuto.buildPool(free, keyed, enabled),
    )

    private fun args(query: String): String = "{\"tool_title\":\"t\",\"query\":\"" + query + "\"}"

    @Test
    fun `auto fans out free first and does not spend keyed quota when healthy`() {
        WebSearchTool.resetState()
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { id, _, _ ->
            asked.add(id)
            Pair(
                (1..4).map { n -> row("$id $n", "https://$id.example/$n", "s") },
                null as String?,
            )
        }
        val setup = autoSetup(
            free = listOf("parallel", "firecrawl", "tinyfish", "anysearch", "keenable", "bing_local"),
            keyed = listOf("brave"),
        )
        val r = WebSearchTool.executeWith(args("auto healthy"), null, setup, searcher)
        assertTrue(r.output, r.success)
        assertTrue(r.output, r.output.startsWith("web_search (auto) results"))
        // Wave one only: four free providers, no keyed brave, no serial rest.
        assertEquals(4, asked.size)
        assertFalse(asked.contains("brave"))
        assertTrue(r.output, r.output.contains("[parallel]") || r.output.contains("parallel"))
        WebSearchTool.resetState()
    }

    @Test
    fun `auto walks the rest of the pool and keyed last when thin`() {
        WebSearchTool.resetState()
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { id, _, _ ->
            asked.add(id)
            when (id) {
                "brave" -> Pair(listOf(row("Brave hit", "https://brave.example/1", "b")), null as String?)
                "keenable" -> Pair(listOf(row("Keenable hit", "https://keenable.example/1", "k")), null as String?)
                else -> Pair(emptyList<WebSearchTool.Result>(), "rate limited (HTTP 429)" as String?)
            }
        }
        val setup = autoSetup(
            free = listOf("parallel", "firecrawl", "tinyfish", "anysearch", "keenable"),
            keyed = listOf("brave"),
        )
        val r = WebSearchTool.executeWith(args("auto thin"), null, setup, searcher)
        assertTrue(r.output, r.success)
        // Keyed brave is asked only after the free pool, and results merge.
        assertTrue(asked.indexOf("brave") > asked.indexOf("keenable"))
        assertTrue(r.output, r.output.contains("Brave hit"))
        assertTrue(r.output, r.output.contains("Keenable hit"))
        WebSearchTool.resetState()
    }

    @Test
    fun `auto with every provider failing names them and rests quota failures`() {
        WebSearchTool.resetState()
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { _, _, _ ->
            Pair(emptyList<WebSearchTool.Result>(), "rate limited (HTTP 429)" as String?)
        }
        val setup = autoSetup(free = listOf("parallel", "exa"))
        val r = WebSearchTool.executeWith(args("auto all fail"), null, setup, searcher)
        assertFalse(r.success)
        assertTrue(r.output, r.output.contains("parallel: rate limited"))
        assertTrue(r.output, r.output.contains("exa: rate limited"))
        WebSearchTool.resetState()
    }

    // ── reader fallback gating + parsing ────────────────────────────────────

    @Test
    fun `reader fallback only for bare public gets`() {
        fun eligible(
            url: String = "https://example.com/page",
            method: String = "GET",
            headers: Map<String, String> = emptyMap(),
            body: String = "",
            format: String = "markdown",
            rendered: Boolean = false,
            enabled: Boolean = true,
        ): Boolean = WebFetchTool.readerEligible(url, method, headers, body, format, rendered, enabled)

        assertTrue(eligible())
        assertFalse(eligible(method = "POST", body = "{}"))
        assertFalse(eligible(headers = mapOf("Authorization" to "Bearer x")))
        assertFalse(eligible(format = "html"))
        assertFalse(eligible(format = "json"))
        assertFalse(eligible(rendered = true))
        assertFalse(eligible(enabled = false))
        assertFalse(eligible(url = "http://192.168.1.1/admin"))
        assertFalse(eligible(url = "http://localhost:8080/"))
        assertFalse(eligible(url = "https://example.com/page?token=secret-value"))
        assertTrue(eligible(url = "https://example.com/page?utm_source=x"))
    }

    @Test
    fun `shell detection and failure taxonomy`() {
        assertTrue(WebFetchTool.looksLikeShell(""))
        assertTrue(WebFetchTool.looksLikeShell("Enable JavaScript to run this app."))
        assertFalse(WebFetchTool.looksLikeShell("word ".repeat(200)))
        assertTrue(WebFetchTool.failureTaxonomy(429, "HTTP 429").startsWith("Retryable: yes"))
        assertTrue(WebFetchTool.failureTaxonomy(404, "HTTP 404").startsWith("Retryable: no"))
        assertTrue(WebFetchTool.failureTaxonomy(null, "timed out after 45s").startsWith("Retryable: yes"))
    }

    @Test
    fun `jina and parallel reader payloads parse`() {
        val jina = "Title: Example Domain\nURL Source: https://example.com/\n" +
            "Published Time: Fri, 18 Dec 2026 04:09:45 GMT\n\nMarkdown Content:\n" +
            "This domain is for use in documentation examples without needing permission. ".repeat(3)
        val parsed = WebFetchTool.parseJinaReader(jina)!!
        assertTrue(parsed.first.contains("Example Domain"))
        assertTrue(parsed.second.contains("documentation examples"))
        assertNull(WebFetchTool.parseJinaReader("Markdown Content:\nshort"))

        val parallel = """{"extract_id":"x","results":[{"url":"https://example.com",
            "title":"Example Domain","excerpts":["${"Excerpt text here. ".repeat(10)}"]}]}"""
        val p = WebFetchTool.parseParallelFetch(parallel)!!
        assertTrue(p.first.contains("Example Domain"))
        assertTrue(p.second.contains("Excerpt text"))
        assertNull(WebFetchTool.parseParallelFetch("not json"))
    }

    @Test
    fun `charset honours bom and xml declaration`() {
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x68, 0x00)
        assertEquals(Charsets.UTF_16LE, WebFetchTool.detectCharset("text/html; charset=utf-8", utf16))
        val bom8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 0x68)
        assertEquals(Charsets.UTF_8, WebFetchTool.detectCharset("text/html; charset=iso-8859-1", bom8))
        val xml = "<?xml version=\"1.0\" encoding=\"windows-1252\"?><feed/>".toByteArray(Charsets.ISO_8859_1)
        assertEquals("windows-1252", WebFetchTool.detectCharset("application/xml", xml).name().lowercase())
    }

    @Test
    fun `html metadata reads title published author`() {
        val html = """<html><head><title>Fallback Title</title>
            <meta property="og:title" content="Real Title">
            <meta property="article:published_time" content="2026-12-19T10:00:00Z">
            <meta name="author" content="Jane Doe"></head><body>x</body></html>"""
        val meta = WebFetchTool.htmlMetadata(html)
        assertTrue(meta, meta.contains("Title: Real Title"))
        assertTrue(meta, meta.contains("Published: 2026-12-19"))
        assertTrue(meta, meta.contains("Author: Jane Doe"))
        assertEquals("", WebFetchTool.htmlMetadata("<html><body>no head</body></html>"))
    }

    @Test
    fun `deep defaults to more results, explicit max wins`() {
        // Omitted max_results: deep must not silently return the usual five.
        assertEquals(12, WebSearchTool.resolveMaxResults(null, "deep"))
        assertEquals(5, WebSearchTool.resolveMaxResults(null, "balanced"))
        assertEquals(5, WebSearchTool.resolveMaxResults(null, "fast"))
        // Explicit values win, capped by depth.
        assertEquals(3, WebSearchTool.resolveMaxResults(3, "deep"))
        assertEquals(20, WebSearchTool.resolveMaxResults(50, "deep"))
        assertEquals(8, WebSearchTool.resolveMaxResults(50, "balanced"))
        assertEquals(1, WebSearchTool.resolveMaxResults(0, "deep"))
    }

    @Test
    fun `pdf detection by type or name`() {
        assertTrue(WebFetchTool.isPdf("https://x.example/doc", "application/pdf"))
        assertTrue(WebFetchTool.isPdf("https://x.example/doc.PDF?dl=1", "application/octet-stream"))
        assertFalse(WebFetchTool.isPdf("https://x.example/page", "text/html"))
    }
}
