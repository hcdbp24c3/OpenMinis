package com.openminis.app.agent

import com.openminis.app.data.ContextSizeMeter

/**
 * [fork: dsh spill] Generic cap for one tool result at admission time.
 *
 * Per-tool caps cover the tools we own, but MCP/browser/unknown tools could
 * return 200k+ chars straight into history and the DB, only caught before
 * the NEXT request by trim/offload — after it already cost a full-price
 * round. Learned from deepseek-harness's spill policy: oversized results
 * keep ordered head+tail inline, the full text is spilled to a recovery
 * file, and the model gets a notice with the omitted size and how to read
 * it back.
 *
 * [fork: tool-prune] The ceiling is in estimated TOKENS, not chars: a char
 * cap lets dense text (CJK, minified JSON, base64) in at several times the
 * intended token cost. dsh's generic spill cap is 12,500 estimated tokens;
 * the noisy, re-runnable tools (shell/search/fetch/browser) get 8,000.
 * `file_read` is NOT exempt any more — dsh exempts its read tool to avoid
 * spill-of-read loops, but here the spill notice points back at
 * offset/limit range reads, which stay exact under the cap, so a huge
 * single read can no longer park ~20k tokens in history either.
 *
 * Pure text transform; the caller owns the spill write.
 */
object ToolResultCap {

    /** Inline ceiling for one result, in estimated tokens (dsh's generic spill cap). */
    const val MAX_INLINE_TOKENS = 12_500

    /** Tighter ceiling for re-runnable, high-volume tools. */
    const val TIGHT_INLINE_TOKENS = 8_000

    private val TIGHT = setOf(
        "shell_execute", "grep", "glob", "web_fetch", "web_search", "image_search",
        "turn_changes", "browser_use", "ssh_exec", "ssh_job_logs",
    )

    fun capTokens(toolName: String): Int =
        if (toolName in TIGHT) TIGHT_INLINE_TOKENS else MAX_INLINE_TOKENS

    fun needsCap(toolName: String, output: String): Boolean =
        ContextSizeMeter.estimateTokens(output) > capTokens(toolName)

    /**
     * Head+tail (4:1, as before) scaled down until the whole capped text —
     * notice included — fits the token cap, with an omission notice.
     * [spillPath] is the linux-visible path of the full text, or null/blank
     * when the spill write failed — then the notice says the middle is gone
     * and to re-run narrower, never pointing at a file that does not exist.
     */
    fun capped(toolName: String, output: String, spillPath: String?): String {
        if (!needsCap(toolName, output)) return output
        val cap = capTokens(toolName)
        fun assemble(keep: Int): String {
            val head = keep * 4 / 5
            val tail = keep - head
            val omitted = output.length - keep
            val notice = notice(toolName, omitted, output.length, spillPath)
            return output.take(head) + notice + output.takeLast(tail)
        }
        // Estimate-driven trim: the estimator is monotone in the kept
        // prefix/suffix, so binary-search the largest keep that fits.
        var lo = 0
        var hi = output.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (ContextSizeMeter.estimateTokens(assemble(mid)) <= cap) lo = mid else hi = mid - 1
        }
        var keep = lo
        var result = assemble(keep)
        // The omitted-count digits shrink as keep grows, which can make the
        // estimate non-monotone by a token at a digit boundary; settle it.
        while (keep > 0 && ContextSizeMeter.estimateTokens(result) > cap) {
            keep = (keep - maxOf(1, keep / 100)).coerceAtLeast(0)
            result = assemble(keep)
        }
        return result
    }

    private fun notice(toolName: String, omitted: Int, total: Int, spillPath: String?): String {
        val reread = toolName == "file_read"
        return if (!spillPath.isNullOrBlank()) {
            "\n\n[Tool result truncated: $omitted of $total chars omitted from the middle. " +
                "Full output saved to $spillPath — " +
                if (reread) {
                    "re-read the part you need with file_read offset/limit (range reads " +
                        "under the cap stay exact) or grep the saved file.]\n\n"
                } else {
                    "use file_read with offset/limit or grep it " +
                        "instead of re-running the tool.]\n\n"
                }
        } else {
            "\n\n[Tool result truncated: $omitted of $total chars omitted from the middle " +
                "and could not be saved. " +
                if (reread) {
                    "Re-read a narrower range with file_read offset/limit if you need it.]\n\n"
                } else {
                    "Re-run with a narrower query or pagination if you need it.]\n\n"
                }
        }
    }
}
