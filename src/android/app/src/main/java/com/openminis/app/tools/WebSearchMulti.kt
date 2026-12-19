package com.openminis.app.tools

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [T-coding-m13-websearch] Several search providers at once: the pure half.
 *
 * `web_search` used to have ONE chosen engine plus an implicit fallback chain.
 * It now has an ordered list of providers, each on or off, and a mode:
 *
 *  - [MODE_FALLBACK]: try the enabled providers in order, stop at the first
 *    one that answers (what the tool did before, over an explicit list);
 *  - [MODE_PARALLEL]: ask every enabled provider at the same time, each with
 *    its own deadline, and fuse the lists with reciprocal-rank fusion.
 *
 * Everything here is deterministic and free of Android/network types (the one
 * exception, [runParallel], takes the network call as a lambda), so the rules
 * are unit-tested directly (WebSearchMultiTest).
 */
object WebSearchMulti {

    const val MODE_AUTO = "auto"
    const val MODE_FALLBACK = "fallback"
    const val MODE_PARALLEL = "parallel"

    /** The usual RRF constant: large enough that rank 1 vs rank 2 is not everything. */
    const val RRF_K = 60

    /** Parallel mode asks at most this many providers per call (quota and radio use). */
    const val MAX_PARALLEL_PROVIDERS = 6

    const val DEFAULT_TIMEOUT_SECONDS = 10
    const val MIN_TIMEOUT_SECONDS = 3
    const val MAX_TIMEOUT_SECONDS = 30

    /**
     * A stored mode, made safe. Absent/unknown means the user never chose:
     * that is [MODE_AUTO] now (the free pool picks for itself). An explicit
     * fallback/parallel choice is preserved exactly.
     */
    fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        MODE_FALLBACK -> MODE_FALLBACK
        MODE_PARALLEL -> MODE_PARALLEL
        else -> MODE_AUTO
    }

    fun clampTimeoutSeconds(seconds: Int): Int = seconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    // ── the provider list ───────────────────────────────────────────────────

    /** One row of the ordered list: an engine id and whether it takes part. */
    data class ProviderEntry(val id: String, val enabled: Boolean)

    /** `tavily:1,ddg:1,brave:0` — ids are `[a-z_]`, so no escaping is needed. */
    fun encode(list: List<ProviderEntry>): String =
        list.joinToString(",") { it.id + ":" + (if (it.enabled) "1" else "0") }

    /** Tolerant inverse of [encode]: unreadable parts are skipped, never thrown on. */
    fun decode(raw: String?): List<ProviderEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<ProviderEntry>()
        for (part in raw.split(',')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val id = trimmed.substringBefore(':').trim().lowercase()
            if (id.isEmpty()) continue
            val flag = if (trimmed.contains(':')) trimmed.substringAfter(':').trim() else "1"
            out += ProviderEntry(id, flag == "1" || flag.equals("true", ignoreCase = true))
        }
        return out
    }

    /**
     * A stored list made safe against the current engine set: unknown ids are
     * dropped, a repeated id keeps its first position, and engines the list
     * does not know yet (added by an update) are appended, off.
     */
    fun normalize(list: List<ProviderEntry>, allIds: List<String>): List<ProviderEntry> {
        val known = allIds.toSet()
        val seen = LinkedHashSet<String>()
        val out = ArrayList<ProviderEntry>()
        for (entry in list) {
            if (entry.id !in known) continue
            if (!seen.add(entry.id)) continue
            out += entry
        }
        for (id in allIds) {
            if (seen.add(id)) out += ProviderEntry(id, false)
        }
        return out
    }

    /**
     * The list that reproduces the old single-engine setting.
     *
     * Enabled, in the order the old tool tried them: the chosen engine; then,
     * only if the fallback switch was on, the other keyed engines that have a
     * key (only when the chosen engine was itself keyed — a key-less choice
     * never spent keyed quota, and still does not) and the key-less chain
     * DuckDuckGo → Bing HTML. Every other engine follows, off.
     *
     * Keys and URLs are not part of this: they stay in their own preferences.
     */
    fun migrate(
        legacyEngineId: String?,
        legacyEngineNeedsKey: Boolean,
        legacyFallback: Boolean,
        configuredKeyed: List<String>,
        allIds: List<String>,
    ): List<ProviderEntry> {
        val known = allIds.toSet()
        val wanted = legacyEngineId?.trim()?.lowercase().orEmpty()
        val preferred = if (wanted in known) wanted else (allIds.firstOrNull() ?: "ddg")
        val order = WebSearchPolicy.engineOrder(
            preferred = preferred,
            preferredNeedsKey = legacyEngineNeedsKey && wanted in known,
            configuredKeyed = configuredKeyed.filter { it in known },
            allowFallback = legacyFallback,
        )
        val enabled = ArrayList<ProviderEntry>()
        for (id in order) {
            if (id in known && enabled.none { it.id == id }) enabled += ProviderEntry(id, true)
        }
        return normalize(enabled, allIds)
    }

    fun enabledIds(list: List<ProviderEntry>): List<String> = list.filter { it.enabled }.map { it.id }

    /**
     * Turn [id] on or off. Turning on puts it at the END of the enabled block
     * (a newly added provider must not jump ahead of the user's first choice);
     * turning off puts it at the START of the disabled block.
     */
    fun setEnabled(list: List<ProviderEntry>, id: String, enabled: Boolean): List<ProviderEntry> {
        val current = list.firstOrNull { it.id == id } ?: return list
        if (current.enabled == enabled) return list
        val rest = list.filter { it.id != id }
        val on = rest.filter { it.enabled }
        val off = rest.filter { !it.enabled }
        return if (enabled) on + ProviderEntry(id, true) + off else on + ProviderEntry(id, false) + off
    }

    /** Move an ENABLED provider one place up ([delta] < 0) or down among the enabled ones. */
    fun move(list: List<ProviderEntry>, id: String, delta: Int): List<ProviderEntry> {
        val on = list.filter { it.enabled }.toMutableList()
        val off = list.filter { !it.enabled }
        val from = on.indexOfFirst { it.id == id }
        if (from < 0 || delta == 0) return list
        val to = (from + (if (delta < 0) -1 else 1))
        if (to < 0 || to > on.lastIndex) return list
        val moved = on.removeAt(from)
        on.add(to, moved)
        return on + off
    }

    // ── which providers a call uses ─────────────────────────────────────────

    /**
     * Fallback mode: the enabled providers in order. The first is always
     * tried, even if it failed a moment ago; later ones that are resting are
     * skipped — unless that would leave nothing behind the first, in which
     * case they are tried anyway (a cooldown may make a search faster, never
     * emptier).
     */
    fun fallbackOrder(enabled: List<String>, coolingDown: Set<String>): List<String> {
        val distinct = enabled.distinct()
        if (distinct.size <= 1) return distinct
        val first = distinct.first()
        val later = distinct.drop(1)
        val usable = later.filter { it !in coolingDown }
        return listOf(first) + (if (usable.isEmpty()) later else usable)
    }

    /**
     * Parallel mode: the enabled providers that are not resting, at most
     * [limit]; if all of them are resting, all of them (fail-open).
     */
    fun parallelSet(
        enabled: List<String>,
        coolingDown: Set<String>,
        limit: Int = MAX_PARALLEL_PROVIDERS,
    ): List<String> {
        val distinct = enabled.distinct()
        val usable = distinct.filter { it !in coolingDown }
        val chosen = if (usable.isEmpty()) distinct else usable
        return chosen.take(limit.coerceAtLeast(1))
    }

    /**
     * What the cache key must know about the provider setup: the mode and the
     * enabled providers in order (order decides who is asked first, and breaks
     * ties in the fusion).
     */
    fun cacheScope(mode: String, enabled: List<String>): String {
        val m = normalizeMode(mode)
        val sep = if (m == MODE_FALLBACK) ">" else "+"
        return m + ":" + enabled.distinct().joinToString(sep)
    }

    // ── fusion ──────────────────────────────────────────────────────────────

    /** One provider's answer, in that provider's own ranking. */
    data class ProviderResults(val id: String, val results: List<WebSearchTool.Result>)

    /** A fused row: the document, who returned it (in provider order), and its score. */
    data class Fused(
        val result: WebSearchTool.Result,
        val providers: List<String>,
        val score: Double,
    )

    /**
     * Reciprocal-rank fusion with canonical-URL dedup.
     *
     * Each provider's list is de-duplicated first (a provider that repeats a
     * document must not vote twice), then every row adds `1 / (k + rank)` to
     * its document, where documents are identified by
     * [WebUrlCanonicalizer.key]. Highest score first; equal scores keep the
     * order in which the documents were first met (provider order, then rank),
     * so the outcome is stable. The first provider that returned a document
     * supplies title and URL; a snippet is taken from the first provider that
     * has one.
     */
    fun fuse(lists: List<ProviderResults>, k: Int = RRF_K): List<Fused> {
        class Acc(var result: WebSearchTool.Result, val order: Int) {
            val providers = ArrayList<String>()
            var score = 0.0
        }
        val safeK = k.coerceAtLeast(0)
        val byKey = LinkedHashMap<String, Acc>()
        for (list in lists) {
            val rows = WebSearchPolicy.dedupe(list.results)
            for ((index, row) in rows.withIndex()) {
                val key = WebUrlCanonicalizer.key(row.url)
                var acc = byKey[key]
                if (acc == null) {
                    acc = Acc(row, byKey.size)
                    byKey[key] = acc
                } else if (acc.result.snippet.isBlank() && row.snippet.isNotBlank()) {
                    acc.result = acc.result.copy(snippet = row.snippet)
                }
                if (list.id !in acc.providers) acc.providers += list.id
                acc.score += 1.0 / (safeK + index + 1).toDouble()
            }
        }
        return byKey.values
            .sortedWith(compareByDescending<Acc> { it.score }.thenBy { it.order })
            .map { Fused(it.result, it.providers.toList(), it.score) }
    }

    // ── provenance ──────────────────────────────────────────────────────────

    /** `[brave+ddg]` — appended to a result's title line; empty for no providers. */
    fun provenanceTag(providers: List<String>): String =
        if (providers.isEmpty()) "" else providers.joinToString("+", prefix = "[", postfix = "]")

    /** What one provider did in a parallel call. */
    data class ProviderOutcome(
        val id: String,
        val results: List<WebSearchTool.Result>,
        val error: String?,
        val latencyMs: Long,
        val timedOut: Boolean = false,
    )

    /**
     * `brave 5 in 0.8s; ddg 8 in 1.0s; tavily failed (rate limited (HTTP 429)); exa timed out after 10s`
     * — one line so the model (and the user reading the tool output) can see
     * that a list is partial. Error text is clipped; it must already be free
     * of credentials ([redact]).
     */
    fun outcomeSummary(outcomes: List<ProviderOutcome>, timeoutSeconds: Int): String =
        outcomes.joinToString("; ") { o ->
            when {
                o.timedOut -> "${o.id} timed out after ${timeoutSeconds}s"
                o.results.isNotEmpty() -> "${o.id} ${o.results.size} in ${formatSeconds(o.latencyMs)}"
                else -> "${o.id} failed (${clipLine(o.error ?: "no results", 120)})"
            }
        }

    /** Milliseconds as `0.8s` / `12.3s`, without locale-dependent formatting. */
    fun formatSeconds(ms: Long): String {
        val tenths = (ms.coerceAtLeast(0L) + 50L) / 100L
        return (tenths / 10L).toString() + "." + (tenths % 10L).toString() + "s"
    }

    /**
     * The line the settings "Test" button shows: `5 results in 0.8s`, or the
     * reason it failed. [error] must already be free of credentials.
     */
    fun testSummary(count: Int, latencyMs: Long, error: String?): String =
        if (count > 0) {
            "$count " + (if (count == 1) "result" else "results") + " in " + formatSeconds(latencyMs)
        } else {
            "Failed after " + formatSeconds(latencyMs) + ": " + clipLine(error ?: "no results", 200)
        }

    private fun clipLine(text: String, max: Int): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= max) flat else flat.take(max).trimEnd() + "…"
    }

    // ── secrets ─────────────────────────────────────────────────────────────

    /**
     * [text] with every one of [secrets] blanked out, also in its URL-encoded
     * spelling. Backends echo a rejected key in their error body, and a URL
     * that carries a key can surface in an exception message; neither may
     * reach the model or the screen. Secrets shorter than four characters are
     * ignored (blanking "ab" everywhere would only destroy the message).
     */
    fun redact(text: String?, secrets: Collection<String>): String {
        var out = text.orEmpty()
        if (out.isEmpty() || secrets.isEmpty()) return out
        val variants = LinkedHashSet<String>()
        for (secret in secrets) {
            val s = secret.trim()
            if (s.length < 4) continue
            variants += s
            val bare = s.removePrefix("Bearer ").removePrefix("bearer ").trim()
            if (bare.length >= 4) variants += bare
            try {
                val encoded = java.net.URLEncoder.encode(s, "UTF-8")
                if (encoded.length >= 4) variants += encoded
            } catch (_: Exception) {
            }
        }
        // Longest first, so a secret that contains another is blanked whole.
        for (v in variants.sortedByDescending { it.length }) {
            out = out.replace(v, "[redacted]")
        }
        return out
    }

    // ── running providers side by side ──────────────────────────────────────

    /**
     * Ask every provider in [ids] at once and wait at most [timeoutMs] for the
     * lot. A provider that throws, answers nothing or is late becomes a failed
     * [ProviderOutcome]; it never fails the others. Outcomes come back in the
     * order of [ids].
     *
     * [call] returns the provider's rows and an optional error text. It runs on
     * a worker thread.
     */
    fun runParallel(
        ids: List<String>,
        timeoutMs: Long,
        clock: () -> Long = { System.currentTimeMillis() },
        call: (String) -> Pair<List<WebSearchTool.Result>, String?>,
    ): List<ProviderOutcome> {
        if (ids.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(ids.size)
        val outcomes = arrayOfNulls<ProviderOutcome>(ids.size)
        try {
            val tasks = ids.map { id ->
                Callable<ProviderOutcome> {
                    val started = clock()
                    try {
                        val answer = call(id)
                        ProviderOutcome(id, answer.first, answer.second, clock() - started)
                    } catch (t: Throwable) {
                        ProviderOutcome(id, emptyList(), t.message ?: "request failed", clock() - started)
                    }
                }
            }
            val futures = pool.invokeAll(tasks, timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            for ((index, future) in futures.withIndex()) {
                outcomes[index] = try {
                    if (future.isCancelled) null else future.get()
                } catch (_: Exception) {
                    null
                }
            }
        } catch (_: Exception) {
            // Interrupted or rejected: whatever is missing is reported as timed out.
        } finally {
            pool.shutdownNow()
        }
        return ids.mapIndexed { index, id ->
            outcomes[index] ?: ProviderOutcome(id, emptyList(), "timed out", timeoutMs, timedOut = true)
        }
    }
}
