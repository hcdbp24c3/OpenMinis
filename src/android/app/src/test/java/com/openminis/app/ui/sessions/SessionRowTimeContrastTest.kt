package com.openminis.app.ui.sessions

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m13-home-time] The time label at the right of a home list row
 * must be readable: at least 4.5:1 (WCAG AA) against every row background, in
 * both themes. The colours are read from the real theme source, so a theme
 * change that makes the label dim again fails here.
 */
class SessionRowTimeContrastTest {

    private val theme: String = ProductionSources.read("ui/theme/Theme.kt")
    private val screen: String = ProductionSources.read("ui/sessions/SessionListScreen.kt")

    /** 0xRRGGBB of `private val <name> = Color(0xFFRRGGBB)` in Theme.kt. */
    private fun themeColor(name: String): Int {
        val marker = "private val $name = Color(0xFF"
        val at: Int = theme.indexOf(marker)
        assertTrue("theme colour $name not found", at >= 0)
        val hex: String = theme.substring(at + marker.length, at + marker.length + 6)
        return hex.toInt(16)
    }

    private fun alpha(): Double {
        val marker = "private const val SESSION_ROW_TIME_ALPHA = "
        val at: Int = screen.indexOf(marker)
        assertTrue("alpha constant not found", at >= 0)
        val end: Int = screen.indexOf('f', at + marker.length)
        assertTrue(end > at)
        return screen.substring(at + marker.length, end).toDouble()
    }

    private fun channel(rgb: Int, shift: Int): Int = (rgb shr shift) and 0xFF

    private fun over(fg: Int, bg: Int, a: Double): Int {
        var out = 0
        for (shift in intArrayOf(16, 8, 0)) {
            val mixed: Int = Math.round(channel(fg, shift) * a + channel(bg, shift) * (1.0 - a)).toInt()
            out = out or (mixed shl shift)
        }
        return out
    }

    private fun linear(c: Int): Double {
        val v: Double = c / 255.0
        return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    private fun luminance(rgb: Int): Double =
        0.2126 * linear(channel(rgb, 16)) + 0.7152 * linear(channel(rgb, 8)) + 0.0722 * linear(channel(rgb, 0))

    private fun contrast(a: Int, b: Int): Double {
        val la: Double = luminance(a)
        val lb: Double = luminance(b)
        val hi: Double = if (la > lb) la else lb
        val lo: Double = if (la > lb) lb else la
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun assertReadable(label: String, ink: Int, background: Int) {
        val shown: Int = over(ink, background, alpha())
        val ratio: Double = contrast(shown, background)
        assertTrue("$label: contrast $ratio is below 4.5", ratio >= 4.5)
    }

    @Test
    fun contrastMathMatchesWcagReferenceValues() {
        assertEquals(21.0, contrast(0xFFFFFF, 0x000000), 0.001)
        assertEquals(1.0, contrast(0x777777, 0x777777), 0.001)
        // The old label colour on the black home screen: unreadable.
        assertTrue(contrast(themeColor("NeutralDarkOutline"), themeColor("NeutralDarkGroupedBg")) < 2.0)
    }

    @Test
    fun timeLabelIsReadableOnEveryDarkRowBackground() {
        val ink: Int = themeColor("TealDarkOnSurfaceVariant")
        val plain: Int = themeColor("NeutralDarkGroupedBg")
        assertReadable("dark plain", ink, plain)
        assertReadable("dark folder card", ink, themeColor("NeutralDarkGroupedCard"))
        assertReadable("dark selected", ink, over(themeColor("TealDarkPrimary"), plain, 0.12))
    }

    @Test
    fun timeLabelIsReadableOnEveryLightRowBackground() {
        val ink: Int = themeColor("TealOnSurfaceVariant")
        val plain: Int = themeColor("NeutralGroupedBg")
        assertReadable("light plain", ink, plain)
        assertReadable("light folder card", ink, themeColor("NeutralGroupedCard"))
        assertReadable("light selected", ink, over(themeColor("TealPrimary"), plain, 0.12))
    }

    @Test
    fun bothHomeTimeLabelsUseTheReadableColour() {
        val uses: Int = screen.split("color = sessionRowTimeColor()").size - 1
        assertEquals(2, uses)
        assertTrue(screen.contains("MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = SESSION_ROW_TIME_ALPHA)"))
        // The session row's label is no longer drawn in the border colour.
        val row: Int = screen.indexOf("text = timeText,")
        assertTrue(row >= 0)
        val after: String = screen.substring(row, minOf(screen.length, row + 160))
        assertTrue(!after.contains("colorScheme.outline"))
    }
}
