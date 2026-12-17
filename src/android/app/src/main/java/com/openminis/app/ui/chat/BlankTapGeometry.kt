package com.openminis.app.ui.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/**
 * Decides whether a tap on a reply's text block is "blank", on text, or a
 * near miss beside a link / inline code - only an on-text tap may act.
 *
 * Blank used to be whenever the tap missed the bounding box of the character
 * nearest to it, which made the leading between two lines, the gap between two
 * words and a tap a few dp beside a link all blank. Now a tap is blank only
 * when it is clearly away from content. Pure (geometry in px, thresholds in
 * dp scaled by [density]) so it is unit-tested on the JVM.
 */
internal object BlankTapGeometry {
    /**
     * Horizontal distance a tap must keep from a line's text to be blank: a
     * finger's contact patch is ~7-10mm wide, so a tap aimed at the last word of
     * a line routinely lands a dozen dp past it.
     */
    const val TEXT_CLEARANCE_DP = 24f

    /**
     * Vertical reach of a line beyond its own box: a tap in the leading just
     * below a short line but above a long one must not count as blank beside
     * the short one.
     */
    const val LINE_VERTICAL_CLEARANCE_DP = 8f

    /**
     * Keep-out around links and inline code: a near miss there is far more
     * likely an attempt to hit them than a deliberate blank tap, so it does
     * nothing at all.
     */
    const val INTERACTIVE_CLEARANCE_DP = 20f

    enum class Kind {
        /** Clearly away from text and interactive spans: does nothing. */
        BLANK,
        /** On or beside text: links / code act only when ON their glyphs. */
        TEXT,
        /** Near (not on) a link or inline code: do nothing. */
        NEAR_INTERACTIVE,
        /** A selection is active, or the press was a long press: never blank. */
        SUPPRESSED,
    }

    /**
     * @param lines each line's ink box (left/right = the line's text extent,
     *   top/bottom = its line box), in the block's own px coordinates.
     * @param interactive the box of every url / inline-code span, one per line
     *   it covers (a wrapped link is several boxes, not one wide rectangle).
     */
    fun decide(
        tap: Offset,
        lines: List<Rect>,
        interactive: List<Rect>,
        density: Float,
        selectionActive: Boolean,
        longPress: Boolean,
    ): Kind {
        if (selectionActive || longPress) return Kind.SUPPRESSED
        val keepOut = INTERACTIVE_CLEARANCE_DP * density
        for (r in interactive) {
            if (r.contains(tap)) return Kind.TEXT
        }
        for (r in interactive) {
            if (r.inflate(keepOut).contains(tap)) return Kind.NEAR_INTERACTIVE
        }
        val margin = TEXT_CLEARANCE_DP * density
        val reach = LINE_VERTICAL_CLEARANCE_DP * density
        for (line in lines) {
            // An empty line (left == right) has no text to keep away from.
            if (line.right <= line.left) continue
            val inBand = tap.y >= line.top - reach && tap.y <= line.bottom + reach
            if (!inBand) continue
            if (tap.x > line.left - margin && tap.x < line.right + margin) return Kind.TEXT
        }
        return Kind.BLANK
    }
}

