package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [fork: dsh spill] Generic tool-result admission cap. */
class ToolResultCapTest {

    @Test
    fun `small results pass through untouched`() {
        val out = "x".repeat(1000)
        assertFalse(ToolResultCap.needsCap("mcp_tool", out))
        assertEquals(out, ToolResultCap.capped("mcp_tool", out, "/var/minis/offloads/tools/a.txt"))
    }

    @Test
    fun `file_read family is exempt`() {
        val out = "x".repeat(ToolResultCap.MAX_INLINE_CHARS + 1)
        assertFalse(ToolResultCap.needsCap("file_read", out))
        assertFalse(ToolResultCap.needsCap("ssh_read", out))
        assertTrue(ToolResultCap.needsCap("browser_use", out))
    }

    @Test
    fun `oversized keeps head and tail with spill notice`() {
        val out = "H".repeat(50_000) + "M".repeat(50_000) + "T".repeat(50_000)
        val capped = ToolResultCap.capped("mcp_tool", out, "/var/minis/offloads/tools/mcp_1.txt")
        assertTrue(capped.startsWith("H".repeat(ToolResultCap.HEAD_CHARS)))
        assertTrue(capped.endsWith("T".repeat(ToolResultCap.TAIL_CHARS)))
        assertTrue(capped.contains("100000 of 150000 chars omitted"))
        assertTrue(capped.contains("/var/minis/offloads/tools/mcp_1.txt"))
        assertTrue(capped.length < ToolResultCap.MAX_INLINE_CHARS)
    }

    @Test
    fun `failed spill never points at a missing file`() {
        val out = "x".repeat(ToolResultCap.MAX_INLINE_CHARS + 5000)
        val capped = ToolResultCap.capped("mcp_tool", out, "")
        assertTrue(capped.contains("could not be saved"))
        assertFalse(capped.contains("/var/minis/"))
    }
}
