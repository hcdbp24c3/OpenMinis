package com.openminis.app.tools

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-websearch] Several search providers at once: list, modes, fusion, provenance, secrets. */
class WebSearchMultiTest {

    private val ids: List<String> = listOf("ddg", "bing_local", "searxng", "custom", "tavily", "brave", "exa")

    private fun entry(id: String, enabled: Boolean): WebSearchMulti.ProviderEntry =
        WebSearchMulti.ProviderEntry(id, enabled)

    private fun row(title: String, url: String, snippet: String = ""): WebSearchTool.Result =
        WebSearchTool.Result(title, url, snippet)

    // ── list storage ────────────────────────────────────────────────────────

    @Test
    fun `the list survives a round trip`() {
        val list = listOf(entry("tavily", true), entry("ddg", true), entry("brave", false))
        assertEquals("tavily:1,ddg:1,brave:0", WebSearchMulti.encode(list))
        assertEquals(list, WebSearchMulti.decode(WebSearchMulti.encode(list)))
    }

    @Test
    fun `decoding tolerates junk`() {
        assertEquals(emptyList<WebSearchMulti.ProviderEntry>(), WebSearchMulti.decode(null))
        assertEquals(emptyList<WebSearchMulti.ProviderEntry>(), WebSearchMulti.decode("  "))
        assertEquals(
            listOf(entry("ddg", true), entry("brave", false), entry("exa", true)),
            WebSearchMulti.decode(" DDG:1 ,, brave:x , :1, exa "),
        )
    }

    @Test
    fun `normalising drops unknown and repeated ids and appends new engines off`() {
        val stored = listOf(entry("brave", true), entry("gone", true), entry("ddg", false), entry("brave", false))
        val out = WebSearchMulti.normalize(stored, ids)
        assertEquals(ids.size, out.size)
        assertEquals(entry("brave", true), out[0])
        assertEquals(entry("ddg", false), out[1])
        assertEquals(ids.toSet(), out.map { it.id }.toSet())
        assertEquals(listOf("brave"), WebSearchMulti.enabledIds(out))
    }

    // ── migration from the single-engine setting ────────────────────────────

    @Test
    fun `a keyed choice with fallback migrates to the old chain`() {
        val out = WebSearchMulti.migrate("tavily", true, true, listOf("tavily", "brave"), ids)
        assertEquals(listOf("tavily", "brave", "ddg", "bing_local"), WebSearchMulti.enabledIds(out))
        assertEquals(ids.size, out.size)
        assertEquals(ids.toSet(), out.map { it.id }.toSet())
    }

    @Test
    fun `a keyless choice does not enable keyed engines`() {
        val out = WebSearchMulti.migrate("searxng", false, true, listOf("tavily", "brave"), ids)
        assertEquals(listOf("searxng", "ddg", "bing_local"), WebSearchMulti.enabledIds(out))
    }

    @Test
    fun `fallback off migrates to the chosen engine only`() {
        val out = WebSearchMulti.migrate("brave", true, false, listOf("tavily", "brave"), ids)
        assertEquals(listOf("brave"), WebSearchMulti.enabledIds(out))
    }

    @Test
    fun `no or unknown choice migrates to the default chain`() {
        assertEquals(
            listOf("ddg", "bing_local"),
            WebSearchMulti.enabledIds(WebSearchMulti.migrate(null, false, true, emptyList(), ids)),
        )
        assertEquals(
            listOf("ddg", "bing_local"),
            WebSearchMulti.enabledIds(WebSearchMulti.migrate("nope", true, true, listOf("tavily"), ids)),
        )
    }

    @Test
    fun `migration matches the old engine order for every real engine`() {
        val all = WebSearchSettings.allEngineIds()
        val keyed = listOf("tavily", "brave")
        for (engine in WebSearchSettings.Engine.entries) {
            val expected = WebSearchPolicy.engineOrder(engine.id, engine.needsKey, keyed, true)
            val out = WebSearchMulti.migrate(engine.id, engine.needsKey, true, keyed, all)
            assertEquals(engine.id, expected, WebSearchMulti.enabledIds(out))
            assertEquals(engine.id, all.size, out.size)
        }
    }

    // ── editing ─────────────────────────────────────────────────────────────

    @Test
    fun `enabling appends to the enabled block and disabling leaves it`() {
        val list = listOf(entry("ddg", true), entry("bing_local", true), entry("tavily", false), entry("brave", false))
        val on = WebSearchMulti.setEnabled(list, "brave", true)
        assertEquals(listOf("ddg", "bing_local", "brave"), WebSearchMulti.enabledIds(on))
        assertEquals(4, on.size)
        val off = WebSearchMulti.setEnabled(on, "ddg", false)
        assertEquals(listOf("bing_local", "brave"), WebSearchMulti.enabledIds(off))
        assertEquals(4, off.size)
        assertEquals(list, WebSearchMulti.setEnabled(list, "ddg", true))
        assertEquals(list, WebSearchMulti.setEnabled(list, "missing", true))
    }

    @Test
    fun `moving reorders only among the enabled providers`() {
        val list = listOf(entry("ddg", true), entry("brave", true), entry("exa", true), entry("tavily", false))
        assertEquals(listOf("brave", "ddg", "exa"), WebSearchMulti.enabledIds(WebSearchMulti.move(list, "brave", -1)))
        assertEquals(listOf("ddg", "exa", "brave"), WebSearchMulti.enabledIds(WebSearchMulti.move(list, "brave", 1)))
        assertEquals(list, WebSearchMulti.move(list, "ddg", -1))
        assertEquals(list, WebSearchMulti.move(list, "exa", 1))
        assertEquals(list, WebSearchMulti.move(list, "tavily", -1))
        assertEquals(4, WebSearchMulti.move(list, "brave", 1).size)
    }

    // ── which providers a call uses ─────────────────────────────────────────

    @Test
    fun `fallback order keeps the first and skips resting later providers`() {
        assertEquals(
            listOf("tavily", "ddg"),
            WebSearchMulti.fallbackOrder(listOf("tavily", "brave", "ddg"), setOf("tavily", "brave")),
        )
        assertEquals(
            listOf("tavily", "brave", "ddg"),
            WebSearchMulti.fallbackOrder(listOf("tavily", "brave", "ddg"), setOf("brave", "ddg")),
        )
        assertEquals(listOf("ddg"), WebSearchMulti.fallbackOrder(listOf("ddg"), setOf("ddg")))
        assertEquals(emptyList<String>(), WebSearchMulti.fallbackOrder(emptyList(), emptySet()))
    }

    @Test
    fun `the parallel set skips resting providers fails open and is capped`() {
        assertEquals(listOf("a", "c"), WebSearchMulti.parallelSet(listOf("a", "b", "c"), setOf("b")))
        assertEquals(listOf("a", "b"), WebSearchMulti.parallelSet(listOf("a", "b"), setOf("a", "b")))
        assertEquals(listOf("a", "b"), WebSearchMulti.parallelSet(listOf("a", "b", "c"), emptySet(), 2))
        val many = listOf("a", "b", "c", "d", "e", "f", "g", "h")
        assertEquals(WebSearchMulti.MAX_PARALLEL_PROVIDERS, WebSearchMulti.parallelSet(many, emptySet()).size)
    }

    @Test
    fun `the cache scope separates mode provider set and order`() {
        val fallback = WebSearchMulti.cacheScope("fallback", listOf("ddg", "brave"))
        assertNotEquals(fallback, WebSearchMulti.cacheScope("parallel", listOf("ddg", "brave")))
        assertNotEquals(fallback, WebSearchMulti.cacheScope("fallback", listOf("brave", "ddg")))
        assertNotEquals(fallback, WebSearchMulti.cacheScope("fallback", listOf("ddg")))
        assertEquals(fallback, WebSearchMulti.cacheScope("FALLBACK", listOf("ddg", "brave")))
        assertNotEquals(fallback, WebSearchMulti.cacheScope("something else", listOf("ddg", "brave")))
        assertTrue(WebSearchMulti.cacheScope("something else", listOf("ddg", "brave")).startsWith("auto:"))
        assertFalse(fallback.contains("|"))
        val plain = WebSearchTool.SearchOptions()
        assertNotEquals(
            WebSearchTool.searchCacheKey(fallback, true, 5, 0, plain, "q"),
            WebSearchTool.searchCacheKey(WebSearchMulti.cacheScope("parallel", listOf("ddg", "brave")), true, 5, 0, plain, "q"),
        )
    }

    @Test
    fun `mode and timeout normalise to safe values`() {
        assertEquals("parallel", WebSearchMulti.normalizeMode(" Parallel "))
        // Absent/unknown = never chosen = Auto; explicit choices are preserved.
        assertEquals("auto", WebSearchMulti.normalizeMode(null))
        assertEquals("auto", WebSearchMulti.normalizeMode("x"))
        assertEquals("fallback", WebSearchMulti.normalizeMode(" Fallback "))
        assertEquals("auto", WebSearchMulti.normalizeMode("auto"))
        assertEquals(WebSearchMulti.MIN_TIMEOUT_SECONDS, WebSearchMulti.clampTimeoutSeconds(0))
        assertEquals(WebSearchMulti.MAX_TIMEOUT_SECONDS, WebSearchMulti.clampTimeoutSeconds(999))
        assertEquals(12, WebSearchMulti.clampTimeoutSeconds(12))
    }

    // ── fusion ──────────────────────────────────────────────────────────────

    @Test
    fun `a document two providers agree on outranks single hits`() {
        val a = WebSearchMulti.ProviderResults(
            "brave",
            listOf(row("A1", "https://one.example/a"), row("Shared", "https://shared.example/doc", "from brave")),
        )
        val b = WebSearchMulti.ProviderResults(
            "ddg",
            listOf(row("B1", "https://two.example/b"), row("Shared again", "https://shared.example/doc")),
        )
        val fused = WebSearchMulti.fuse(listOf(a, b))
        assertEquals(3, fused.size)
        assertEquals("https://shared.example/doc", fused[0].result.url)
        assertEquals(listOf("brave", "ddg"), fused[0].providers)
        assertEquals("Shared", fused[0].result.title)
        // Equal scores keep first-met order: brave's top hit before ddg's.
        assertEquals("https://one.example/a", fused[1].result.url)
        assertEquals(listOf("brave"), fused[1].providers)
        assertEquals("https://two.example/b", fused[2].result.url)
        assertEquals(listOf("ddg"), fused[2].providers)
        assertTrue(fused[0].score > fused[1].score)
        assertEquals(fused[1].score, fused[2].score, 1e-12)
    }

    @Test
    fun `fusion dedups on the canonical url and borrows a missing snippet`() {
        val a = WebSearchMulti.ProviderResults("brave", listOf(row("Doc", "https://www.example.com/page/?utm_source=x")))
        val b = WebSearchMulti.ProviderResults("ddg", listOf(row("Doc", "https://example.com/page", "the text")))
        val fused = WebSearchMulti.fuse(listOf(a, b))
        assertEquals(1, fused.size)
        assertEquals(listOf("brave", "ddg"), fused[0].providers)
        assertEquals("the text", fused[0].result.snippet)
        assertFalse(fused[0].result.url.contains("utm_source"))
    }

    @Test
    fun `a provider repeating a document votes once`() {
        val a = WebSearchMulti.ProviderResults(
            "brave",
            listOf(row("Dup", "https://dup.example/x"), row("Dup", "https://dup.example/x/"), row("Other", "https://o.example/")),
        )
        val fused = WebSearchMulti.fuse(listOf(a))
        assertEquals(2, fused.size)
        assertEquals(listOf("brave"), fused[0].providers)
        assertEquals(1.0 / 61.0, fused[0].score, 1e-12)
        assertEquals(1.0 / 62.0, fused[1].score, 1e-12)
    }

    @Test
    fun `fusing nothing or one empty list is empty`() {
        assertTrue(WebSearchMulti.fuse(emptyList()).isEmpty())
        assertTrue(WebSearchMulti.fuse(listOf(WebSearchMulti.ProviderResults("ddg", emptyList()))).isEmpty())
    }

    @Test
    fun `rank matters within one provider`() {
        val a = WebSearchMulti.ProviderResults(
            "ddg",
            listOf(row("1", "https://a.example/1"), row("2", "https://a.example/2"), row("3", "https://a.example/3")),
        )
        assertEquals(
            listOf("https://a.example/1", "https://a.example/2", "https://a.example/3"),
            WebSearchMulti.fuse(listOf(a)).map { it.result.url },
        )
    }

    // ── provenance and summaries ────────────────────────────────────────────

    @Test
    fun `provenance is one compact tag`() {
        assertEquals("[brave+ddg]", WebSearchMulti.provenanceTag(listOf("brave", "ddg")))
        assertEquals("[ddg]", WebSearchMulti.provenanceTag(listOf("ddg")))
        assertEquals("", WebSearchMulti.provenanceTag(emptyList()))
    }

    @Test
    fun `the outcome summary names who answered failed and timed out`() {
        val outcomes = listOf(
            WebSearchMulti.ProviderOutcome("brave", listOf(row("a", "https://a.example/")), null, 840L),
            WebSearchMulti.ProviderOutcome("tavily", emptyList(), "rate limited (HTTP 429)", 300L),
            WebSearchMulti.ProviderOutcome("exa", emptyList(), "timed out", 10_000L, timedOut = true),
            WebSearchMulti.ProviderOutcome("ddg", emptyList(), null, 100L),
        )
        assertEquals(
            "brave 1 in 0.8s; tavily failed (rate limited (HTTP 429)); exa timed out after 10s; ddg failed (no results)",
            WebSearchMulti.outcomeSummary(outcomes, 10),
        )
    }

    @Test
    fun `seconds are formatted without a locale`() {
        assertEquals("0.0s", WebSearchMulti.formatSeconds(0L))
        assertEquals("0.8s", WebSearchMulti.formatSeconds(840L))
        assertEquals("1.0s", WebSearchMulti.formatSeconds(950L))
        assertEquals("12.3s", WebSearchMulti.formatSeconds(12_349L))
        assertEquals("0.0s", WebSearchMulti.formatSeconds(-5L))
    }

    @Test
    fun `the test summary shows count and latency or the reason`() {
        assertEquals("3 results in 0.8s", WebSearchMulti.testSummary(3, 800L, null))
        assertEquals("1 result in 1.2s", WebSearchMulti.testSummary(1, 1_200L, null))
        assertEquals("Failed after 0.3s: unauthorized (HTTP 401)", WebSearchMulti.testSummary(0, 300L, "unauthorized (HTTP 401)"))
        assertEquals("Failed after 0.3s: no results", WebSearchMulti.testSummary(0, 300L, null))
    }

    // ── secrets ─────────────────────────────────────────────────────────────

    @Test
    fun `credentials are blanked out of error text`() {
        val secret = "sample-credential-0001"
        val text = "HTTP 401: invalid key $secret for https://api.example/search?token=$secret"
        val out = WebSearchMulti.redact(text, listOf(secret))
        assertFalse(out.contains(secret))
        assertTrue(out.contains("[redacted]"))
        assertTrue(out.startsWith("HTTP 401: invalid key "))
    }

    @Test
    fun `the url-encoded and bearer spellings are blanked too`() {
        val secret = "user name:p@ss/word"
        val encoded = java.net.URLEncoder.encode(secret, "UTF-8")
        val out = WebSearchMulti.redact("no protocol: example/search?auth=$encoded", listOf(secret))
        assertFalse(out.contains(encoded))
        val bearer = WebSearchMulti.redact("rejected: placeholder-value-77", listOf("Bearer placeholder-value-77"))
        assertFalse(bearer.contains("placeholder-value-77"))
    }

    @Test
    fun `redaction leaves text alone when there is nothing to hide`() {
        assertEquals("plain error", WebSearchMulti.redact("plain error", emptyList()))
        assertEquals("plain error", WebSearchMulti.redact("plain error", listOf("", "ab")))
        assertEquals("", WebSearchMulti.redact(null, listOf("whatever-secret")))
    }

    // ── running side by side ────────────────────────────────────────────────

    @Test
    fun `parallel run returns partial results when some providers fail`() {
        val outcomes = WebSearchMulti.runParallel(listOf("good", "empty", "broken"), 20_000L) { id ->
            when (id) {
                "good" -> Pair(listOf(row("G", "https://good.example/")), null as String?)
                "empty" -> Pair(emptyList<WebSearchTool.Result>(), "good-for-nothing returned no results" as String?)
                else -> throw IllegalStateException("boom")
            }
        }
        assertEquals(listOf("good", "empty", "broken"), outcomes.map { it.id })
        assertEquals(1, outcomes[0].results.size)
        assertFalse(outcomes[0].timedOut)
        assertTrue(outcomes[1].results.isEmpty())
        assertEquals("good-for-nothing returned no results", outcomes[1].error)
        assertTrue(outcomes[2].results.isEmpty())
        assertEquals("boom", outcomes[2].error)
        assertFalse(outcomes[2].timedOut)
    }

    @Test
    fun `a provider slower than the deadline is left out not waited for`() {
        val started = System.currentTimeMillis()
        val outcomes = WebSearchMulti.runParallel(listOf("fast", "slow"), 1_500L) { id ->
            if (id == "slow") {
                try {
                    Thread.sleep(60_000L)
                } catch (_: InterruptedException) {
                }
            }
            Pair(listOf(row(id, "https://$id.example/")), null as String?)
        }
        val elapsed = System.currentTimeMillis() - started
        assertEquals(2, outcomes.size)
        assertEquals(1, outcomes[0].results.size)
        assertFalse(outcomes[0].timedOut)
        assertTrue(outcomes[1].timedOut)
        assertTrue(outcomes[1].results.isEmpty())
        assertTrue("waited ${elapsed}ms", elapsed < 30_000L)
    }

    @Test
    fun `no providers means no work`() {
        val outcomes = WebSearchMulti.runParallel(emptyList(), 1_000L) { _ ->
            Pair(emptyList<WebSearchTool.Result>(), null as String?)
        }
        assertTrue(outcomes.isEmpty())
    }

    // ── the whole call, with fake providers (no network) ────────────────────

    private fun setup(enabled: List<String>, parallel: Boolean): WebSearchTool.SearchSetup =
        WebSearchTool.SearchSetup(enabled = enabled, parallel = parallel, lastResort = false, timeoutSeconds = 20)

    private fun args(query: String): String = "{\"tool_title\":\"t\",\"query\":\"" + query + "\"}"

    @Test
    fun `parallel mode fuses tags provenance and reports a failed provider`() {
        WebSearchTool.resetState()
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { id, _, _ ->
            asked.add(id)
            when (id) {
                "brave" -> Pair(
                    listOf(row("Brave only", "https://b.example/only", "b"), row("Shared", "https://s.example/doc", "s")),
                    null as String?,
                )
                "ddg" -> Pair(
                    listOf(row("Ddg only", "https://d.example/only"), row("Shared", "https://www.s.example/doc/")),
                    null as String?,
                )
                else -> Pair(emptyList<WebSearchTool.Result>(), "rate limited (HTTP 429)" as String?)
            }
        }
        val r = WebSearchTool.executeWith(args("m13 parallel fuse"), null, setup(listOf("brave", "ddg", "tavily"), true), searcher)
        assertTrue(r.output, r.success)
        assertEquals(setOf("brave", "ddg", "tavily"), asked.toSet())
        val out = r.output
        assertTrue(out, out.startsWith("web_search (parallel) results for \"m13 parallel fuse\" (3):"))
        assertTrue(out, out.contains("1. Shared  [brave+ddg]"))
        assertTrue(out, out.contains("2. Brave only  [brave]"))
        assertTrue(out, out.contains("3. Ddg only  [ddg]"))
        assertTrue(out, out.contains("Note: providers: brave 2 in "))
        assertTrue(out, out.contains("tavily failed (rate limited (HTTP 429))"))
        WebSearchTool.resetState()
    }

    @Test
    fun `parallel mode with every provider failing is a failure that names them`() {
        WebSearchTool.resetState()
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { id, _, _ ->
            Pair(emptyList<WebSearchTool.Result>(), "$id is down" as String?)
        }
        val r = WebSearchTool.executeWith(args("m13 all fail"), null, setup(listOf("brave", "ddg"), true), searcher)
        assertFalse(r.success)
        assertTrue(r.output, r.output.contains("brave: brave is down"))
        assertTrue(r.output, r.output.contains("ddg: ddg is down"))
        assertTrue(r.output, r.output.contains("last-resort public engines are switched off"))
        WebSearchTool.resetState()
    }

    @Test
    fun `fallback mode asks in order and stops at the first answer`() {
        WebSearchTool.resetState()
        val asked = ArrayList<String>()
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { id, _, _ ->
            asked.add(id)
            if (id == "tavily") {
                Pair(emptyList<WebSearchTool.Result>(), "unauthorized (HTTP 401)" as String?)
            } else {
                Pair(listOf(row("From $id", "https://$id.example/")), null as String?)
            }
        }
        val r = WebSearchTool.executeWith(args("m13 fallback order"), null, setup(listOf("tavily", "brave", "ddg"), false), searcher)
        assertTrue(r.output, r.success)
        assertEquals(listOf("tavily", "brave"), asked)
        assertTrue(r.output, r.output.startsWith("web_search (brave) results for \"m13 fallback order\" (1):"))
        assertTrue(r.output, r.output.contains("1. From brave\n"))
        assertFalse(r.output, r.output.contains("["))
        assertTrue(r.output, r.output.contains("Note: tavily did not answer (unauthorized (HTTP 401)); these results are from brave."))
        WebSearchTool.resetState()
    }

    @Test
    fun `a repeated call is answered from memory but not across modes`() {
        WebSearchTool.resetState()
        var calls = 0
        val searcher: (String, String, Int) -> Pair<List<WebSearchTool.Result>, String?> = { id, _, _ ->
            calls += 1
            Pair(listOf(row("From $id", "https://$id.example/")), null as String?)
        }
        val fallback = setup(listOf("brave", "ddg"), false)
        val first = WebSearchTool.executeWith(args("m13 cache scope"), null, fallback, searcher)
        val second = WebSearchTool.executeWith(args("m13 cache scope"), null, fallback, searcher)
        assertTrue(first.success)
        assertTrue(second.success)
        assertEquals(1, calls)
        assertTrue(second.output, second.output.contains("served from the in-memory cache"))
        val reordered = WebSearchTool.executeWith(args("m13 cache scope"), null, setup(listOf("ddg", "brave"), false), searcher)
        assertEquals(2, calls)
        assertTrue(reordered.output, reordered.output.startsWith("web_search (ddg)"))
        WebSearchTool.resetState()
    }

    @Test
    fun `without a context the setup is auto over the free pool`() {
        val s = WebSearchTool.resolveSetup(null)
        assertEquals(listOf("ddg", "bing_local"), s.enabled)
        assertFalse(s.parallel)
        assertTrue(s.lastResort)
        assertEquals(WebSearchMulti.MODE_AUTO, s.mode)
        // The free pool needs no keys and no URLs: dual free tiers + scraped engines.
        assertTrue(s.autoPool.free.containsAll(
            listOf("parallel", "firecrawl", "tinyfish", "anysearch", "keenable", "exa", "tavily", "bing_local"),
        ))
        assertFalse(s.autoPool.free.contains("searxng"))
        assertTrue(s.autoPool.keyed.isEmpty())
    }

    // ── the tool keeps its contract ─────────────────────────────────────────

    @Test
    fun `the tool name and parameters are unchanged`() {
        val def = WebSearchTool.definition()
        assertEquals("web_search", def.name)
        assertEquals(listOf("tool_title", "query"), def.required)
        assertEquals(
            setOf(
                "tool_title", "query", "max_results", "depth", "include_domains", "exclude_domains",
                "recency", "max_per_domain", "fetch_top",
            ),
            def.parameters.keys,
        )
    }

    @Test
    fun `search endpoints still bypass the fetch guard and results are tagged`() {
        val src = ProductionSources.read("tools/WebSearchTool.kt")
        // A LAN / self-hosted SearXNG must stay reachable: only fetch_top pages go through the guard.
        assertFalse(src.contains("FetchUrlGuard"))
        assertTrue(src.contains("WebSearchMulti.fuse("))
        assertTrue(src.contains("WebSearchMulti.provenanceTag("))
        assertTrue(src.contains("WebSearchMulti.cacheScope("))
        assertTrue(src.contains("WebSearchMulti.redact("))
    }

    @Test
    fun `every engine can be a list entry`() {
        val all = WebSearchSettings.allEngineIds()
        assertEquals(WebSearchSettings.Engine.entries.size, all.size)
        assertEquals(all.size, all.toSet().size)
        for (id in all) {
            assertTrue(id, id.matches(Regex("[a-z_]+")))
        }
        val list = WebSearchMulti.normalize(emptyList(), all)
        assertEquals(list, WebSearchMulti.decode(WebSearchMulti.encode(list)))
    }
}
