package com.openminis.app.agent

import com.openminis.app.data.ContextSizeMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [fork: dsh spill] [fork: tool-prune] Token-aware admission cap. */
class ToolResultCapTest {

    @Test
    fun `small results pass through untouched`() {
        val out = "x".repeat(1000)
        assertFalse(ToolResultCap.needsCap("mcp_tool", out))
        assertEquals(out, ToolResultCap.capped("mcp_tool", out, "/var/minis/offloads/tools/a.txt"))
    }

    @Test
    fun `cap is in tokens, not chars`() {
        // 60k ASCII letters ≈ 13.3k tokens: over the 12.5k generic cap.
        assertTrue(ToolResultCap.needsCap("mcp_tool", "x".repeat(60_000)))
        // 50k letters ≈ 11.1k tokens stays under it.
        assertFalse(ToolResultCap.needsCap("mcp_tool", "x".repeat(50_000)))
        // Dense text caps far below the old 60k-char ceiling: 13k CJK
        // chars ≈ 13k tokens.
        assertTrue(ToolResultCap.needsCap("mcp_tool", "想".repeat(13_000)))
        assertFalse(ToolResultCap.needsCap("mcp_tool", "想".repeat(12_000)))
    }

    @Test
    fun `noisy re-runnable tools get the tighter cap`() {
        // 40k letters ≈ 8.9k tokens: under generic, over tight.
        val out = "x".repeat(40_000)
        assertFalse(ToolResultCap.needsCap("mcp_tool", out))
        for (tool in listOf("shell_execute", "grep", "glob", "web_fetch", "web_search", "turn_changes", "browser_use")) {
            assertTrue(tool, ToolResultCap.needsCap(tool, out))
            val capped = ToolResultCap.capped(tool, out, "/var/minis/offloads/tools/a.txt")
            assertTrue(tool, ContextSizeMeter.estimateTokens(capped) <= ToolResultCap.TIGHT_INLINE_TOKENS)
        }
    }

    @Test
    fun `file_read is capped too, range reads under the cap stay exact`() {
        val big = "x".repeat(100_000)
        assertTrue(ToolResultCap.needsCap("file_read", big))
        val capped = ToolResultCap.capped("file_read", big, "/var/minis/offloads/tools/read_1.txt")
        assertTrue(ContextSizeMeter.estimateTokens(capped) <= ToolResultCap.MAX_INLINE_TOKENS)
        assertTrue(capped.contains("/var/minis/offloads/tools/read_1.txt"))
        assertTrue("notice points at offset/limit re-read", capped.contains("offset/limit"))
        // A range read under the cap is byte-exact.
        val range = "x".repeat(50_000)
        assertFalse(ToolResultCap.needsCap("file_read", range))
        assertEquals(range, ToolResultCap.capped("file_read", range, null))
    }

    @Test
    fun `oversized keeps head and tail with spill notice, fitted to the token cap`() {
        val out = "H".repeat(50_000) + "M".repeat(50_000) + "T".repeat(50_000)
        val capped = ToolResultCap.capped("mcp_tool", out, "/var/minis/offloads/tools/mcp_1.txt")
        assertTrue(capped.startsWith("H"))
        assertTrue(capped.endsWith("T"))
        assertTrue("middle is gone", !capped.contains("M"))
        assertTrue(capped.contains("of 150000 chars omitted"))
        assertTrue(capped.contains("/var/minis/offloads/tools/mcp_1.txt"))
        assertTrue(
            "fits the cap: ${ContextSizeMeter.estimateTokens(capped)}",
            ContextSizeMeter.estimateTokens(capped) <= ToolResultCap.MAX_INLINE_TOKENS,
        )
        // Head keeps roughly 4x the tail, as before.
        val head = capped.takeWhile { it == 'H' }.length
        val tail = capped.takeLastWhile { it == 'T' }.length
        assertTrue("head $head tail $tail", head in (tail * 3)..(tail * 5))
    }

    @Test
    fun `failed spill never points at a missing file`() {
        val out = "x".repeat(100_000)
        val capped = ToolResultCap.capped("mcp_tool", out, "")
        assertTrue(capped.contains("could not be saved"))
        assertFalse(capped.contains("/var/minis/"))
        val read = ToolResultCap.capped("file_read", out, null)
        assertTrue(read.contains("could not be saved"))
        assertTrue(read.contains("offset/limit"))
    }
}
