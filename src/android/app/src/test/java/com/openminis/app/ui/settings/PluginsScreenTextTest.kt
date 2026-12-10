package com.openminis.app.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** [T-coding-m14-plugins] The Plugins screen's wording rules. */
class PluginsScreenTextTest {

    @Test
    fun aChangedListCountsAsNotAllowed() {
        assertEquals(PluginsScreenText.GATE_OFF, PluginsScreenText.gateState("", "abc"))
        assertEquals(PluginsScreenText.GATE_ON, PluginsScreenText.gateState("abc", "abc"))
        assertEquals(PluginsScreenText.GATE_CHANGED, PluginsScreenText.gateState("abc", "abd"))
    }

    @Test
    fun listSubtitleSaysWhatIsActive() {
        assertEquals("v1.0.0 · Off", PluginsScreenText.listSubtitle("1.0.0", false, 3, 1, 1, true))
        assertEquals("v1.0.0 · On", PluginsScreenText.listSubtitle("1.0.0", true, 0, 0, 0, false))
        assertEquals("v1.0.0 · On · 1 skill", PluginsScreenText.listSubtitle("1.0.0", true, 1, 0, 0, false))
        assertEquals(
            "v2 · On · 3 skills, 2 MCP servers, 1 sub-agent, hooks",
            PluginsScreenText.listSubtitle("2", true, 3, 2, 1, true),
        )
    }

    @Test
    fun sizes() {
        assertEquals("512 B", PluginsScreenText.sizeText(512L))
        assertEquals("2 KB", PluginsScreenText.sizeText(2048L))
        assertEquals("1.5 MB", PluginsScreenText.sizeText(1024L * 1024L * 3L / 2L))
    }
}
