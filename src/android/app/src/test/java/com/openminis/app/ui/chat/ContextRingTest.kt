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
        val usage = ContextUsage(usedTokens = 615_600, windowTokens = 1_048_576)
        assertEquals(59, usage.displayPercent)
        assertEquals(ContextRingBand.GREEN, contextRingBand(usage.fraction))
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
        // Green below offload (70%), yellow to compaction (85%), red above.
        assertEquals(ContextRingBand.GREEN, contextRingBand(0.0))
        assertEquals(ContextRingBand.GREEN, contextRingBand(0.03))
        assertEquals(ContextRingBand.GREEN, contextRingBand(0.699))
        assertEquals(ContextRingBand.YELLOW, contextRingBand(0.70))
        assertEquals(ContextRingBand.YELLOW, contextRingBand(0.849))
        assertEquals(ContextRingBand.RED, contextRingBand(0.85))
        assertEquals(ContextRingBand.RED, contextRingBand(1.0))
        assertEquals(ContextRingBand.RED, contextRingBand(1.25))
        // Exactly three colours, green/yellow/red in that order.
        val colours = ContextRingBand.entries.map(::contextRingBandColor)
        assertEquals(3, colours.toSet().size)
        assertTrue(colours[0].green > colours[0].red)
        assertTrue(colours[1].red > 0.9f && colours[1].green > 0.6f && colours[1].blue < 0.3f)
        assertTrue(colours[2].red > colours[2].green && colours[2].red > colours[2].blue)
    }

    @Test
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
