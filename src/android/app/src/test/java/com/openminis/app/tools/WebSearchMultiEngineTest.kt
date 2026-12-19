package com.openminis.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchMultiEngineTest {
    @Test
    fun parseSearxJson() {
        val json = """
            {"results":[
              {"title":"Alpha","url":"https://a.example","content":"first"},
              {"title":"Beta","url":"https://b.example","content":"second"}
            ]}
        """.trimIndent()
        val results = WebSearchTool.parseSearxJson(json, max = 8)
        assertEquals(2, results.size)
        assertEquals("https://a.example", results[0].url)
        assertTrue(results[0].snippet.contains("first"))
    }

// [T-searxng-instance] Whatever the user pastes becomes one /search URL.
    @Test
    fun searxngUrlFromInstanceRoot() {
        assertEquals(
            "https://www.isci.si/search?q=wikipedia&format=json",
            WebSearchTool.searxngSearchUrl("https://www.isci.si/", "wikipedia", null, "json"),
        )
        assertEquals(
            "https://www.isci.si/search?q=wikipedia&format=html",
            WebSearchTool.searxngSearchUrl("https://www.isci.si", "wikipedia", null, "html"),
        )
    }

    @Test
    fun searxngUrlFromEndpointSubpathAndStaleParams() {
        assertEquals(
            "https://host.example/search?q=a+b&format=json&time_range=day",
            WebSearchTool.searxngSearchUrl("https://host.example/search", "a b", "day", "json"),
        )
        assertEquals(
            "https://host.example/searxng/search?q=x&format=json",
            WebSearchTool.searxngSearchUrl("https://host.example/searxng/", "x", null, "json"),
        )
        // Stale q/format replaced, other params kept.
        assertEquals(
            "https://host.example/search?categories=general&q=new&format=json",
            WebSearchTool.searxngSearchUrl(
                "https://host.example/search?q=old&format=html&categories=general", "new", null, "json",
            ),
        )
        // Missing scheme is https; nonsense is null.
        assertEquals(
            "https://searx.example/search?q=x&format=json",
            WebSearchTool.searxngSearchUrl("searx.example", "x", null, "json"),
        )
        assertNull(WebSearchTool.searxngSearchUrl("ftp://host.example", "x", null, "json"))
        assertNull(WebSearchTool.searxngSearchUrl("   ", "x", null, "json"))
    }

    @Test
    fun parseSearxHtmlResultsPage() {
        val html = """
            <html><body><div id="results">
            <article class="result result-default category-general">
              <a href="https://en.wikipedia.org/wiki/Wikipedia" class="url_header">
                <span class="url_o1"><span class="url_i1">en.wikipedia.org</span></span></a>
              <h3><a href="https://en.wikipedia.org/wiki/Wikipedia">Wikipedia &amp; more</a></h3>
              <p class="content">The free encyclopedia that anyone can edit.</p>
              <div class="engines"><span>bing</span></div>
            </article>
            <article class="result result-default category-general">
              <h3><a href="/search?q=internal">Internal</a></h3>
              <p class="content">not a result</p>
            </article>
            <article class="result result-default category-general">
              <h3><a href="https://example.com/page">Example</a></h3>
              <p class="content">Second <b>hit</b></p>
            </article>
            </div></body></html>
        """.trimIndent()
        val results = WebSearchTool.parseSearxHtml(html, max = 8)
        assertEquals(2, results.size)
        assertEquals("Wikipedia & more", results[0].title)
        assertEquals("https://en.wikipedia.org/wiki/Wikipedia", results[0].url)
        assertTrue(results[0].snippet.contains("free encyclopedia"))
        assertEquals("Second hit", results[1].snippet)
    }

    @Test
    fun searxngRefusalNamesTheCause() {
        assertTrue(WebSearchTool.searxngRefusal(429).contains("rate-limited"))
        assertTrue(WebSearchTool.searxngRefusal(403).contains("JSON format"))
        assertTrue(WebSearchTool.searxngRefusal(401).contains("credentials"))
        assertTrue(WebSearchTool.searxngRefusal(404).contains("not found"))
    }

    @Test
    fun parseBingJson() {
        val json = """
            {"webPages":{"value":[
              {"name":"Gamma","url":"https://g.example","snippet":"bing hit"}
            ]}}
        """.trimIndent()
        val results = WebSearchTool.parseBingJson(json, max = 5)
        assertEquals(1, results.size)
        assertEquals("Gamma", results[0].title)
        assertEquals("https://g.example", results[0].url)
    }

    @Test
    fun engineFromIdDefaultsToDdg() {
        assertEquals(WebSearchSettings.Engine.SEARXNG, WebSearchSettings.Engine.fromId("searxng"))
        assertEquals(WebSearchSettings.Engine.DDG, WebSearchSettings.Engine.fromId("nope"))
        assertEquals(WebSearchSettings.Engine.CUSTOM, WebSearchSettings.Engine.fromId("custom"))
    }

    @Test
    fun expandCustomUrlReplacesQueryAndKey() {
        val url = WebSearchTool.expandCustomUrl(
            "https://api.example/search?q={query}&token={key}",
            "hello world",
            "ab c",
        )
        assertEquals("https://api.example/search?q=hello+world&token=ab+c", url)
    }

    @Test
    fun expandCustomUrlAppendsQueryWhenPlaceholderMissing() {
        val url = WebSearchTool.expandCustomUrl("https://api.example/search", "kotlin")
        assertEquals("https://api.example/search?q=kotlin", url)
    }

    @Test
    fun parseGenericSearchJsonItems() {
        val json = """
            {"items":[
              {"title":"Delta","link":"https://d.example","snippet":"cse hit"}
            ]}
        """.trimIndent()
        val results = WebSearchTool.parseGenericSearchJson(json, max = 5)
        assertEquals(1, results.size)
        assertEquals("Delta", results[0].title)
        assertEquals("https://d.example", results[0].url)
        assertTrue(results[0].snippet.contains("cse"))
    }
}
