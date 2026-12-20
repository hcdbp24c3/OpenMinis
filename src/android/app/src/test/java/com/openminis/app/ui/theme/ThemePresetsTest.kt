package com.openminis.app.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch2-theme] Hex parsing, custom derivation, one token source. */
class ThemePresetsTest {

    @Test
    fun `hex parsing`() {
        assertEquals(0xFF528AD2L, ThemePresets.parseHex("#528AD2"))
        assertEquals(0xFF528AD2L, ThemePresets.parseHex("528ad2"))
        assertEquals(0xFF55AA33L, ThemePresets.parseHex("#5A3"))
        assertEquals(0x80528AD2L, ThemePresets.parseHex("#80528AD2"))
        assertNull(ThemePresets.parseHex("#12"))
        assertNull(ThemePresets.parseHex("blue"))
        assertNull(ThemePresets.parseHex(""))
        assertEquals("#528AD2", ThemePresets.toHex(0xFF528AD2))
    }

    @Test
    fun `blend endpoints and midpoint`() {
        assertEquals(0xFF000000L, ThemePresets.blend(0xFF000000, 0xFFFFFFFF, 0.0))
        assertEquals(0xFFFFFFFFL, ThemePresets.blend(0xFF000000, 0xFFFFFFFF, 1.0))
        val mid = ThemePresets.blend(0xFF000000, 0xFFFFFFFF, 0.5)
        assertTrue(mid in 0xFF7F7F7FL..0xFF808080L)
    }

    @Test
    fun `on color picks readable text`() {
        assertEquals(0xFFFFFFFFL, ThemePresets.onColor(0xFF000000))
        assertEquals(0xFF111111L, ThemePresets.onColor(0xFFFFFFFF))
    }

    @Test
    fun `presets are complete light and dark pairs`() {
        assertTrue(ThemePresets.PRESETS.size >= 5)
        assertEquals(ThemePresets.DEFAULT_ID, ThemePresets.PRESETS[0].id)
        for (preset in ThemePresets.PRESETS) {
            assertTrue(
                "${preset.id} dark background should be darker than light",
                ThemePresets.luminance(preset.dark.background) <
                    ThemePresets.luminance(preset.light.background),
            )
            assertNotEquals(preset.light.primary, preset.dark.primary)
        }
        // Unknown id falls back to the default, never crashes.
        assertEquals(ThemePresets.DEFAULT_ID, ThemePresets.preset("nope").id)
    }

    @Test
    fun `custom palette derives a dark variant from the same picks`() {
        val light = ThemePresets.customTokens(0xFFD96C33, 0xFFFBF1EA, 0xFFFFFFFF, 0xFF2A1A12, dark = false)
        val dark = ThemePresets.customTokens(0xFFD96C33, 0xFFFBF1EA, 0xFFFFFFFF, 0xFF2A1A12, dark = true)
        assertEquals(0xFFD96C33L, light.primary)
        assertEquals(0xFFFBF1EAL, light.background)
        assertTrue(ThemePresets.luminance(dark.background) < 0.1)
        assertTrue(ThemePresets.luminance(dark.text) > 0.8)
        assertTrue(ThemePresets.luminance(dark.surface) > ThemePresets.luminance(dark.background))
    }

    @Test
    fun `chat palette and scheme come from the same tokens`() {
        val tokens = ThemePresets.preset("ocean").dark
        val palette = ThemePresets.chatPaletteFor(tokens, dark = true)
        assertEquals(Color(tokens.background), palette.background)
        assertEquals(Color(tokens.text), palette.primaryText)
        assertEquals(Color(tokens.link), palette.link)
        assertEquals(Color(tokens.userBubble), palette.userBubble)
        val scheme = colorSchemeFor(tokens, dark = true)
        assertEquals(Color(tokens.primary), scheme.primary)
        assertEquals(Color(tokens.background), scheme.background)
        assertEquals(Color(tokens.text), scheme.onSurface)
    }

    @Test
    fun `default tokens keep the shipped colours`() {
        val light = ThemePresets.preset(ThemePresets.DEFAULT_ID).light
        assertEquals(0xFF528AD2L, light.primary)
        assertEquals(0xFFF2F2F7L, light.background)
        val dark = ThemePresets.preset(ThemePresets.DEFAULT_ID).dark
        assertEquals(0xFF6A94CEL, dark.primary)
        assertEquals(0xFF000000L, dark.background)
    }
}
