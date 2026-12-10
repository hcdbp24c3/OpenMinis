package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-chat-progress-rail] Messages -> ticks, viewport -> highlighted tick. */
class ChatProgressRailModelTest {

    private val m = ChatProgressRailModel

    @Test
    fun previewCollapsesWhitespaceAndCaps() {
        assertEquals("hello world", m.preview("  hello \n\n  world  "))
        val long = "word ".repeat(100)
        val p: String = m.preview(long)
        assertTrue(p.endsWith("…"))
        assertTrue(p.length <= m.PREVIEW_MAX_CHARS + 1)
        assertEquals("", m.preview("   \n "))
    }

    @Test
    fun previewOfAHugeMessageStaysCheapAndShort() {
        val huge = "a".repeat(400_000)
        val p: String = m.preview(huge)
        assertEquals(m.PREVIEW_MAX_CHARS + 1, p.length)
    }

    @Test
    fun theRailShowsFromTwoUserMessages() {
        assertEquals(2, m.MIN_MARKERS)
        assertEquals(0, m.slotCount(0, 20))
        assertEquals(0, m.slotCount(1, 20))
        assertEquals(2, m.slotCount(2, 20))
        assertEquals(3, m.slotCount(3, 20))
    }

    @Test
    fun aRailWithNoRoomIsHidden() {
        assertEquals(0, m.slotCount(10, 1))
        assertEquals(0, m.slotCount(10, 0))
        assertEquals(2, m.slotCount(10, 2))
    }

    @Test
    fun theRailIsAShortWheelOfAtMostElevenTicks() {
        // [T-coding-m14-rail] One tick per message while they fit in the
        // wheel; never more ticks than the wheel has, however tall the chat.
        assertEquals(11, m.WHEEL_SLOTS)
        assertEquals(7, m.slotCount(7, 1000))
        assertEquals(11, m.slotCount(11, 1000))
        assertEquals(11, m.slotCount(500, 1000))
        assertEquals(11, m.slotCount(5000, 40))
        // A box with less room than the wheel shows as many ticks as fit.
        assertEquals(9, m.slotCount(50, 9))
        // The number of MESSAGES is still not capped: the old cap is gone.
        val model: String = ProductionSources.read("ui/chat/ChatProgressRailModel.kt")
        assertTrue(!model.contains("MAX_SLOTS"))
        val rail: String = ProductionSources.read("ui/chat/ChatProgressRailUi.kt")
        assertTrue(!rail.contains("MAX_SLOTS"))
    }

    @Test
    fun activeMarkerIsTheNewestUserMessageAtOrAboveTheAnchorRow() {
        val pos = intArrayOf(0, 12, 40, 41, 90)
        assertEquals(0, m.activeMarker(pos, 0))
        assertEquals(0, m.activeMarker(pos, 11))
        assertEquals(1, m.activeMarker(pos, 12))
        assertEquals(3, m.activeMarker(pos, 89))
        assertEquals(4, m.activeMarker(pos, 500))
    }

    @Test
    fun aRowIsReachedOnceItsTopIsInTheTopThirdOfTheViewport() {
        // Viewport 900px tall: the line is 600px up from the bottom.
        assertTrue(m.rowReached(580, 20, 900, false))
        assertTrue(m.rowReached(700, 80, 900, false))
        // A tall row that starts below the line but reaches above it.
        assertTrue(m.rowReached(100, 2000, 900, false))
        // Entirely in the lower two thirds: not reached yet.
        assertTrue(!m.rowReached(0, 300, 900, false))
        assertTrue(!m.rowReached(500, 99, 900, false))
    }

    @Test
    fun atTheNewestEndEveryVisibleRowIsReached() {
        // The reported case: scrolled to the very bottom, the last question
        // is on screen, yet the tail of the previous answer peeks in above
        // it. The newest row decides, so the LAST tick is highlighted.
        assertTrue(m.rowReached(0, 40, 900, true))
        assertTrue(m.rowReached(-300, 500, 900, true))
        val pos = intArrayOf(3, 30, 61)
        val newestVisibleRow = 75
        assertEquals(2, m.activeMarker(pos, newestVisibleRow))
        // What the old top-row rule saw (row 58, the previous answer's tail).
        assertEquals(1, m.activeMarker(pos, 58))
    }

    // ── [T-coding-m13-rail] Windowing ───────────────────────────────────────

    @Test
    fun aRailThatFitsEveryMarkerNeverWindows() {
        assertEquals(0, m.maxWindowStart(9, 9))
        assertEquals(0, m.maxWindowStart(3, 9))
        assertEquals(0, m.restingWindowStart(8, 9, 9))
        assertEquals(0, m.followWindowStart(-1, 8, 9, 9))
        assertEquals(0, m.followWindowStart(5, 2, 9, 9))
        for (i in 0 until 9) {
            assertEquals(i, m.markerOfTick(i, 0, 9, 9))
            assertEquals(i, m.tickOfMarker(i, 0, 9))
        }
        assertEquals(0, m.hiddenBefore(0))
        assertEquals(0, m.hiddenAfter(0, 9, 9))
    }

    @Test
    fun everyMarkerOfALongChatHasItsOwnTickInSomeWindow() {
        val count = 437
        val slots = 30
        assertEquals(407, m.maxWindowStart(count, slots))
        var previous = 0
        for (marker in 0 until count) {
            val start: Int = m.restingWindowStart(marker, count, slots)
            assertTrue(start >= previous)
            assertTrue(start <= m.maxWindowStart(count, slots))
            val tick: Int = m.tickOfMarker(marker, start, slots)
            assertTrue(tick in 0 until slots)
            assertEquals(marker, m.markerOfTick(tick, start, count, slots))
            previous = start
        }
        assertEquals(0, m.restingWindowStart(0, count, slots))
        assertEquals(407, m.restingWindowStart(count - 1, count, slots))
        assertEquals(0, m.tickOfMarker(0, 0, slots))
        assertEquals(slots - 1, m.tickOfMarker(count - 1, 407, slots))
    }

    @Test
    fun theWindowOnlySlidesWhenTheHighlightedTickNearsAnEnd() {
        val count = 200
        val slots = 20
        // Well inside the window: the ticks stay still.
        assertEquals(100, m.followWindowStart(100, 110, count, slots))
        assertEquals(100, m.followWindowStart(100, 102, count, slots))
        assertEquals(100, m.followWindowStart(100, 117, count, slots))
        // Within two ticks of an end: slide just enough.
        assertEquals(99, m.followWindowStart(100, 101, count, slots))
        assertEquals(101, m.followWindowStart(100, 118, count, slots))
        // Far away (a jump): the focus lands a margin in from the nearer end.
        assertEquals(48, m.followWindowStart(100, 50, count, slots))
        assertEquals(133, m.followWindowStart(100, 150, count, slots))
        // The ends of the conversation.
        assertEquals(0, m.followWindowStart(100, 0, count, slots))
        assertEquals(180, m.followWindowStart(100, 199, count, slots))
    }

    @Test
    fun theWindowAlwaysContainsTheHighlightedMarker() {
        val count = 263
        val slots = 17
        var start = -1
        var focus = 0
        var step = 0
        while (step < 2000) {
            // A deterministic walk with small steps and the odd big jump.
            focus = (focus + (if (step % 37 == 0) 91 else if (step % 2 == 0) 3 else -2) + count) % count
            start = m.followWindowStart(start, focus, count, slots)
            assertTrue(start in 0..m.maxWindowStart(count, slots))
            assertTrue(m.tickOfMarker(focus, start, slots) in 0 until slots)
            step++
        }
    }

    @Test
    fun anUnplacedOrStaleWindowIsHandled() {
        // Never placed and nothing highlighted: show the newest messages.
        assertEquals(180, m.followWindowStart(-1, -1, 200, 20))
        // Nothing highlighted: stay put (clamped if the chat got shorter).
        assertEquals(60, m.followWindowStart(60, -1, 200, 20))
        assertEquals(30, m.followWindowStart(170, -1, 50, 20))
        // A marker outside the window has no tick; out-of-range ticks clamp.
        assertEquals(-1, m.tickOfMarker(5, 10, 20))
        assertEquals(-1, m.tickOfMarker(30, 10, 20))
        assertEquals(-1, m.tickOfMarker(-1, 0, 20))
        assertEquals(29, m.markerOfTick(99, 10, 200, 20))
        assertEquals(10, m.markerOfTick(-4, 10, 200, 20))
        assertEquals(-1, m.markerOfTick(0, 0, 0, 0))
        assertEquals(10, m.hiddenBefore(10))
        assertEquals(170, m.hiddenAfter(10, 200, 20))
        assertEquals(0, m.hiddenAfter(180, 200, 20))
    }

    // ── [T-coding-m14-rail] The number wheel ────────────────────────────────

    private val eps = 0.0005f

    @Test
    fun theWheelOnlyRollsWithTheFingerInAnEdgeZone() {
        assertEquals(2f, m.edgeZoneTicks(11), eps)
        assertEquals(1f, m.edgeZoneTicks(4), eps)
        assertEquals(0f, m.edgeZoneTicks(0), eps)
        // 100 messages on 11 ticks: the middle seven ticks are still.
        assertEquals(0f, m.wheelVelocity(5.5f, 100, 11), eps)
        assertEquals(0f, m.wheelVelocity(2f, 100, 11), eps)
        assertEquals(0f, m.wheelVelocity(9f, 100, 11), eps)
        // Half way into a zone, and on the edge of the rail.
        assertEquals(-4f, m.wheelVelocity(1f, 100, 11), eps)
        assertEquals(4f, m.wheelVelocity(10f, 100, 11), eps)
        assertEquals(-10f, m.wheelVelocity(0f, 100, 11), eps)
        assertEquals(10f, m.wheelVelocity(11f, 100, 11), eps)
        // Past the rail it keeps speeding up, to a ceiling.
        assertEquals(-34f, m.wheelVelocity(-2f, 100, 11), eps)
        assertEquals(34f, m.wheelVelocity(13f, 100, 11), eps)
        assertEquals(-120f, m.wheelVelocity(-100f, 100, 11), eps)
        assertEquals(120f, m.wheelVelocity(200f, 100, 11), eps)
        // Every message already has a tick: nothing to roll.
        assertEquals(0f, m.wheelVelocity(0f, 11, 11), eps)
        assertEquals(0f, m.wheelVelocity(-50f, 5, 5), eps)
        assertEquals(0f, m.wheelVelocity(0f, 100, 0), eps)
    }

    @Test
    fun theWheelSpeedsUpTheFurtherTheFingerGoes() {
        var previous = 0f
        var step = 0
        while (step <= 120) {
            // From the inner end of the top zone to far above the rail.
            val ticks: Float = 2f - step.toFloat() * 0.1f
            val speed: Float = -m.wheelVelocity(ticks, 300, 11)
            assertTrue(speed >= previous)
            assertTrue(speed <= m.WHEEL_MAX_SPEED)
            // Mirrored at the bottom.
            assertEquals(speed, m.wheelVelocity(11f - ticks, 300, 11), 0.01f)
            previous = speed
            step++
        }
        assertEquals(m.WHEEL_MAX_SPEED, previous, eps)
    }

    @Test
    fun theWheelAdvancesByFramesAndStopsAtBothEndsOfTheChat() {
        // 100 messages, 11 ticks: positions 0..89.
        assertEquals(39.84f, m.wheelAdvance(40f, 0f, 0.016f, 100, 11), eps)
        assertEquals(40.16f, m.wheelAdvance(40f, 11f, 0.016f, 100, 11), eps)
        // A long frame is cut to 50 ms; a negative one is no time at all.
        assertEquals(39.5f, m.wheelAdvance(40f, 0f, 1f, 100, 11), eps)
        assertEquals(40f, m.wheelAdvance(40f, 0f, -1f, 100, 11), eps)
        // Never past the first or the last message.
        assertEquals(0f, m.wheelAdvance(0.1f, -100f, 0.05f, 100, 11), eps)
        assertEquals(89f, m.wheelAdvance(88.9f, 200f, 0.05f, 100, 11), eps)
        assertEquals(89f, m.wheelAdvance(500f, 5.5f, 0.016f, 100, 11), eps)
        assertEquals(0f, m.wheelAdvance(-3f, 5.5f, 0.016f, 100, 11), eps)
        // A chat that fits has no wheel.
        assertEquals(0f, m.wheelAdvance(3f, 0f, 0.05f, 9, 11), eps)
    }

    @Test
    fun aWheelLeftBetweenTwoTicksClicksOntoTheNearerOne() {
        // Finger in the still middle: 8 ticks per second towards a tick.
        assertEquals(40.172f, m.wheelAdvance(40.3f, 5.5f, 0.016f, 100, 11), eps)
        assertEquals(40f, m.wheelAdvance(40.3f, 5.5f, 0.05f, 100, 11), eps)
        assertEquals(41f, m.wheelAdvance(40.7f, 5.5f, 0.05f, 100, 11), eps)
        assertEquals(40f, m.wheelAdvance(40f, 5.5f, 0.05f, 100, 11), eps)
        var pos = 17.49f
        var frames = 0
        while (frames < 30) {
            pos = m.wheelAdvance(pos, 5.5f, 0.016f, 100, 11)
            frames++
        }
        assertEquals(17f, pos, eps)
    }

    @Test
    fun theSelectedMessageIsTheTickUnderTheClampedFinger() {
        // Wheel at rest on message 40 (ticks 40..50 on screen).
        assertEquals(40, m.wheelMarker(40f, 0.5f, 100, 11))
        assertEquals(43, m.wheelMarker(40f, 3.2f, 100, 11))
        assertEquals(50, m.wheelMarker(40f, 10.99f, 100, 11))
        // A finger past either end counts as on the first or last tick.
        assertEquals(40, m.wheelMarker(40f, -3f, 100, 11))
        assertEquals(50, m.wheelMarker(40f, 50f, 100, 11))
        // While rolling the position is fractional.
        assertEquals(41, m.wheelMarker(40.6f, 0.5f, 100, 11))
        assertEquals(40, m.wheelMarker(40.4f, 0.5f, 100, 11))
        // A chat that fits: simply the tick under the finger.
        assertEquals(2, m.wheelMarker(0f, 2.5f, 5, 5))
        assertEquals(2, m.wheelMarker(7f, 2.5f, 5, 5))
        assertEquals(4, m.wheelMarker(0f, 99f, 5, 5))
        // Degenerate input never throws.
        assertEquals(-1, m.wheelMarker(0f, 1f, 0, 0))
        assertEquals(0, m.wheelMarker(0f, 1f, 9, 0))
        assertEquals(99, m.wheelMarker(4000f, 50f, 100, 11))
        // The bubble's row.
        assertEquals(0, m.wheelSlot(-3f, 11))
        assertEquals(0, m.wheelSlot(0.5f, 11))
        assertEquals(3, m.wheelSlot(3.2f, 11))
        assertEquals(10, m.wheelSlot(11f, 11))
        assertEquals(10, m.wheelSlot(50f, 11))
        assertEquals(0, m.wheelSlot(Float.NaN, 11))
        assertEquals(0, m.wheelSlot(3f, 0))
        assertEquals(5f, m.fingerTicks(70f, 154f, 11), eps)
        assertEquals(0f, m.fingerTicks(70f, 0f, 11), eps)
    }

    @Test
    fun onAWheelAtRestTheSelectedTickIsOnTheBubbleRow() {
        val count = 437
        val slots = 11
        var start = 0
        while (start <= m.maxWindowStart(count, slots)) {
            var y = -40f
            while (y < 200f) {
                val ticks: Float = m.fingerTicks(y, 154f, slots)
                val marker: Int = m.wheelMarker(start.toFloat(), ticks, count, slots)
                assertEquals(m.wheelSlot(ticks, slots), m.tickOfMarker(marker, start, slots))
                y += 3f
            }
            start += 71
        }
    }

    @Test
    fun holdingPastTheTopOrBottomReachesBothEndsOfALongChat() {
        val count = 437
        val slots = 11
        val dt = 1f / 60f
        // Finger held well above the rail, wheel starting in the middle.
        var pos = 200f
        var frames = 0
        while (pos > 0f && frames < 1000) {
            pos = m.wheelAdvance(pos, -6f, dt, count, slots)
            frames++
        }
        assertEquals(0f, pos, eps)
        // 200 ticks at the top speed of 120 per second: under two seconds.
        assertTrue(frames <= 120)
        assertEquals(0, m.wheelMarker(pos, -6f, count, slots))
        // And well below it.
        frames = 0
        while (pos < 426f && frames < 1000) {
            pos = m.wheelAdvance(pos, 17f, dt, count, slots)
            frames++
        }
        assertEquals(426f, pos, eps)
        assertTrue(frames <= 240)
        assertEquals(436, m.wheelMarker(pos, 17f, count, slots))
    }

    @Test
    fun aSlowRollPassesEveryMessageInOrder() {
        val count = 437
        val slots = 11
        val dt = 1f / 60f
        // Finger resting on the top tick: the wheel creeps towards older
        // messages and the selection steps one message at a time.
        var pos = 50f
        var previous: Int = m.wheelMarker(pos, 0.5f, count, slots)
        assertEquals(50, previous)
        var frames = 0
        while (frames < 3000) {
            pos = m.wheelAdvance(pos, 0.5f, dt, count, slots)
            val marker: Int = m.wheelMarker(pos, 0.5f, count, slots)
            assertTrue(marker == previous || marker == previous - 1)
            previous = marker
            frames++
        }
        assertEquals(0f, pos, eps)
        assertEquals(0, previous)
    }

    @Test
    fun theWheelClicksOntoAWholeWindowWhenTheFingerLifts() {
        assertEquals(-1, m.wheelWindowStart(-1f, 100, 11))
        assertEquals(40, m.wheelWindowStart(40.4f, 100, 11))
        assertEquals(41, m.wheelWindowStart(40.6f, 100, 11))
        assertEquals(89, m.wheelWindowStart(500f, 100, 11))
        assertEquals(0, m.wheelWindowStart(3f, 9, 11))
    }

    @Test
    fun ticksShrinkAndFadeTowardsAnEndWithMoreMessagesBeyondIt() {
        assertEquals(0f, m.wheelFadeStrength(0f), eps)
        assertEquals(0.5f, m.wheelFadeStrength(0.5f), eps)
        assertEquals(1f, m.wheelFadeStrength(7f), eps)
        assertEquals(0f, m.wheelFadeStrength(-1f), eps)
        // Nothing beyond the end: full size right up to it.
        assertEquals(1f, m.wheelTickScale(0.5f, 0f), eps)
        // More beyond it: smallest at the end, full size two ticks in.
        assertEquals(0.35f, m.wheelTickScale(0f, 1f), eps)
        assertEquals(0.675f, m.wheelTickScale(1f, 1f), eps)
        assertEquals(1f, m.wheelTickScale(2f, 1f), eps)
        assertEquals(1f, m.wheelTickScale(5f, 1f), eps)
        assertEquals(0.35f, m.wheelTickScale(-1f, 1f), eps)
        assertEquals(0.675f, m.wheelTickScale(0f, 0.5f), eps)
    }

    @Test
    fun theChatJumpsOnlyOnAReleaseOnTheRail() {
        // Finger lifted on the rail: jump to the selected message.
        assertEquals(5, m.releaseTarget(true, false, 5, 10))
        assertEquals(0, m.releaseTarget(true, false, 0, 10))
        // Gesture taken away or turned into a sideways swipe: no jump.
        assertEquals(-1, m.releaseTarget(false, false, 5, 10))
        // Let go after dragging off the rail: no jump.
        assertEquals(-1, m.releaseTarget(true, true, 5, 10))
        // Nothing selected, or a selection the list no longer has.
        assertEquals(-1, m.releaseTarget(true, false, -1, 10))
        assertEquals(-1, m.releaseTarget(true, false, 10, 10))
        // Off the rail = further to the side than the cancel distance.
        assertTrue(!m.offRail(12f, 24f, 56f))
        assertTrue(!m.offRail(-56f, 24f, 56f))
        assertTrue(m.offRail(-57f, 24f, 56f))
        assertTrue(!m.offRail(80f, 24f, 56f))
        assertTrue(m.offRail(81f, 24f, 56f))
    }

    @Test
    fun bubbleStaysOnATickRowWhateverTheFingerDoes() {
        // Rail of 10 ticks, 1000px tall, starting 200px down; bubble 100px.
        // The UI passes the row under the clamped finger as the tick.
        val slots = 10
        var y = -500f
        while (y < 1500f) {
            val row: Int = m.wheelSlot(m.fingerTicks(y, 1000f, slots), slots)
            val top: Int = m.bubbleTopAtSlot(row, slots, 200, 1000, 100, -500, 3000)
            // Tick centres are 250, 350 … 1150: the bubble is centred on one.
            assertTrue(top >= 200)
            assertTrue(top <= 1100)
            assertEquals(0, (top - 200) % 100)
            y += 13f
        }
        // A tick index outside the rail is treated as the nearest end.
        assertEquals(200, m.bubbleTopAtSlot(-3, 10, 200, 1000, 100, -500, 3000))
        assertEquals(1100, m.bubbleTopAtSlot(42, 10, 200, 1000, 100, -500, 3000))
    }

    @Test
    fun activeMarkerHandlesEdgesAndUnknownRows() {
        assertEquals(-1, m.activeMarker(IntArray(0), 5))
        // Viewport above the first user message: first marker.
        assertEquals(0, m.activeMarker(intArrayOf(4, 9), 1))
        // A marker whose row has not been published yet is never active.
        assertEquals(1, m.activeMarker(intArrayOf(0, 6, m.UNKNOWN_POS), 1000))
    }

    @Test
    fun touchMapsToASlotAndClampsAtTheEnds() {
        assertEquals(0, m.slotAt(-5f, 100f, 10))
        assertEquals(0, m.slotAt(9.9f, 100f, 10))
        assertEquals(5, m.slotAt(50f, 100f, 10))
        assertEquals(9, m.slotAt(100f, 100f, 10))
        assertEquals(9, m.slotAt(900f, 100f, 10))
    }

    @Test
    fun theRailNeverObservesScrollFromChatScreenItself() {
        // The highlighted tick must be derived inside the rail, so scrolling
        // redraws one small canvas instead of recomposing the chat screen.
        val rail: String = ProductionSources.read("ui/chat/ChatProgressRailUi.kt")
        assertTrue(rail.contains("derivedStateOf"))
        val screen: String = ProductionSources.read("ui/chat/ChatScreen.kt")
        val call: Int = screen.indexOf("ChatProgressRail(")
        assertTrue("rail is not mounted", call >= 0)
        val args: String = screen.substring(call, minOf(screen.length, call + 900))
        assertTrue(args.contains("markers = { railMarkers.value }"))
        assertTrue(args.contains("rowIndexByKey = { flatRowIndexByKey.value }"))
    }

    @Test
    fun theRailCountsEveryUserMessageNotOnlyTheLoadedTail() {
        // ChatScreen renders a tail window of a long session; the rail must
        // still get every user message and be able to jump above the window.
        val screen: String = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("railMarkerCache.markers(if (hasOlderMessages) viewModel.messages.value else loaded)"))
        assertTrue(screen.contains("viewModel.showOlderMessagesThrough(id)"))
        val vm: String = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("fun showOlderMessagesThrough(messageId: String): Boolean"))
    }

    // ── [T-chat-rail-scrub] ─────────────────────────────────────────────────

    @Test
    fun dragIsUndecidedInsideTheSlopThenVerticalScrubsAndSidewaysIsLeftAlone() {
        assertEquals(m.DRAG_UNDECIDED, m.dragDecision(0f, 0f, 8f))
        assertEquals(m.DRAG_UNDECIDED, m.dragDecision(7f, -7f, 8f))
        assertEquals(m.DRAG_SCRUB, m.dragDecision(2f, 9f, 8f))
        assertEquals(m.DRAG_SCRUB, m.dragDecision(-3f, -20f, 8f))
        assertEquals(m.DRAG_NOT_OURS, m.dragDecision(-9f, 2f, 8f))
        assertEquals(m.DRAG_NOT_OURS, m.dragDecision(30f, 12f, 8f))
        // A diagonal tie is never claimed.
        assertEquals(m.DRAG_NOT_OURS, m.dragDecision(10f, 10f, 8f))
    }

    @Test
    fun positionLabelIsOneBased() {
        assertEquals("1/40", m.positionLabel(0, 40))
        assertEquals("12/40", m.positionLabel(11, 40))
        assertEquals("40/40", m.positionLabel(39, 40))
        assertEquals("40/40", m.positionLabel(400, 40))
        assertEquals("", m.positionLabel(0, 0))
    }

    @Test
    fun bubbleIsCentredOnTheTickOfThePointedMessage() {
        // Rail of 10 ticks, 1000px tall, starting 200px down; bubble 100px.
        // Tick 0 centre = 250, tick 4 centre = 650, tick 9 centre = 1150.
        assertEquals(200, m.bubbleTopAtSlot(0, 10, 200, 1000, 100, -500, 3000))
        assertEquals(600, m.bubbleTopAtSlot(4, 10, 200, 1000, 100, -500, 3000))
        assertEquals(1100, m.bubbleTopAtSlot(9, 10, 200, 1000, 100, -500, 3000))
        // Not measured yet: the top edge is on the tick's centre.
        assertEquals(650, m.bubbleTopAtSlot(4, 10, 200, 1000, 0, -500, 3000))
    }

    @Test
    fun bubbleOnAShortRailSitsBesideItsTickNotAtTheBoxTop() {
        // 3 ticks, 120px of rail centred in a 1000px box (rail top 440).
        // Tick centres: 460, 500, 540. The bubble (200px) is taller than the
        // rail and sticks out of it at both ends, still centred on its tick.
        assertEquals(360, m.bubbleTopAtSlot(0, 3, 440, 120, 200, -250, 1500))
        assertEquals(400, m.bubbleTopAtSlot(1, 3, 440, 120, 200, -250, 1500))
        assertEquals(440, m.bubbleTopAtSlot(2, 3, 440, 120, 200, -250, 1500))
    }

    @Test
    fun bubbleIsOnlyNudgedToStayInsideTheChatArea() {
        // First tick near the top of the chat area: pushed down to the bound.
        assertEquals(0, m.bubbleTopAtSlot(0, 10, 0, 1000, 300, 0, 1000))
        // Last tick near the bottom: pushed up to the bound.
        assertEquals(700, m.bubbleTopAtSlot(9, 10, 0, 1000, 300, 0, 1000))
        // Bounds reaching above the rail's box (negative top) are honoured.
        assertEquals(-100, m.bubbleTopAtSlot(0, 10, 0, 1000, 300, -250, 1500))
        // A bubble taller than the chat area is pinned to its top.
        assertEquals(-250, m.bubbleTopAtSlot(4, 10, 0, 1000, 2000, -250, 1500))
        // Empty or inverted bounds, or no ticks, never throw.
        assertEquals(40, m.bubbleTopAtSlot(4, 10, 0, 1000, 100, 40, 40))
        assertEquals(40, m.bubbleTopAtSlot(4, 10, 0, 1000, 100, 40, 0))
        assertEquals(450, m.bubbleTopAtSlot(0, 0, 0, 1000, 100, -250, 1500))
    }

    @Test
    fun replyIsTheFirstAssistantTextBeforeTheNextUserMessage() {
        // 0 user, 1 tool-ish, 2 assistant(empty), 3 assistant, 4 user, 5 assistant
        val isReply = booleanArrayOf(false, false, false, true, false, true)
        assertEquals(3, m.replyIndex(0, 4, 6) { i -> isReply[i] })
        assertEquals(5, m.replyIndex(4, -1, 6) { i -> isReply[i] })
        // The reply of a LATER turn is never borrowed.
        assertEquals(-1, m.replyIndex(0, 3, 6) { i -> isReply[i] })
        // Last message, unknown message, stop past the end.
        assertEquals(-1, m.replyIndex(5, -1, 6) { i -> isReply[i] })
        assertEquals(-1, m.replyIndex(-1, -1, 6) { i -> isReply[i] })
        assertEquals(3, m.replyIndex(0, 99, 6) { i -> isReply[i] })
    }

    @Test
    fun firstLineSkipsLeadingBlankLinesAndStopsAtTheLineBreak() {
        assertEquals("Sure, here it is.", m.firstLine("\n\n  Sure,  here it is.\nSecond line", 60))
        assertEquals("", m.firstLine("  \n ", 60))
        assertEquals("", m.firstLine("", 60))
        val long: String = m.firstLine("x".repeat(500), 60)
        assertEquals(61, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun theRailScrubsWithoutRecomposingAndNeverClaimsSidewaysSwipes() {
        val rail: String = ProductionSources.read("ui/chat/ChatProgressRailUi.kt")
        // The bubble is placed in the layout phase, beside a tick, and never
        // from the raw finger position.
        assertTrue(rail.contains(".offset {"))
        assertTrue(rail.contains("bubbleTopAtSlot("))
        assertTrue(!rail.contains("fingerY"))
        // Jumps are conflated, so a fast drag cannot queue up scrolls.
        assertTrue(rail.contains("Channel.CONFLATED"))
        // A sideways drag leaves the gesture before anything is consumed.
        val notOurs: Int = rail.indexOf("DRAG_NOT_OURS) break")
        val consume: Int = rail.indexOf("current.consume()", notOurs)
        assertTrue(notOurs >= 0)
        assertTrue(consume > notOurs)
        // The bubble is not a Surface (a Surface swallows touches under it).
        assertTrue(!rail.contains("Surface("))
        // [T-coding-m14-rail] The bubble sits on a tick row (the row of the
        // selected message), read in the layout phase.
        val bubble: Int = rail.indexOf("bubbleTopAtSlot(")
        val row: Int = rail.indexOf("shownSlot.intValue,", bubble)
        assertTrue(row > bubble)
        assertTrue(row - bubble < 120)
        assertTrue(rail.contains("wheelMarker("))
        assertTrue(rail.contains("wheelSlot("))
    }

    private fun occurrences(text: String, needle: String): Int {
        var count = 0
        var from: Int = text.indexOf(needle)
        while (from >= 0) {
            count++
            from = text.indexOf(needle, from + needle.length)
        }
        return count
    }

    @Test
    fun holdingTheRailIsAPreviewAndTheChatJumpsOnceOnRelease() {
        // [T-coding-m14-rail] The gesture asks the chat to scroll in exactly
        // one place: after the press/drag loop has ended, with the target
        // the model allows (none for a cancelled or off-rail release).
        val rail: String = ProductionSources.read("ui/chat/ChatProgressRailUi.kt")
        assertEquals(1, occurrences(rail, "jumps.trySend("))
        val loopEnd: Int = rail.indexOf("} finally {")
        val decide: Int = rail.indexOf("ChatProgressRailModel.releaseTarget(")
        val send: Int = rail.indexOf("jumps.trySend(target)")
        assertTrue(loopEnd >= 0)
        assertTrue(decide > loopEnd)
        assertTrue(send > decide)
        // The list is only ever scrolled through that channel.
        assertEquals(1, occurrences(rail, "jump.value("))
        assertTrue(!rail.contains("scrollToItem"))
        assertTrue(!rail.contains("animateScrollToItem"))
        // A long still press is no longer special: no long-press timing.
        assertTrue(!rail.contains("longPressTimeoutMillis"))
    }

    @Test
    fun theWheelIsFrameDrivenAndOnlyRunsDuringADrag() {
        val rail: String = ProductionSources.read("ui/chat/ChatProgressRailUi.kt")
        assertTrue(rail.contains("withFrameNanos"))
        assertTrue(rail.contains("ChatProgressRailModel.wheelAdvance("))
        assertTrue(rail.contains("snapshotFlow { wheeling.value }.collectLatest"))
        assertTrue(!rail.contains("delay("))
        // The frame loop is switched off on every way out of the gesture.
        val cleanup: Int = rail.indexOf("} finally {")
        val stopped: Int = rail.indexOf("wheeling.value = false", cleanup)
        assertTrue(cleanup >= 0)
        assertTrue(stopped > cleanup)
    }

    @Test
    fun theBubbleGoesTheMomentTheFingerLifts() {
        val rail: String = ProductionSources.read("ui/chat/ChatProgressRailUi.kt")
        // No linger timer after release.
        assertTrue(!rail.contains("PREVIEW_MS"))
        assertTrue(!rail.contains("delay("))
        // Every way out of the gesture clears the bubble.
        val cleanup: Int = rail.indexOf("} finally {")
        assertTrue(cleanup >= 0)
        val cleared: Int = rail.indexOf("shown.intValue = -1", cleanup)
        assertTrue(cleared > cleanup)
        assertEquals(cleared, rail.lastIndexOf("shown.intValue = -1"))
    }
}
