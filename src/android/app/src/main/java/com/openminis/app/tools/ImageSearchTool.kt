package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [T-android-image-search] Text-to-image search over free, no-key sources,
 * asked in parallel and merged — the image counterpart of [WebSearchTool]'s
 * Auto pool, modelled on dsh-free-search's multi-engine image search (its
 * request shapes were reimplemented here, not copied; that repo's licence
 * does not travel into this GPL one).
 *
 * Sources, all keyless and live-probed before shipping:
 *  - Bing Images HTML (`murl`/`turl`/`purl` metadata) — best general index.
 *  - 360 Images JSON (`image.so.com/j`) — strongest on CJK queries.
 *  - Wikimedia Commons API — smaller, but every hit is freely licensed and
 *    carries real dimensions.
 *
 * Reverse image search (by image) is deliberately NOT here yet: it means
 * uploading the user's image to a third party (Baidu/IQDB/trace.moe), which
 * needs its own consent-shaped design, not a silent side effect of a search
 * tool.
 */
object ImageSearchTool {
    const val NAME = "image_search"
    private const val MAX_RESULTS = 30
    private const val DEFAULT_RESULTS = 10
    private const val DEADLINE_SECONDS = 12L
    private const val TIMEOUT_MS = 10_000
    private const val MAX_RESPONSE_CHARS = 2_000_000

    data class ImageResult(
        val title: String,
        /** Page the image was found on (cite this). */
        val pageUrl: String,
        /** Direct image file URL. */
        val imageUrl: String,
        val thumbnailUrl: String = "",
        val width: Int = 0,
        val height: Int = 0,
        val site: String = "",
        val source: String = "",
    )

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Search for images by text query across free no-key sources in parallel " +
            "(Bing Images, 360 Images, Wikimedia Commons) and return direct image URLs with " +
            "thumbnails, dimensions and the source page for each. Use when the user wants " +
            "pictures, reference images, wallpapers, icons or screenshots of something; use " +
            "web_search for facts and pages. Cite the source page URLs. Wikimedia Commons " +
            "results are freely licensed; other sources keep their own licences — say so " +
            "before reusing an image commercially.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 5-10 word summary shown to the user (e.g. 'Search cat wallpaper images'). Use the same language as the user.",
            ),
            "query" to AgentToolParam("string", "Image search query. Be specific about subject, style and orientation when it matters."),
            "max_results" to AgentToolParam("integer", "How many images to return (default 10, max 30)."),
            "source" to AgentToolParam(
                "string",
                "Which free source to ask. Default auto asks all of them in parallel and merges; " +
                    "wikimedia returns only freely licensed images.",
                enumValues = listOf("auto", "bing", "so360", "wikimedia"),
            ),
        ),
        required = listOf("tool_title", "query"),
        propertyOrdering = listOf("tool_title", "query", "max_results"),
    )

    fun execute(argsJson: String, context: Context? = null): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (e: Exception) {
            return ToolExecutionResult("image_search failed: invalid arguments", success = false)
        }
        val query = args.optString("query", "").trim()
        val toolTitle = args.optString("tool_title", NAME)
        if (query.isEmpty()) {
            return ToolExecutionResult("query is required", success = false, toolTitle = toolTitle)
        }
        val max = args.optInt("max_results", DEFAULT_RESULTS).coerceIn(1, MAX_RESULTS)
        val source = args.optString("source", "auto").trim().lowercase()
        val wanted = when (source) {
            "bing", "so360", "wikimedia" -> listOf(source)
            else -> orderedSources(query)
        }
        // Ask for more than needed per source: dedup + interleave trims to max.
        val perSource = (max * 2).coerceAtMost(MAX_RESULTS)
        val outcomes = runSources(wanted, query, perSource, context)
        val merged = mergeInterleaved(outcomes.map { it.second }, max)
        if (merged.isEmpty()) {
            val tried = outcomes.joinToString("; ") { (id, rows, error) ->
                "$id: ${error ?: if (rows.isEmpty()) "no results" else "ok"}"
            }
            return ToolExecutionResult(
                "image_search failed for \"$query\": no source returned images. Tried: $tried. " +
                    "Try a simpler query, or web_search for pages about the subject.",
                success = false,
                toolTitle = toolTitle,
            )
        }
        val answered = outcomes.filter { it.second.isNotEmpty() }.map { it.first }
        val failed = outcomes.filter { it.second.isEmpty() }
        val out = StringBuilder()
        out.appendLine("Image results for \"$query\" (${merged.size}, sources: ${answered.joinToString(", ")}):")
        merged.forEachIndexed { index, r ->
            out.appendLine()
            val dims = if (r.width > 0 && r.height > 0) " (${r.width}×${r.height})" else ""
            val site = if (r.site.isNotBlank()) " · ${r.site}" else ""
            out.appendLine("[${index + 1}] ${r.title.ifBlank { r.imageUrl }} — ${r.pageUrl} [${r.source}]")
            out.appendLine("    image: ${r.imageUrl}$dims$site")
            if (r.thumbnailUrl.isNotBlank() && r.thumbnailUrl != r.imageUrl) {
                out.appendLine("    thumbnail: ${r.thumbnailUrl}")
            }
        }
        if (failed.isNotEmpty()) {
            out.appendLine()
            out.appendLine(
                "Note: ${failed.joinToString(", ") { it.first }} returned nothing" +
                    (failed.firstNotNullOfOrNull { it.third }?.let { " ($it)" } ?: "") + ".",
            )
        }
        return ToolExecutionResult(out.toString().trimEnd(), success = true, toolTitle = toolTitle)
    }

    /** CJK queries lead with 360's index; everything else with Bing's. */
    internal fun orderedSources(query: String): List<String> =
        if (WebSearchAuto.isCjkQuery(query)) {
            listOf("so360", "bing", "wikimedia")
        } else {
            listOf("bing", "so360", "wikimedia")
        }

    private fun runSources(
        sources: List<String>,
        query: String,
        perSource: Int,
        context: Context?,
    ): List<Triple<String, List<ImageResult>, String?>> {
        // Even a single forced source goes through the deadline executor:
        // connect/read timeouts are per-operation (read is idle-per-read),
        // so a host drip-feeding bytes on a weak network could otherwise
        // hold the turn far past DEADLINE_SECONDS with no total cap.
        val pool = Executors.newFixedThreadPool(sources.size)
        try {
            val tasks = sources.map { id ->
                Callable { fetchSource(id, query, perSource, context) }
            }
            val futures = pool.invokeAll(tasks, DEADLINE_SECONDS, TimeUnit.SECONDS)
            return sources.mapIndexed { index, id ->
                val future = futures[index]
                if (future.isCancelled) {
                    Triple(id, emptyList(), "timed out after ${DEADLINE_SECONDS}s")
                } else {
                    try {
                        future.get()
                    } catch (e: Exception) {
                        Triple(id, emptyList(), e.message ?: "failed")
                    }
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return sources.map { Triple(it, emptyList(), "interrupted") }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun fetchSource(
        id: String,
        query: String,
        max: Int,
        context: Context?,
    ): Triple<String, List<ImageResult>, String?> = try {
        val rows = when (id) {
            "bing" -> parseBingImagesHtml(
                fetch(
                    "https://www.bing.com/images/search?q=${enc(query)}&first=1&count=35",
                    emptyMap(), context,
                ),
                max,
            )
            "so360" -> parseSo360ImagesJson(
                fetch(
                    "https://image.so.com/j?q=${enc(query)}&sn=0&rn=30",
                    mapOf("Referer" to "https://image.so.com/"), context,
                ),
                max,
            )
            else -> parseWikimediaJson(
                fetch(
                    "https://commons.wikimedia.org/w/api.php?action=query&format=json" +
                        "&generator=search&gsrsearch=${enc(query)}&gsrnamespace=6&gsrlimit=30" +
                        "&prop=imageinfo&iiprop=url|size|mime&iiurlwidth=400",
                    emptyMap(), context,
                ),
                max,
            )
        }
        Triple(id, rows, if (rows.isEmpty()) "no results" else null)
    } catch (e: Exception) {
        Triple(id, emptyList(), e.message ?: "failed")
    }

    /**
     * Round-robin across sources so one index cannot fill the whole list,
     * deduplicated by image URL. Source order is the priority order.
     */
    internal fun mergeInterleaved(lists: List<List<ImageResult>>, max: Int): List<ImageResult> {
        val out = ArrayList<ImageResult>(max)
        val seen = HashSet<String>()
        var round = 0
        while (out.size < max) {
            var progressed = false
            for (list in lists) {
                if (round >= list.size) continue
                progressed = true
                val row = list[round]
                if (seen.add(row.imageUrl.trim().lowercase())) {
                    out += row
                    if (out.size >= max) break
                }
            }
            if (!progressed) break
            round++
        }
        return out
    }

    // ── parsers (pure; fixture-tested) ─────────────────────────────────────

    // The closing brace MUST stay escaped: JVM regex accepts a bare `}`
    // (so unit tests pass) but Android's ICU regex rejects it with
    // PatternSyntaxException, which killed this class's <clinit> on device
    // (build 49158 crash on every message send, 31/12/2026).
    private val BING_META = Regex("""\bm="(\{&quot;.*?\})"""")

    /**
     * Bing Images embeds one JSON blob per result in the `m` attribute of
     * its `iusc` anchor: `murl` (image), `turl` (thumbnail), `purl` (page),
     * `t` (title), all HTML-entity escaped.
     */
    internal fun parseBingImagesHtml(html: String, max: Int): List<ImageResult> {
        val out = ArrayList<ImageResult>(max)
        val seen = HashSet<String>()
        for (match in BING_META.findAll(html)) {
            val json = try {
                JSONObject(HtmlText.decodeEntities(match.groupValues[1]))
            } catch (_: Exception) {
                continue
            }
            val image = json.optString("murl").trim()
            if (!image.startsWith("http") || !seen.add(image)) continue
            val page = json.optString("purl").trim()
            out += ImageResult(
                title = HtmlText.decodeEntities(json.optString("t").trim()),
                pageUrl = page.ifBlank { image },
                imageUrl = image,
                thumbnailUrl = json.optString("turl").trim(),
                site = hostOf(page),
                source = "bing",
            )
            if (out.size >= max) break
        }
        return out
    }

    /** 360 Images: `{list:[{title,img,thumb,link,width,height,site}]}`. */
    internal fun parseSo360ImagesJson(json: String, max: Int): List<ImageResult> {
        val out = ArrayList<ImageResult>(max)
        val seen = HashSet<String>()
        val list = JSONObject(json).optJSONArray("list") ?: return out
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val image = o.optString("img").trim()
            if (!image.startsWith("http") || !seen.add(image)) continue
            val page = o.optString("link").trim()
            out += ImageResult(
                title = o.optString("title").trim(),
                pageUrl = page.ifBlank { image },
                imageUrl = image,
                thumbnailUrl = o.optString("thumb").trim(),
                width = o.optString("width").toIntOrNull() ?: o.optInt("width"),
                height = o.optString("height").toIntOrNull() ?: o.optInt("height"),
                site = o.optString("site").trim().ifBlank { hostOf(page) },
                source = "so360",
            )
            if (out.size >= max) break
        }
        return out
    }

    /**
     * Wikimedia Commons generator=search over the File namespace with
     * imageinfo: `query.pages{}.imageinfo[{url,thumburl,width,height}]`,
     * ordered by each page's `index`.
     */
    internal fun parseWikimediaJson(json: String, max: Int): List<ImageResult> {
        val pages = JSONObject(json).optJSONObject("query")?.optJSONObject("pages")
            ?: return emptyList()
        val rows = ArrayList<Pair<Int, ImageResult>>()
        val keys = pages.keys()
        while (keys.hasNext()) {
            val page = pages.optJSONObject(keys.next()) ?: continue
            val info = page.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val image = info.optString("url").trim()
            if (!image.startsWith("http")) continue
            val mime = info.optString("mime").trim()
            if (mime.isNotEmpty() && !mime.startsWith("image/")) continue
            val title = page.optString("title").trim().removePrefix("File:")
            rows += page.optInt("index", Int.MAX_VALUE) to ImageResult(
                title = title,
                pageUrl = info.optString("descriptionurl").trim()
                    .ifBlank { "https://commons.wikimedia.org/wiki/File:${enc(title)}" },
                imageUrl = image,
                thumbnailUrl = info.optString("thumburl").trim(),
                width = info.optInt("width"),
                height = info.optInt("height"),
                site = "commons.wikimedia.org",
                source = "wikimedia",
            )
        }
        return rows.sortedBy { it.first }.map { it.second }.take(max)
    }

    // ── http ───────────────────────────────────────────────────────────────

    private fun fetch(urlString: String, extraHeaders: Map<String, String>, context: Context?): String {
        // Total deadline, not just per-operation timeouts: readTimeout is
        // idle-per-read, so a drip-feeding host resets it with every byte.
        // The read loop below re-checks elapsed time per chunk and the
        // socket timeouts are capped at whatever budget remains.
        val startedMs = System.currentTimeMillis()
        val deadlineMs = DEADLINE_SECONDS * 1000
        fun remainingMs(): Long = deadlineMs - (System.currentTimeMillis() - startedMs)
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = minOf(TIMEOUT_MS.toLong(), remainingMs().coerceAtLeast(1)).toInt()
            readTimeout = minOf(TIMEOUT_MS.toLong(), remainingMs().coerceAtLeast(1)).toInt()
            requestMethod = "GET"
            setRequestProperty(
                "User-Agent",
                com.openminis.app.browser.UserAgentProfile.MOBILE_CHROME.userAgentString
                    ?: "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36",
            )
            setRequestProperty("Accept", "text/html,application/json")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { inp ->
                val reader = BufferedReader(InputStreamReader(inp, StandardCharsets.UTF_8))
                val sb = StringBuilder()
                val buffer = CharArray(8192)
                while (sb.length < MAX_RESPONSE_CHARS) {
                    if (remainingMs() <= 0) {
                        throw IllegalStateException(
                            "timed out after ${DEADLINE_SECONDS}s from ${hostOf(urlString)}",
                        )
                    }
                    val n = reader.read(buffer)
                    if (n < 0) break
                    sb.append(buffer, 0, n)
                }
                sb.toString()
            }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code from ${hostOf(urlString)}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun hostOf(url: String): String = try {
        URL(url).host.orEmpty()
    } catch (_: Exception) {
        ""
    }
}
