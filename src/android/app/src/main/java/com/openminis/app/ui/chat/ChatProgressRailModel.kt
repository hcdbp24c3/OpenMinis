package com.openminis.app.ui.chat

/**
 * [T-chat-progress-rail] Pure maths behind the conversation progress rail: the
 * strip on the chat's right edge with one tick per user message, which can be
 * tapped or dragged along to scrub through the conversation.
 *
 * Nothing here touches Compose or Android, so the mapping from messages to
 * ticks, from the viewport to the highlighted tick, and the windowing of a
 * long chat onto a short rail are all unit-tested on the JVM.
 *
 * Vocabulary: a MARKER is one user message (oldest first). A SLOT is one tick
 * position on the rail, top to bottom. Every tick stands for exactly one
 * marker. [T-coding-m13-rail] A chat with more markers than the rail has room
 * for is WINDOWED: the rail shows a run of consecutive markers starting at a
 * WINDOW START, and that window slides along the conversation. There is no
 * cap on the number of markers.
 */
internal object ChatProgressRailModel {

    /** Below this many user messages the rail is not worth showing. */
    const val MIN_MARKERS = 2

    /**
     * How close (in ticks) the highlighted tick may get to either end of a
     * windowed rail before the window slides to keep some context around it.
     */
    const val FOLLOW_MARGIN = 2

    /** Longest preview text, in characters (about three lines of the bubble). */
    const val PREVIEW_MAX_CHARS = 140

    /** Longest first-line-of-the-reply text shown under a preview. */
    const val REPLY_MAX_CHARS = 60

    data class Marker(val messageId: String, val preview: String)

    /** One line of preview: whitespace runs collapsed, capped with an ellipsis. */
    fun preview(content: String): String = preview(content, PREVIEW_MAX_CHARS)

    /** [preview] with an explicit cap of [maxChars] characters. */
    fun preview(content: String, maxChars: Int): String {
        val cap = maxChars.coerceAtLeast(1)
        val out = StringBuilder()
        var pendingSpace = false
        var i = 0
        // Never walk a huge pasted message end to end for a short preview.
        val scanLimit = minOf(content.length, cap * 8)
        while (i < scanLimit && out.length <= cap) {
            val c = content[i]
            if (c.isWhitespace()) {
                pendingSpace = out.isNotEmpty()
            } else {
                if (pendingSpace) out.append(' ')
                pendingSpace = false
                out.append(c)
            }
            i++
        }
        if (out.length > cap) {
            return out.substring(0, cap).trimEnd() + "…"
        }
        if (i < content.length && content.substring(i).isNotBlank()) {
            return out.toString() + "…"
        }
        return out.toString()
    }

    /**
     * The first line of [content] as a preview of at most [maxChars]
     * characters: leading blank lines skipped, cut at the first line break.
     */
    fun firstLine(content: String, maxChars: Int): String {
        var start = 0
        while (start < content.length && content[start].isWhitespace()) start++
        if (start >= content.length) return ""
        val scanEnd = minOf(content.length, start + maxChars.coerceAtLeast(1) * 8)
        var end = start
        while (end < scanEnd && content[end] != '\n' && content[end] != '\r') end++
        val line = preview(content.substring(start, end), maxChars)
        // Cut by the scan limit, not by a line break: say so.
        if (end == scanEnd && end < content.length && !line.endsWith("…")) return line + "…"
        return line
    }

    /**
     * How many ticks to draw: none for a short chat or a rail with no room,
     * one per marker when they fit, otherwise as many as fit (the rail is
     * then a window onto the markers; see [followWindowStart]).
     */
    fun slotCount(markerCount: Int, roomForSlots: Int): Int {
        if (markerCount < MIN_MARKERS) return 0
        if (roomForSlots < MIN_MARKERS) return 0
        return minOf(markerCount, roomForSlots)
    }

    /**
     * The marker the viewport is "in": the newest user message at or before
     * the anchor row (see [rowReached] for how the caller picks that row).
     *
     * [markerRowPos] holds each marker's row position (oldest row = 0), oldest
     * marker first; a marker whose row is not known (not published yet, or
     * outside the loaded part of a long chat) is [UNKNOWN_POS].
     * Returns -1 when there are no markers, and the first marker when the
     * anchor sits above every one of them.
     */
    fun activeMarker(markerRowPos: IntArray, anchorRowPos: Int): Int {
        if (markerRowPos.isEmpty()) return -1
        var i = markerRowPos.size - 1
        while (i >= 0) {
            val p = markerRowPos[i]
            if (p != UNKNOWN_POS && p <= anchorRowPos) return i
            i--
        }
        return 0
    }

    const val UNKNOWN_POS = Int.MAX_VALUE

    /**
     * [T-coding-m13-rail] Whether a visible row counts as "reached" when
     * working out the highlighted marker. The anchor row is the NEWEST reached
     * row.
     *
     * Measured the way a bottom-anchored (reverseLayout) list reports it:
     * [rowOffset] is the distance from the bottom of the content area up to
     * the row's bottom edge, [rowSize] its height, [viewportEnd] the distance
     * up to the top of the viewport.
     *
     * A row is reached once its top edge is in the top third of the viewport
     * or above it: the message the user is reading, not only the row that
     * happens to be cut off by the top edge. (The old rule looked at the top
     * row alone, so with the last question fully on screen but the tail of
     * the previous answer still peeking in above it, the previous tick was
     * highlighted.) With the list resting at its newest end every visible row
     * is reached, because nothing below can be scrolled up any further.
     */
    fun rowReached(rowOffset: Int, rowSize: Int, viewportEnd: Int, atNewestEnd: Boolean): Boolean {
        if (atNewestEnd) return true
        val rowTop: Long = rowOffset.toLong() + rowSize.toLong()
        val line: Long = viewportEnd.toLong() - viewportEnd.toLong() / 3L
        return rowTop >= line
    }

    /** The slot under a touch at [y] on a rail [height] tall. */
    fun slotAt(y: Float, height: Float, slots: Int): Int {
        if (slots <= 0 || height <= 0f) return 0
        return ((y / height) * slots).toInt().coerceIn(0, slots - 1)
    }

    // ── [T-coding-m13-rail] Windowing: any number of markers ────────────────

    /** Largest window start: the window never runs past the last marker. */
    fun maxWindowStart(markerCount: Int, slots: Int): Int {
        if (slots <= 0) return 0
        return (markerCount - slots).coerceAtLeast(0)
    }

    /**
     * Where to put the window when there is no earlier position to keep: the
     * tick of [marker] sits as far down the rail as the marker is through the
     * conversation (first marker at the top, last at the bottom).
     */
    fun restingWindowStart(marker: Int, markerCount: Int, slots: Int): Int {
        val max = maxWindowStart(markerCount, slots)
        if (max == 0 || markerCount <= 0) return 0
        val m = marker.coerceIn(0, markerCount - 1)
        val tick = ((m.toLong() * slots.toLong()) / markerCount.toLong()).toInt()
        return (m - tick).coerceIn(0, max)
    }

    /**
     * The window start that keeps [focus] (the highlighted marker) on the
     * rail, moving the window as little as possible from [previousStart].
     *
     * The window only slides when the focus comes within [FOLLOW_MARGIN]
     * ticks of an end, so ordinary scrolling leaves the ticks still and they
     * shift one at a time near the ends. A negative [previousStart] means
     * "not placed yet" ([restingWindowStart]); a negative [focus] (nothing
     * highlighted) keeps the window where it was, or shows the newest markers
     * when it was never placed.
     */
    fun followWindowStart(previousStart: Int, focus: Int, markerCount: Int, slots: Int): Int {
        val max = maxWindowStart(markerCount, slots)
        if (max == 0) return 0
        if (focus < 0) return if (previousStart < 0) max else previousStart.coerceIn(0, max)
        val f = focus.coerceIn(0, markerCount - 1)
        if (previousStart < 0) return restingWindowStart(f, markerCount, slots)
        var start = previousStart.coerceIn(0, max)
        val margin = minOf(FOLLOW_MARGIN, (slots - 1) / 2)
        if (f < start + margin) start = f - margin
        if (f > start + slots - 1 - margin) start = f - (slots - 1 - margin)
        return start.coerceIn(0, max)
    }

    /** The marker drawn at [tick] of a rail whose window starts at [windowStart]. */
    fun markerOfTick(tick: Int, windowStart: Int, markerCount: Int, slots: Int): Int {
        if (markerCount <= 0 || slots <= 0) return -1
        val t = tick.coerceIn(0, slots - 1)
        return (windowStart.coerceAtLeast(0) + t).coerceIn(0, markerCount - 1)
    }

    /**
     * The tick [marker] is drawn at, or -1 when it is outside the window
     * (nothing to highlight).
     */
    fun tickOfMarker(marker: Int, windowStart: Int, slots: Int): Int {
        if (marker < 0 || slots <= 0) return -1
        val t = marker - windowStart
        return if (t in 0 until slots) t else -1
    }

    /**
     * The marker under a finger that is SCRUBBING: dragged to [y] on a rail
     * [height] tall with [slots] ticks, after going down at [pressedY] on the
     * tick of [pressedMarker].
     *
     * When every marker has a tick on screen this is simply the tick under
     * the finger. On a windowed rail the drag covers the WHOLE conversation:
     *  - where the finger went down it still points at the pressed marker, so
     *    starting a drag never jumps;
     *  - the centre of the top tick is the first message and the centre of
     *    the bottom tick is the last one;
     *  - in between the markers are spread evenly, above and below the
     *    pressed point separately.
     * So "drag to the top = start of the chat, drag to the bottom = newest
     * message" holds however long the chat is, and a slow drag passes every
     * message in order. A press on the very first or last tick still gets one
     * tick's height of travel past that end to reach the remaining messages.
     */
    fun scrubMarker(
        y: Float,
        height: Float,
        markerCount: Int,
        slots: Int,
        pressedMarker: Int,
        pressedY: Float,
    ): Int {
        if (markerCount <= 0) return -1
        if (slots <= 0 || height <= 0f) return 0
        val last = markerCount - 1
        if (markerCount <= slots) return slotAt(y, height, slots).coerceIn(0, last)
        val pitch: Double = height.toDouble() / slots.toDouble()
        // Finger position in ticks: 0.0 = centre of the top tick.
        val u: Double = y.toDouble() / pitch - 0.5
        val u0: Double = pressedY.toDouble() / pitch - 0.5
        val p: Double = pressedMarker.coerceIn(0, last).toDouble()
        val exact: Double = if (u < u0) {
            val span: Double = if (u0 > 1.0) u0 else 1.0
            p - p * ((u0 - u) / span)
        } else {
            val room: Double = (slots - 1).toDouble() - u0
            val span: Double = if (room > 1.0) room else 1.0
            p + (last.toDouble() - p) * ((u - u0) / span)
        }
        return Math.round(exact).toInt().coerceIn(0, last)
    }

    /**
     * Window start while scrubbing: slides so the tick of the pointed
     * [marker] is the one under the finger at [y] (or as near to it as the
     * ends of the conversation allow). With [scrubMarker] this leaves the
     * window untouched at the moment the drag starts.
     */
    fun scrubWindowStart(marker: Int, y: Float, height: Float, markerCount: Int, slots: Int): Int {
        val max = maxWindowStart(markerCount, slots)
        if (max == 0 || marker < 0) return 0
        return (marker - slotAt(y, height, slots)).coerceIn(0, max)
    }

    /** How many markers are hidden above a window starting at [windowStart]. */
    fun hiddenBefore(windowStart: Int): Int = windowStart.coerceAtLeast(0)

    /** How many markers are hidden below a window starting at [windowStart]. */
    fun hiddenAfter(windowStart: Int, markerCount: Int, slots: Int): Int =
        (markerCount - (windowStart.coerceAtLeast(0) + slots)).coerceAtLeast(0)

    // ── [T-chat-rail-scrub] Press, drag and preview ─────────────────────────

    const val DRAG_UNDECIDED = 0
    /** The finger is scrubbing along the rail. */
    const val DRAG_SCRUB = 1
    /** A sideways swipe (edge-back, drawer): not ours, let it through. */
    const val DRAG_NOT_OURS = 2

    /**
     * Decides what a finger that moved ([dx], [dy]) since it went down is
     * doing, given the platform touch [slop]. Sideways movement wins ties, so
     * the rail never claims a horizontal swipe.
     */
    fun dragDecision(dx: Float, dy: Float, slop: Float): Int {
        val ax = if (dx < 0f) -dx else dx
        val ay = if (dy < 0f) -dy else dy
        if (ax < slop && ay < slop) return DRAG_UNDECIDED
        return if (ay > ax) DRAG_SCRUB else DRAG_NOT_OURS
    }

    /** "12/40" for the marker at [index] (0-based) out of [count]. */
    fun positionLabel(index: Int, count: Int): String {
        if (count <= 0) return ""
        return (index.coerceIn(0, count - 1) + 1).toString() + "/" + count.toString()
    }

    /**
     * Top edge of the preview bubble, in px, in the same coordinates as
     * [railTop], [minTop] and [maxBottom].
     *
     * The bubble is centred on the tick [slot] (counted on screen, not a
     * marker index) of a rail drawn from [railTop] and [railHeight] tall with
     * [slots] ticks. It snaps from tick to tick and
     * never follows the raw finger: a [slot] outside the rail counts as the
     * first or last tick, so the bubble cannot leave the span of the ticks.
     * The only shift allowed is the one that keeps the whole bubble between
     * [minTop] and [maxBottom], the visible chat area (which may start above
     * the rail's own box, [minTop] negative, and end below it). A bubble
     * taller than that span is pinned to [minTop].
     */
    fun bubbleTopAtSlot(
        slot: Int,
        slots: Int,
        railTop: Int,
        railHeight: Int,
        bubbleHeight: Int,
        minTop: Int,
        maxBottom: Int,
    ): Int {
        val count = if (slots <= 0) 1 else slots
        val s = slot.coerceIn(0, count - 1)
        // Centre of the tick: (s + 0.5) / count of the way down the rail.
        val centre = railTop.toLong() + (railHeight.toLong() * (2L * s + 1L)) / (2L * count)
        val wanted = (centre - bubbleHeight / 2).toInt()
        val maxTop = maxBottom - bubbleHeight
        if (maxTop <= minTop) return minTop
        return wanted.coerceIn(minTop, maxTop)
    }

    /**
     * Index of the reply to show under a user message's preview: the first
     * assistant message with text after [userIndex] and before [stopIndex]
     * (the next user bubble, or [count] for the last one). -1 when the turn
     * has no reply text yet.
     */
    fun replyIndex(
        userIndex: Int,
        stopIndex: Int,
        count: Int,
        isAssistantWithText: (Int) -> Boolean,
    ): Int {
        if (userIndex < 0) return -1
        val stop = minOf(if (stopIndex < 0) count else stopIndex, count)
        var i = userIndex + 1
        while (i < stop) {
            if (isAssistantWithText(i)) return i
            i++
        }
        return -1
    }
}
