package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [fork: context ring] No red/amber alarm glow; neutral ring by Send/Voice. */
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
}
