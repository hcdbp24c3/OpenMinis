package com.openminis.app.agent

/**
 * [fork: dsh spill] Generic cap for one tool result at admission time.
 *
 * Per-tool caps cover the tools we own, but MCP/browser/unknown tools could
 * return 200k+ chars straight into history and the DB, only caught before
 * the NEXT request by trim/offload — after it already cost a full-price
 * round. Learned from deepseek-harness's spill policy: oversized results
 * keep ordered head+tail inline, the full text is spilled to a recovery
 * file, and the model gets a notice with the omitted size and how to read
 * it back. `file_read`-family results are exempt (they already paginate;
 * capping them would create spill-of-read loops).
 *
 * Pure text transform; the caller owns the spill write.
 */
object ToolResultCap {

    /** Inline ceiling for one result, in chars (~15k tokens). */
    const val MAX_INLINE_CHARS = 60_000
    const val HEAD_CHARS = 40_000
    const val TAIL_CHARS = 10_000

    private val EXEMPT = setOf("file_read", "ssh_read")

    fun needsCap(toolName: String, output: String): Boolean =
        toolName !in EXEMPT && output.length > MAX_INLINE_CHARS

    /**
     * Head+tail with an omission notice. [spillPath] is the linux-visible
     * path of the full text, or null/blank when the spill write failed —
     * then the notice says the middle is gone and to re-run narrower,
     * never pointing at a file that does not exist.
     */
    fun capped(toolName: String, output: String, spillPath: String?): String {
        if (!needsCap(toolName, output)) return output
        val omitted = output.length - HEAD_CHARS - TAIL_CHARS
        val notice = if (!spillPath.isNullOrBlank()) {
            "\n\n[Tool result truncated: $omitted of ${output.length} chars omitted from the middle. " +
                "Full output saved to $spillPath — use file_read with offset/limit or grep it " +
                "instead of re-running the tool.]\n\n"
        } else {
            "\n\n[Tool result truncated: $omitted of ${output.length} chars omitted from the middle " +
                "and could not be saved. Re-run with a narrower query or pagination if you need it.]\n\n"
        }
        return output.take(HEAD_CHARS) + notice + output.takeLast(TAIL_CHARS)
    }
}
