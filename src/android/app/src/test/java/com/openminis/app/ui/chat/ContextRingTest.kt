package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [fork: context ring] No alarm glow; coloured ring by Send/Voice, provider figure on reopen. */
class ContextRingTest {

    private fun mainFile(path: String): String = ProductionSources.read(path)

    @Test
    fun `no alarm glow colours remain in composer usage UI`() {
        val ui = mainFile("ui/chat/ContextUsageHintUi.kt")
        val screen = mainFile("ui/chat/ChatScreen.kt")
        assertFalse(ui.contains("0xFFE53935"))
        assertFalse(ui.contains("0xFFFFB300"))
        assertFalse(ui.contains("contextUsageGlow"))
        assertFalse(screen.contains("contextUsageGlow"))
    }

    @Test
    fun `ring sits left of voice and opens token sheet`() {
        val screen = mainFile("ui/chat/ChatScreen.kt")
        val ring = screen.indexOf("ContextRingButton(")
        val mic = screen.indexOf("MicButton(", ring)
        assertTrue(ring >= 0 && mic > ring)
        assertTrue(screen.contains("onClick = { showTokenUsageSheet = true }"))
    }

    @Test
    fun `ring fraction clamps and percent is the figure`() {
        val over = ContextUsage(usedTokens = 250_000, windowTokens = 200_000)
        assertEquals(125, over.percent)
        assertTrue(over.fraction > 1.0)
        assertEquals(null, ContextUsage.from(0, 200_000))
        assertEquals(null, ContextUsage.from(1000, null))
    }

    @Test
    fun `device case 615_6k of a 1M window reads 59 not 99`() {
        // Screenshot 2026-12-18: ctx:615.6k on gemini-4-hydrogen (catalog
        // window 1,048,576) showed 99 because reopening replaced the
        // provider count with an estimate. The figure itself is 59%.
        val policy = com.openminis.app.data.ContextPolicy.forContextWindow(1_048_576)
        val usage = ContextUsage(
            usedTokens = 615_600, windowTokens = 1_048_576,
            offloadThresholdTokens = policy.offloadThreshold,
            compactThresholdTokens = policy.compactThreshold,
        )
        assertEquals(59, usage.displayPercent)
        assertEquals(ContextRingBand.GREEN, contextRingBand(usage))
    }

    @Test
    fun `display percent never rounds up to 100 or down to 0`() {
        assertEquals(99, ContextUsage(996, 1000).displayPercent)
        assertEquals(100, ContextUsage(1000, 1000).displayPercent)
        assertEquals(100, ContextUsage(1250, 1000).displayPercent)
        assertEquals(1, ContextUsage(1, 100_000).displayPercent)
        assertEquals(0, ContextUsage(0, 1000).displayPercent)
    }

    @Test
    fun `cap denominator keeps the model window for labelling`() {
        val usage = ContextUsage.from(
            usedTokens = 615_600,
            windowTokens = 622_208,
            isUserCap = true,
            modelWindowTokens = 1_048_576,
        )!!
        assertTrue(usage.isUserCap)
        assertEquals(622_208, usage.windowTokens)
        assertEquals(1_048_576, usage.modelWindowTokens)
        assertEquals(99, usage.displayPercent)
    }

    @Test
    fun `colour bands are green yellow red at the policy thresholds`() {
        // [fork: early compact] Edges come from the policy, not percentages:
        // 1M native = offload 700K, compact 800K.
        val policy = com.openminis.app.data.ContextPolicy.forContextWindow(1_000_000)
        fun band(used: Int) = contextRingBand(
            used, 1_000_000, policy.offloadThreshold, policy.compactThreshold,
        )
        assertEquals(ContextRingBand.GREEN, band(0))
        assertEquals(ContextRingBand.GREEN, band(699_999))
        assertEquals(ContextRingBand.YELLOW, band(700_000))
        assertEquals(ContextRingBand.YELLOW, band(799_999))
        assertEquals(ContextRingBand.RED, band(800_000))
        assertEquals(ContextRingBand.RED, band(1_250_000))
        // A user cap has its own edges (32K cap: 20,800 / 25,600).
        val cap = com.openminis.app.data.ContextPolicy.forUserCap(32_000)
        assertEquals(ContextRingBand.GREEN,
            contextRingBand(20_799, 32_000, cap.offloadThreshold, cap.compactThreshold))
        assertEquals(ContextRingBand.YELLOW,
            contextRingBand(20_800, 32_000, cap.offloadThreshold, cap.compactThreshold))
        assertEquals(ContextRingBand.RED,
            contextRingBand(25_600, 32_000, cap.offloadThreshold, cap.compactThreshold))
        // Exactly three colours, green/yellow/red in that order.
        val colours = ContextRingBand.entries.map(::contextRingBandColor)
        assertEquals(3, colours.toSet().size)
        assertTrue(colours[0].green > colours[0].red)
        assertTrue(colours[1].red > 0.9f && colours[1].green > 0.6f && colours[1].blue < 0.3f)
        assertTrue(colours[2].red > colours[2].green && colours[2].red > colours[2].blue)
    }

    @Test
    fun `bands tell the truth on tiers with no compact line`() {
        // 48K native: offload/exhaust 38K, no compact line. Yellow from
        // 38K, red only at the ceiling itself.
        val small = com.openminis.app.data.ContextPolicy.forContextWindow(48_000)
        fun band48(used: Int) = contextRingBand(
            used, 48_000, small.offloadThreshold, small.compactThreshold,
        )
        assertEquals(ContextRingBand.GREEN, band48(37_999))
        assertEquals(ContextRingBand.YELLOW, band48(38_000))
        assertEquals(ContextRingBand.YELLOW, band48(47_999))
        assertEquals(ContextRingBand.RED, band48(48_000))
        // <32K: no lines at all; yellow at 90% (the exhausted line), red at W.
        val tiny = com.openminis.app.data.ContextPolicy.forContextWindow(16_000)
        fun band16(used: Int) = contextRingBand(
            used, 16_000, tiny.offloadThreshold, tiny.compactThreshold,
        )
        assertEquals(ContextRingBand.GREEN, band16(14_399))
        assertEquals(ContextRingBand.YELLOW, band16(14_400))
        assertEquals(ContextRingBand.RED, band16(16_000))
    }

    @Test
    fun `sheet caption numbers are the policy numbers`() {
        // The caption reads usage.compactThresholdTokens / percent / left —
        // pin them against the policy for a native and a capped window.
        val policy = com.openminis.app.data.ContextPolicy.forContextWindow(128_000)
        val usage = ContextUsage(
            usedTokens = 50_000, windowTokens = 128_000,
            offloadThresholdTokens = policy.offloadThreshold,
            compactThresholdTokens = policy.compactThreshold,
        )
        assertEquals(98_816, usage.compactThresholdTokens)
        assertEquals(89_600, usage.offloadThresholdTokens)
        assertEquals(48_816, usage.tokensUntilCompact)
        assertEquals("77.2%", formatThresholdPercent(usage.compactThresholdPercent!!))
        val capUsage = ContextUsage(
            usedTokens = 900_000, windowTokens = 1_000_000,
            offloadThresholdTokens = 700_000, compactThresholdTokens = 800_000,
        )
        assertEquals(0, capUsage.tokensUntilCompact)
        assertEquals("80%", formatThresholdPercent(capUsage.compactThresholdPercent!!))
        // No line: caption falls to the truthful no-threshold wording.
        val none = ContextUsage(usedTokens = 40_000, windowTokens = 48_000,
            offloadThresholdTokens = 38_000, compactThresholdTokens = 0)
        assertEquals(null, none.compactThresholdPercent)
        assertEquals(null, none.tokensUntilCompact)
        val sheet = mainFile("ui/chat/TokenUsageSheet.kt")
        assertTrue(sheet.contains("usage.compactThresholdTokens"))
        assertTrue(sheet.contains("token_usage_compact_none_offload_at"))
        assertFalse("threshold must not be remember-frozen",
            sheet.contains("remember { viewModel.contextCompactThreshold() }"))
        assertFalse("max output must not be remember-frozen",
            sheet.contains("remember { viewModel.currentModelMaxOutputTokens }"))
    }

    fun `ring is one solid band colour without the double circle or glow`() {
        val ring = mainFile("ui/chat/ContextRingButton.kt")
        assertFalse(ring.contains("sweepGradient"))
        assertTrue(ring.contains("contextRingBandColor"))
        assertTrue(ring.contains("animateFloatAsState"))
        assertFalse(ring.contains("inputIconBg"))
        assertFalse(ring.contains("inputIconBorder"))
        // The stats dial shares the same three colours.
        val sheet = mainFile("ui/chat/TokenUsageSheet.kt")
        assertTrue(sheet.contains("contextRingBandColor"))
        assertFalse(sheet.contains("sweepGradient"))
    }

    @Test
    fun `load seeds provider count instead of estimate when uncompacted`() {
        val vm = mainFile("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("marker == null && reportedContextTokens != null"))
        assertTrue(vm.contains("_contextUsedIsEstimate.value = false"))
        assertTrue(vm.contains("private fun currentContextUsage()"))
    }
}
