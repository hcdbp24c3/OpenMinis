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
    fun ticksAreLimitedOnlyByTheRoomOnScreen() {
        // One tick per message while they fit, however many there are.
        assertEquals(7, m.slotCount(7, 1000))
        assertEquals(500, m.slotCount(500, 1000))
        // Past that the rail is a window of as many ticks as fit.
        assertEquals(12, m.slotCount(50, 12))
        assertEquals(40, m.slotCount(5000, 40))
        // No hard cap is left in the model or the rail.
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

    @Test
    fun scrubbingARailThatFitsPointsAtTheTickUnderTheFinger() {
        // 10 markers on 10 ticks, rail 100px tall: 10px per marker.
        assertEquals(0, m.scrubMarker(0f, 100f, 10, 10, 4, 45f))
        assertEquals(1, m.scrubMarker(10f, 100f, 10, 10, 4, 45f))
        assertEquals(5, m.scrubMarker(55f, 100f, 10, 10, 4, 45f))
        assertEquals(9, m.scrubMarker(99f, 100f, 10, 10, 4, 45f))
        // Past either end: the first or the last message.
        assertEquals(0, m.scrubMarker(-400f, 100f, 10, 10, 4, 45f))
        assertEquals(9, m.scrubMarker(5000f, 100f, 10, 10, 4, 45f))
        // Fewer markers than ticks never happens, but must not overrun.
        assertEquals(2, m.scrubMarker(99f, 100f, 3, 10, 1, 45f))
    }

    @Test
    fun scrubbingOnEmptyOrDegenerateRails() {
        assertEquals(-1, m.scrubMarker(10f, 100f, 0, 0, 0, 10f))
        assertEquals(-1, m.scrubMarker(10f, 100f, 0, 5, 0, 10f))
        assertEquals(0, m.scrubMarker(10f, 0f, 400, 20, 7, 10f))
        assertEquals(0, m.scrubMarker(10f, 100f, 400, 0, 7, 10f))
        assertEquals(0, m.scrubWindowStart(-1, 10f, 100f, 400, 20))
        assertEquals(0, m.scrubWindowStart(5, 10f, 100f, 9, 9))
    }

    @Test
    fun aScrubStartsOnThePressedMessageAndCoversTheWholeChat() {
        val count = 437
        val slots = 30
        val height = 3000f // 100px per tick
        // Pressed the tick of message 220, drawn at tick 12 (centre 1250px).
        val pressed = 220
        val pressedY = 1250f
        // No jump at the moment the drag starts, and the window stays put.
        assertEquals(220, m.scrubMarker(pressedY, height, count, slots, pressed, pressedY))
        assertEquals(208, m.scrubWindowStart(220, pressedY, height, count, slots))
        // Centre of the top tick = first message, of the bottom tick = last.
        assertEquals(0, m.scrubMarker(50f, height, count, slots, pressed, pressedY))
        assertEquals(436, m.scrubMarker(2950f, height, count, slots, pressed, pressedY))
        // Beyond the rail it stays there.
        assertEquals(0, m.scrubMarker(-900f, height, count, slots, pressed, pressedY))
        assertEquals(436, m.scrubMarker(9000f, height, count, slots, pressed, pressedY))
    }

    @Test
    fun aSlowScrubVisitsEveryMessageOfALongChatInOrder() {
        val count = 437
        val slots = 30
        val height = 3000f
        val pressed = 220
        val pressedY = 1250f
        val seen = HashSet<Int>()
        var previous = 0
        var y = 0f
        while (y <= height) {
            val i: Int = m.scrubMarker(y, height, count, slots, pressed, pressedY)
            assertTrue(i >= previous)
            assertTrue(i in 0 until count)
            // The window puts the pointed message's tick on the rail.
            val start: Int = m.scrubWindowStart(i, y, height, count, slots)
            assertTrue(start in 0..m.maxWindowStart(count, slots))
            assertTrue(m.tickOfMarker(i, start, slots) in 0 until slots)
            seen.add(i)
            previous = i
            y += 1f
        }
        assertEquals(count, seen.size)
    }

    @Test
    fun whileScrubbingTheTickOfThePointedMessageIsUnderTheFinger() {
        val count = 437
        val slots = 30
        val height = 3000f
        val pressed = 220
        val pressedY = 1250f
        var y = 0f
        while (y < height) {
            val i: Int = m.scrubMarker(y, height, count, slots, pressed, pressedY)
            val start: Int = m.scrubWindowStart(i, y, height, count, slots)
            val tick: Int = m.tickOfMarker(i, start, slots)
            val fingerTick: Int = m.slotAt(y, height, slots)
            // Exactly under the finger, except where an end of the chat is
            // closer than the finger is to that end of the rail.
            if (start > 0 && start < m.maxWindowStart(count, slots)) {
                assertEquals(fingerTick, tick)
            }
            y += 7f
        }
    }

    @Test
    fun aScrubFromTheFirstOrLastTickStillReachesBothEndsOfTheChat() {
        val count = 437
        val slots = 30
        val height = 3000f
        // Pressed the TOP tick (message 300 of a window starting there).
        assertEquals(300, m.scrubMarker(50f, height, count, slots, 300, 50f))
        assertEquals(0, m.scrubMarker(-50f, height, count, slots, 300, 50f))
        assertEquals(436, m.scrubMarker(2950f, height, count, slots, 300, 50f))
        // Pressed the BOTTOM tick (message 100).
        assertEquals(100, m.scrubMarker(2950f, height, count, slots, 100, 2950f))
        assertEquals(436, m.scrubMarker(3050f, height, count, slots, 100, 2950f))
        assertEquals(0, m.scrubMarker(50f, height, count, slots, 100, 2950f))
    }

    @Test
    fun bubbleStaysOnATickWhateverTheWindowAndTheFingerDo() {
        // Rail of 10 ticks, 1000px tall, starting 200px down; bubble 100px.
        // The UI passes (pointed marker - window start) as the tick.
        val count = 300
        val slots = 10
        var y = -500f
        while (y < 1500f) {
            val i: Int = m.scrubMarker(y, 1000f, count, slots, 150, 450f)
            val start: Int = m.scrubWindowStart(i, y, 1000f, count, slots)
            val top: Int = m.bubbleTopAtSlot(i - start, slots, 200, 1000, 100, -500, 3000)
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
        // [T-coding-m13-rail] The bubble's tick comes from the pointed
        // message and the window, read in the layout phase.
        assertTrue(rail.contains("shownIndex - windowStart()"))
        assertTrue(rail.contains("scrubMarker("))
        assertTrue(rail.contains("scrubWindowStart("))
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
