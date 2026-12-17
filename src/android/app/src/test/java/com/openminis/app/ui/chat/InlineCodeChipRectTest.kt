package com.openminis.app.ui.chat

import androidx.compose.ui.geometry.Rect
import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Inline-code chip rects are computed once per layout and only painted in
 * draw. The merge is the pure part: per-character boxes in, one rect per
 * (chip, line) out.
 */
class InlineCodeChipRectTest {

    private fun char(chip: Int, line: Int, left: Float, width: Float = 10f, baseline: Float = 20f + line * 24f) =
        InlineCodeCharBox(chip, line, Rect(left, baseline - 12f, left + width, baseline + 4f), baseline)

    @Test
    fun `one chip on one line merges its characters into one rect`() {
        val rects = mergeInlineCodeChipRects(
            listOf(char(0, 0, 30f), char(0, 0, 40f), char(0, 0, 50f)),
            aboveBaseline = 16f, belowBaseline = 6f,
        )
        assertEquals(listOf(Rect(30f, 4f, 60f, 26f)), rects)
    }

    @Test
    fun `a wrapped chip gets one rect per line`() {
        val rects = mergeInlineCodeChipRects(
            listOf(
                char(0, 0, 200f), char(0, 0, 210f),
                char(0, 1, 0f), char(0, 1, 10f), char(0, 1, 20f),
            ),
            aboveBaseline = 16f, belowBaseline = 6f,
        )
        assertEquals(
            listOf(Rect(200f, 4f, 220f, 26f), Rect(0f, 28f, 30f, 50f)),
            rects,
        )
    }

    @Test
    fun `two chips on one line stay two rects, in order`() {
        val rects = mergeInlineCodeChipRects(
            listOf(char(0, 0, 10f), char(1, 0, 100f), char(1, 0, 110f)),
            aboveBaseline = 16f, belowBaseline = 6f,
        )
        assertEquals(listOf(Rect(10f, 4f, 20f, 26f), Rect(100f, 4f, 120f, 26f)), rects)
    }

    @Test
    fun `zero-width boxes contribute no edge and an all-zero chip vanishes`() {
        val rects = mergeInlineCodeChipRects(
            listOf(
                char(0, 0, 0f, width = 0f), // soft line break box
                char(0, 0, 30f),
                char(1, 0, 90f, width = 0f),
            ),
            aboveBaseline = 16f, belowBaseline = 6f,
        )
        assertEquals(listOf(Rect(30f, 4f, 40f, 26f)), rects)
        assertEquals(
            emptyList<Rect>(),
            mergeInlineCodeChipRects(emptyList(), aboveBaseline = 16f, belowBaseline = 6f),
        )
    }

    @Test
    fun `wiring - rects compute in onTextLayout, draw only paints them`() {
        val src = ProductionSources.read("ui/chat/StreamingMarkdownText.kt")
        assertTrue(src.contains("inlineCodeRectsHolder[0] = if (hasInlineCodeAnnotation) {"))
        assertTrue(src.contains("computeInlineCodeChipRects(result, inlineCodeBand)"))
        val draw = src.substringAfter("// Cached per layout (onTextLayout): painting only.")
            .substringBefore("    )\n}")
        assertTrue(draw.contains("for (rect in rects)"))
        assertFalse("draw must not re-walk character boxes", draw.contains("getBoundingBox"))
        assertFalse("draw must not re-fetch annotations", draw.contains("getStringAnnotations"))
    }
}
