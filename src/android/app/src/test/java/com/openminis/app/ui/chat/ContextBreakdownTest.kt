package com.openminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [fork: stats] Breakdown slices reconcile to the window. */
class ContextBreakdownTest {

    @Test
    fun `slices scale to measured used and free completes the window`() {
        val result = ContextBreakdown.build(
            raw = listOf(
                ContextBreakdown.Slice(ContextBreakdown.Kind.SYSTEM, 10_000),
                ContextBreakdown.Slice(ContextBreakdown.Kind.TOOL_RESULTS, 30_000),
                ContextBreakdown.Slice(ContextBreakdown.Kind.USER, 0),
            ),
            windowTokens = 1_048_576,
            measuredUsed = 615_600,
            largestToolResults = listOf("shell" to 20_000),
        )
        val nonFree = result.slices.filter { it.kind != ContextBreakdown.Kind.FREE }
        assertEquals(615_600L, nonFree.sumOf { it.tokens })
        assertEquals(1_048_576L, result.slices.sumOf { it.tokens })
        assertTrue(result.scaledToMeasured)
        // Largest tool result scales by the same factor.
        assertEquals(307_800L, result.largestToolResults.single().second)
    }

    @Test
    fun `unmeasured breakdown keeps raw estimates`() {
        val result = ContextBreakdown.build(
            raw = listOf(ContextBreakdown.Slice(ContextBreakdown.Kind.USER, 5_000)),
            windowTokens = 200_000,
            measuredUsed = 0,
        )
        assertEquals(200_000L, result.slices.sumOf { it.tokens })
        assertEquals(5_000L, result.slices.first().tokens)
    }

    @Test
    fun `formatter uses M above a million everywhere`() {
        assertEquals("615.6k", TokenCountFormatter.short(615_600))
        assertEquals("1M", TokenCountFormatter.short(1_048_576))
        assertEquals("1.5M", TokenCountFormatter.short(1_500_000))
    }
}
