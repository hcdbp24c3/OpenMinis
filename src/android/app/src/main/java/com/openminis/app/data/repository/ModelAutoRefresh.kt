package com.openminis.app.data.repository

import android.content.Context

/**
 * [fork: model-refresh-m18] "Fetch the model lists every time the app opens",
 * and the state of a whole-app model sweep (the automatic one and the Refresh
 * button in the chat's model list).
 *
 * Upstream re-checks the lists at most once per six-hour window
 * ([ProviderRepository.refreshAllModelsIfNeeded]). With this switch on (the
 * default), that window shrinks to [MIN_INTERVAL_MS]: every launch and every
 * return to the app fetches again, unless the last sweep was only minutes ago.
 * With it off, the six-hour rule applies exactly as before.
 *
 * The switch shares the preference file of [ModelAbsenceGrace] (both are
 * "model list" settings shown in the same section), so no new file is added.
 * It is read once per process and cached.
 */
object ModelAutoRefresh {
    private const val PREFS = "model_absence_grace"
    private const val KEY_ON_OPEN = "refresh.on_open"

    /** On by default: the fork's user asked for it. */
    const val DEFAULT_ON_OPEN = true

    /**
     * The shortest gap between two automatic sweeps. Opening the app, leaving
     * and coming straight back must not ask every gateway again.
     */
    const val MIN_INTERVAL_MS = 5L * 60 * 1000

    /** Providers fetched at the same time during a sweep. */
    const val MAX_PARALLEL = 3

    /** Longest failure reason shown for one provider. */
    const val MAX_REASON_CHARS = 160

    @Volatile
    private var cached: Boolean? = null

    fun isOnOpen(context: Context): Boolean {
        cached?.let { return it }
        val stored = try {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ON_OPEN, DEFAULT_ON_OPEN)
        } catch (_: Throwable) {
            DEFAULT_ON_OPEN
        }
        return stored.also { cached = it }
    }

    fun setOnOpen(context: Context, on: Boolean) {
        cached = on
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ON_OPEN, on)
            .apply()
    }

    /**
     * The gate for the "every open" mode.
     *
     * Skips only when the last sweep started less than [minIntervalMs] ago.
     * A first run (no stamp) runs. A stamp in the FUTURE (the device clock was
     * moved back) also runs: the sweep then rewrites the stamp with the
     * current time, so the gate cannot stay shut and cannot loop either.
     */
    fun shouldSkip(lastMs: Long, nowMs: Long, minIntervalMs: Long = MIN_INTERVAL_MS): Boolean {
        if (lastMs <= 0L) return false
        val elapsed = nowMs - lastMs
        return elapsed in 0 until minIntervalMs
    }

    /**
     * Whether a sweep must leave a provider's list alone.
     *
     * A sweep runs unattended (or for every provider at once), so a provider
     * that could not be reached must not have its list replaced by a stand-in
     * (the built-in list, or the models.dev catalogue for its host). With
     * "Keep unlisted models for" set to 0 days, such a replacement would
     * delete every model the stand-in does not mention.
     *
     * So: when the provider's own request failed, errored or came back empty
     * ([vendorFailed]) and the provider already has models, keep them. A
     * provider with no models yet still takes the stand-in, as it has nothing
     * to lose. A provider that has no request of its own to make (no key, so
     * its list always comes from the catalogue) is not a failure.
     */
    fun keepExistingList(sweep: Boolean, vendorFailed: Boolean, existingCount: Int): Boolean =
        sweep && vendorFailed && existingCount > 0

    /** One line, no control characters, capped: gateways answer with HTML pages. */
    fun compactReason(raw: String?): String {
        val oneLine = (raw ?: "")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('\t', ' ')
            .trim()
            .replace(Regex(" {2,}"), " ")
        if (oneLine.isEmpty()) return "failed"
        return if (oneLine.length <= MAX_REASON_CHARS) oneLine
        else oneLine.take(MAX_REASON_CHARS - 1).trimEnd() + "…"
    }

    /** What one provider's refresh did, as the sweep saw it. */
    data class ProviderResult(
        val instanceId: String,
        val label: String,
        val total: Int,
        val added: Int,
        /** Null when the provider's own list was used. */
        val error: String?,
    )

    data class Failure(val instanceId: String, val label: String, val reason: String)

    /** Shown by the model list in chat. */
    data class SweepState(
        val running: Boolean = false,
        /** Started by the Refresh button rather than by opening the app. */
        val manual: Boolean = false,
        /** 0 until a sweep has finished in this process. */
        val finishedAtMs: Long = 0L,
        val providers: Int = 0,
        val totalModels: Int = 0,
        val addedModels: Int = 0,
        val failures: List<Failure> = emptyList(),
    ) {
        val hasResult: Boolean get() = finishedAtMs > 0L
    }

    fun summarize(results: List<ProviderResult>, manual: Boolean, nowMs: Long): SweepState =
        SweepState(
            running = false,
            manual = manual,
            finishedAtMs = nowMs,
            providers = results.size,
            totalModels = results.sumOf { it.total },
            addedModels = results.sumOf { it.added },
            failures = results.filter { it.error != null }
                .map { Failure(it.instanceId, it.label, compactReason(it.error)) },
        )

    /**
     * The line under the title of the model list. Null = show nothing.
     *
     * - While a sweep runs: that it is running.
     * - A failure is shown whichever way the sweep started and however long
     *   ago, because it explains a list that did not change.
     * - Success is only said for a sweep the Refresh button started, and only
     *   if it finished after [shownSinceMs] (when the list was opened), so an
     *   old "Up to date" does not greet every later visit.
     */
    fun statusLine(state: SweepState, shownSinceMs: Long = 0L): String? {
        if (state.running) return "Refreshing models…"
        if (!state.hasResult) return null
        if (state.failures.isNotEmpty()) {
            val shown = state.failures.take(MAX_FAILURES_SHOWN)
                .joinToString(separator = "\n") { "${it.label}: ${it.reason}" }
            val more = state.failures.size - MAX_FAILURES_SHOWN
            return if (more > 0) "$shown\n+$more more not refreshed" else shown
        }
        if (!state.manual || state.finishedAtMs < shownSinceMs) return null
        val models = if (state.totalModels == 1) "1 model" else "${state.totalModels} models"
        return if (state.addedModels > 0) "Up to date: $models, ${state.addedModels} new"
        else "Up to date: $models"
    }

    /** Whether [statusLine] is reporting a failure (drawn in the error colour). */
    fun statusIsFailure(state: SweepState): Boolean =
        !state.running && state.hasResult && state.failures.isNotEmpty()

    /** A pause before the automatic sweep, so it does not compete with start-up. */
    const val START_DELAY_MS = 2_000L

    const val MAX_FAILURES_SHOWN = 3
}
