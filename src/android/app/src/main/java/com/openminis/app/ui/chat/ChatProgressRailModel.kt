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
 *
 * [T-coding-m14-rail] The rail is a short NUMBER WHEEL: at most [WHEEL_SLOTS]
 * ticks are on screen. While a finger drags along it and nears an end, the
 * strip rolls (a fractional WHEEL POSITION, in ticks) to bring in older or
 * newer messages, faster the further the finger goes. Holding is a preview
 * only: the chat jumps once, on release ([releaseTarget]).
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

    data class Marker(
        val messageId: String,
        val preview: String,
        /**
         * [audit-p1] Full prompt text for the nav filter. Filtering used to
         * search only the 140-char [preview], so a term past char 140 could
         * never match. Capped so a pasted book does not pin memory per marker.
         */
        val searchText: String = preview,
    ) {
        companion object {
            const val SEARCH_TEXT_MAX_CHARS = 20_000
        }
    }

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
     * [T-coding-m14-rail] Most ticks ever on screen: the rail is a short
     * wheel, not a strip as tall as the chat. Odd, so there is a middle tick.
     */
    const val WHEEL_SLOTS = 11

    /**
     * How many ticks to draw: none for a short chat or a rail with no room,
     * one per marker when they fit, otherwise as many as fit, and never more
     * than [WHEEL_SLOTS] (the rail is then a window onto the markers; see
     * [followWindowStart] and [wheelAdvance]).
     */
    fun slotCount(markerCount: Int, roomForSlots: Int): Int {
        if (markerCount < MIN_MARKERS) return 0
        if (roomForSlots < MIN_MARKERS) return 0
        return minOf(markerCount, minOf(roomForSlots, WHEEL_SLOTS))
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

    // ── [T-coding-m14-rail] The number wheel ────────────────────────────────

    /** Wheel speed, in ticks per second, as the finger enters an edge zone. */
    const val WHEEL_MIN_SPEED = 2f
    /** Wheel speed with the finger exactly on the first or last edge of the rail. */
    const val WHEEL_EDGE_SPEED = 10f
    /** Fastest the wheel ever rolls, however far past the rail the finger is. */
    const val WHEEL_MAX_SPEED = 120f
    /** Speed at which a wheel that stopped between two ticks clicks onto one. */
    const val WHEEL_SETTLE_SPEED = 8f
    /** Longest time step taken in one go, so a dropped frame cannot leap. */
    const val WHEEL_MAX_STEP_SECONDS = 0.05f

    /**
     * Height, in ticks, of the zone at each end of the rail in which a
     * dragging finger makes the wheel roll: two ticks, less on a very short
     * rail so that a still middle is always left.
     */
    fun edgeZoneTicks(slots: Int): Float {
        if (slots <= 0) return 0f
        return minOf(2f, slots.toFloat() / 4f)
    }

    /** Finger position in ticks: 0 = top edge of the rail, [slots] = bottom edge. */
    fun fingerTicks(y: Float, height: Float, slots: Int): Float {
        if (slots <= 0 || height <= 0f) return 0f
        return y / height * slots.toFloat()
    }

    /**
     * How fast the wheel rolls, in ticks per second, for a finger at
     * [fingerTicks]: negative towards older messages (finger near or above
     * the top), positive towards newer ones, zero in the middle of the rail
     * and whenever every marker already has a tick ([markerCount] <= [slots]).
     *
     * The speed grows with the square of how deep the finger is in the edge
     * zone: [WHEEL_MIN_SPEED] on entering it, [WHEEL_EDGE_SPEED] on the edge
     * of the rail, and on up to [WHEEL_MAX_SPEED] as the finger travels on
     * past the rail (reached a little under six ticks' height beyond the edge).
     */
    fun wheelVelocity(fingerTicks: Float, markerCount: Int, slots: Int): Float {
        if (slots <= 0 || markerCount <= slots) return 0f
        val zone: Float = edgeZoneTicks(slots)
        if (zone <= 0f) return 0f
        val bottomStart: Float = slots.toFloat() - zone
        var depth = 0f
        var direction = 0f
        if (fingerTicks < zone) {
            depth = (zone - fingerTicks) / zone
            direction = -1f
        } else if (fingerTicks > bottomStart) {
            depth = (fingerTicks - bottomStart) / zone
            direction = 1f
        }
        if (direction == 0f) return 0f
        val speed: Float = WHEEL_MIN_SPEED + (WHEEL_EDGE_SPEED - WHEEL_MIN_SPEED) * depth * depth
        return direction * minOf(speed, WHEEL_MAX_SPEED)
    }

    /**
     * The wheel position one frame later: [position] (the fractional index
     * of the marker at the top edge of the rail) advanced for [dtSeconds].
     *
     * With the finger in an edge zone the wheel rolls at [wheelVelocity].
     * Otherwise a wheel left between two ticks clicks onto the nearer one at
     * [WHEEL_SETTLE_SPEED]. The result always stays between 0 and
     * [maxWindowStart], so the wheel stops at both ends of the conversation.
     */
    fun wheelAdvance(position: Float, fingerTicks: Float, dtSeconds: Float, markerCount: Int, slots: Int): Float {
        val max: Float = maxWindowStart(markerCount, slots).toFloat()
        if (max <= 0f) return 0f
        val pos: Float = position.coerceIn(0f, max)
        val dt: Float = dtSeconds.coerceIn(0f, WHEEL_MAX_STEP_SECONDS)
        val velocity: Float = wheelVelocity(fingerTicks, markerCount, slots)
        if (velocity != 0f) return (pos + velocity * dt).coerceIn(0f, max)
        val rest: Float = Math.round(pos).toFloat().coerceIn(0f, max)
        val step: Float = WHEEL_SETTLE_SPEED * dt
        if (pos < rest) return minOf(rest, pos + step)
        if (pos > rest) return maxOf(rest, pos - step)
        return pos
    }

    /**
     * The tick row under the finger, with a finger above or below the rail
     * counted as on the first or last row. This is where the preview bubble
     * sits: a row of the rail, never the raw finger position.
     */
    fun wheelSlot(fingerTicks: Float, slots: Int): Int {
        if (slots <= 0) return 0
        if (!(fingerTicks > 0f)) return 0
        return fingerTicks.toInt().coerceIn(0, slots - 1)
    }

    /**
     * The marker selected by a finger at [fingerTicks] on a wheel at
     * [position]: the one whose tick is under the finger, the finger being
     * clamped onto the rail first. -1 when there are no markers.
     *
     * With the wheel at rest (a whole [position]) that is exactly the tick
     * drawn on row [wheelSlot].
     */
    fun wheelMarker(position: Float, fingerTicks: Float, markerCount: Int, slots: Int): Int {
        if (markerCount <= 0) return -1
        if (slots <= 0) return 0
        val max: Float = maxWindowStart(markerCount, slots).toFloat()
        val pos: Float = if (position > 0f) minOf(position, max) else 0f
        var finger: Float = if (fingerTicks > 0f) fingerTicks else 0f
        val lastRow: Float = slots.toFloat() - 0.001f
        if (finger > lastRow) finger = lastRow
        val index: Int = Math.floor((pos + finger).toDouble()).toInt()
        return index.coerceIn(0, markerCount - 1)
    }

    /** The whole window start nearest to a wheel [position] (negative: not placed, -1). */
    fun wheelWindowStart(position: Float, markerCount: Int, slots: Int): Int {
        if (position < 0f) return -1
        return Math.round(position).coerceIn(0, maxWindowStart(markerCount, slots))
    }

    /**
     * How strongly the ticks at one end of the wheel are faded: 0 when no
     * marker is hidden beyond that end, 1 once a whole one is. [hidden] is
     * the (fractional) number of markers beyond the end.
     */
    fun wheelFadeStrength(hidden: Float): Float = hidden.coerceIn(0f, 1f)

    /**
     * Size and opacity factor (0.35..1) of a tick whose centre is
     * [distance] ticks in from an end of the wheel that is faded with
     * [strength]: smallest at the very end, full size two ticks in.
     */
    fun wheelTickScale(distance: Float, strength: Float): Float {
        val d: Float = (distance / 2f).coerceIn(0f, 1f)
        val faded: Float = 0.35f + 0.65f * d
        return 1f - strength.coerceIn(0f, 1f) * (1f - faded)
    }

    /**
     * Whether a finger at [x] on a rail [width] wide has left it sideways by
     * more than [cancelDistance]: letting go there cancels the jump. Coming
     * back onto the rail re-arms it.
     */
    fun offRail(x: Float, width: Float, cancelDistance: Float): Boolean =
        x < -cancelDistance || x > width + cancelDistance

    /**
     * The marker to jump to when a gesture ends, or -1 for no jump.
     *
     * The chat moves exactly once, on release, to the [selected] marker; and
     * only when the finger really [lifted] (not when the gesture was taken
     * away or turned into a sideways swipe) while still on the rail (not
     * [offRail]).
     */
    fun releaseTarget(lifted: Boolean, offRail: Boolean, selected: Int, markerCount: Int): Int {
        if (!lifted || offRail) return -1
        if (selected < 0 || selected >= markerCount) return -1
        return selected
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
