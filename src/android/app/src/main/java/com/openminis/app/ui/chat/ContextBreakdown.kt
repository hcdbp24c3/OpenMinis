package com.openminis.app.ui.chat

/**
 * [fork: stats] "What fills the context" breakdown, after AndroidHarness's
 * ContextPanel: a stacked bar drawn against the WHOLE window (free space is
 * the empty track), one row per slice with its share of the window.
 *
 * Slices are estimates from the same meter the capacity guards use. When a
 * provider-measured used figure exists, slices are scaled proportionally so
 * they sum to it — the split is estimated, the total is not. Free space is
 * window − used, so segments + free always reconcile to the window.
 */
internal object ContextBreakdown {

    enum class Kind {
        SYSTEM, TOOLS, USER, ASSISTANT, TOOL_CALLS, TOOL_RESULTS, IMAGES, REASONING, FREE,
    }

    data class Slice(val kind: Kind, val tokens: Long) {
        fun fractionOfWindow(window: Long): Double =
            if (window > 0) tokens.toDouble() / window.toDouble() else 0.0
    }

    data class Result(
        val slices: List<Slice>,
        /** Largest single tool results, name to estimated tokens, descending. */
        val largestToolResults: List<Pair<String, Long>>,
        val estimatedTotal: Long,
        val scaledToMeasured: Boolean,
        /** [fork: tool-prune] Results already cut to a prune placeholder. */
        val prunedToolResults: Int = 0,
        /** [fork: tool-prune] Results omitted as exact duplicates. */
        val duplicateToolResults: Int = 0,
    )

    /**
     * Scale raw slice estimates to [measuredUsed] (when > 0) and append the
     * free-space slice. Rounding residue lands on the largest slice so the
     * segments sum exactly to used; free = window − used (clamped ≥ 0).
     */
    fun build(
        raw: List<Slice>,
        windowTokens: Long,
        measuredUsed: Long,
        largestToolResults: List<Pair<String, Long>> = emptyList(),
        prunedToolResults: Int = 0,
        duplicateToolResults: Int = 0,
    ): Result {
        val nonFree = raw.filter { it.kind != Kind.FREE && it.tokens > 0 }
        val rawTotal = nonFree.sumOf { it.tokens }
        val scaled = measuredUsed > 0 && rawTotal > 0
        val slices = if (scaled) {
            val factor = measuredUsed.toDouble() / rawTotal.toDouble()
            val out = nonFree.map { it.copy(tokens = Math.round(it.tokens * factor)) }.toMutableList()
            val residue = measuredUsed - out.sumOf { it.tokens }
            if (residue != 0L && out.isNotEmpty()) {
                val i = out.indices.maxByOrNull { out[it].tokens } ?: 0
                out[i] = out[i].copy(tokens = (out[i].tokens + residue).coerceAtLeast(0))
            }
            out
        } else {
            nonFree
        }
        val used = if (scaled) measuredUsed else rawTotal
        val free = (windowTokens - used).coerceAtLeast(0)
        val all = if (windowTokens > 0) slices + Slice(Kind.FREE, free) else slices
        // Largest tool results scale with the same factor for coherence.
        val largest = if (scaled) {
            val factor = measuredUsed.toDouble() / rawTotal.toDouble()
            largestToolResults.map { (n, t) -> n to Math.round(t * factor) }
        } else {
            largestToolResults
        }
        return Result(all, largest, rawTotal, scaled, prunedToolResults, duplicateToolResults)
    }
}
