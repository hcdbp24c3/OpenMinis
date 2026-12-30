package com.openminis.app.tools

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-image-search] Parser fixtures mirror the live shapes probed
 * 30/12/2026 (Bing `iusc` metadata, 360 `list[]`, Commons imageinfo), so a
 * source changing its payload fails here instead of silently emptying.
 */
class ImageSearchToolTest {

    @Test
    fun `bing images metadata parses image thumbnail page and title`() {
        val html = """
            <a class="iusc" style="height:180px" m="{&quot;sid&quot;:&quot;&quot;,&quot;purl&quot;:&quot;https://pixabay.com/images/search/cats/&quot;,&quot;murl&quot;:&quot;https://cdn.pixabay.com/cat.jpg&quot;,&quot;turl&quot;:&quot;https://ts4.mm.bing.net/th?id=OIP.x&amp;pid=15.1&quot;,&quot;t&quot;:&quot;Cats &amp; Kittens&quot;}" href="/images/search?view=detailV2">
            <a class="iusc" m="{&quot;purl&quot;:&quot;https://example.com/a&quot;,&quot;murl&quot;:&quot;https://cdn.pixabay.com/cat.jpg&quot;,&quot;t&quot;:&quot;dupe&quot;}">
        """.trimIndent()
        val rows = ImageSearchTool.parseBingImagesHtml(html, 10)
        assertEquals(1, rows.size)
        assertEquals("https://cdn.pixabay.com/cat.jpg", rows[0].imageUrl)
        assertEquals("https://ts4.mm.bing.net/th?id=OIP.x&pid=15.1", rows[0].thumbnailUrl)
        assertEquals("https://pixabay.com/images/search/cats/", rows[0].pageUrl)
        assertEquals("Cats & Kittens", rows[0].title)
        assertEquals("pixabay.com", rows[0].site)
        assertEquals("bing", rows[0].source)
    }

    @Test
    fun `so360 json parses dimensions and site`() {
        val json = """
            {"total":2,"list":[
              {"title":"cat","img":"http://p0.so.qhimg.com/a.jpg","thumb":"https://p0.ssl.qhimgs1.com/a.jpg",
               "link":"https://pic.360.com/home","width":"896","height":"1152","site":"pic.360.com"},
              {"title":"no image","link":"https://example.com"}
            ]}
        """.trimIndent()
        val rows = ImageSearchTool.parseSo360ImagesJson(json, 10)
        assertEquals(1, rows.size)
        assertEquals(896, rows[0].width)
        assertEquals(1152, rows[0].height)
        assertEquals("so360", rows[0].source)
    }

    @Test
    fun `wikimedia json orders by index and skips non-images`() {
        val json = """
            {"query":{"pages":{
              "2":{"title":"File:B.jpg","index":2,"imageinfo":[{"url":"https://upload.wikimedia.org/b.jpg",
                   "thumburl":"https://thumb.wikimedia.org/b.jpg","width":800,"height":600,
                   "mime":"image/jpeg","descriptionurl":"https://commons.wikimedia.org/wiki/File:B.jpg"}]},
              "1":{"title":"File:A.jpg","index":1,"imageinfo":[{"url":"https://upload.wikimedia.org/a.jpg",
                   "thumburl":"https://thumb.wikimedia.org/a.jpg","width":1024,"height":768,"mime":"image/jpeg"}]},
              "3":{"title":"File:C.ogg","index":3,"imageinfo":[{"url":"https://upload.wikimedia.org/c.ogg","mime":"audio/ogg"}]}
            }}}
        """.trimIndent()
        val rows = ImageSearchTool.parseWikimediaJson(json, 10)
        assertEquals(listOf("A.jpg", "B.jpg"), rows.map { it.title })
        assertEquals("wikimedia", rows[0].source)
        assertTrue(rows[0].pageUrl.contains("commons.wikimedia.org"))
    }

    @Test
    fun `merge interleaves sources and dedups by image url`() {
        fun row(url: String, source: String) = ImageSearchTool.ImageResult(
            title = url, pageUrl = "https://example.com", imageUrl = url, source = source,
        )
        val merged = ImageSearchTool.mergeInterleaved(
            listOf(
                listOf(row("https://a/1.jpg", "bing"), row("https://a/2.jpg", "bing")),
                listOf(row("https://b/1.jpg", "so360"), row("https://a/1.jpg", "so360")),
                listOf(row("https://c/1.jpg", "wikimedia")),
            ),
            max = 10,
        )
        assertEquals(
            listOf("https://a/1.jpg", "https://b/1.jpg", "https://c/1.jpg", "https://a/2.jpg"),
            merged.map { it.imageUrl },
        )
    }

    @Test
    fun `cjk queries lead with so360, others with bing`() {
        assertEquals("so360", ImageSearchTool.orderedSources("猫 壁纸").first())
        assertEquals("bing", ImageSearchTool.orderedSources("cat wallpaper").first())
    }

    @Test
    fun `you keyless shape parses through the generic parser`() {
        // api.you.com/v1/agents/search, live shape 30/12/2026.
        val json = """
            {"results":{"web":[{"url":"https://kotlinlang.org/docs/coroutines-overview.html",
              "title":"Coroutines | Kotlin Documentation",
              "description":"To support efficient concurrency, Kotlin uses asynchronous programming.",
              "snippets":["This guide introduces suspending functions."]}]}}
        """.trimIndent()
        val rows = WebSearchTool.parseGenericSearchJson(json, 5)
        assertEquals(1, rows.size)
        assertEquals("https://kotlinlang.org/docs/coroutines-overview.html", rows[0].url)
        assertTrue(rows[0].snippet.contains("asynchronous"))
    }

    @Test
    fun `bing meta regex escapes the closing brace for android icu`() {
        // JVM regex accepts a bare `}`; Android ICU rejects it and the
        // class <clinit> dies on device (build 49158 send crash). The JVM
        // test runtime cannot reproduce ICU, so pin the source shape.
        val src = ProductionSources.read("tools/ImageSearchTool.kt")
        assertTrue(src.contains("""\{&quot;.*?\}"""))
        assertFalse(src.contains("""\{&quot;.*?}"""))
    }
}
