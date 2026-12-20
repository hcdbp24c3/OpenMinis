package com.openminis.app.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [T-chat-progress-rail] Builds the rail's markers from the message list and
 * hands back the SAME list instance while nothing about the user messages
 * changed.
 *
 * The message list is replaced on every streamed token. Deciding "is this a
 * user bubble" parses the message text, so the answer is cached per message id
 * (re-checked only when the text length changes) and a streaming reply costs
 * one hash lookup per message instead of a parse.
 */
internal class ChatProgressMarkerCache {
    private class Entry(val length: Int, val marker: ChatProgressRailModel.Marker?)

    private val entries = HashMap<String, Entry>()
    private var last: List<ChatProgressRailModel.Marker> = emptyList()

    fun markers(messages: List<ChatMessage>): List<ChatProgressRailModel.Marker> {
        val out = ArrayList<ChatProgressRailModel.Marker>()
        for (message in messages) {
            if (message.role != "user") continue
            val cached = entries[message.id]
            val entry: Entry = if (cached != null && cached.length == message.content.length) {
                cached
            } else {
                val fresh = Entry(
                    message.content.length,
                    if (message.rendersAsUserBubble()) {
                        ChatProgressRailModel.Marker(
                            message.id,
                            ChatProgressRailModel.preview(message.content),
                            message.content.take(
                                ChatProgressRailModel.Marker.SEARCH_TEXT_MAX_CHARS,
                            ),
                        )
                    } else {
                        null
                    },
                )
                entries[message.id] = fresh
                fresh
            }
            val marker = entry.marker
            if (marker != null) out.add(marker)
        }
        if (entries.size > messages.size + 64) {
            val live = HashSet<String>(messages.size * 2)
            for (message in messages) live.add(message.id)
            entries.keys.retainAll(live)
        }
        if (out == last) return last
        last = out
        return out
    }
}

/**
 * [T-chat-rail-scrub] First line of the reply that follows a user message, for
 * the rail's preview bubble; empty when the turn has no reply text yet.
 *
 * Only called when the previewed message changes (a press, or a drag crossing
 * onto another message), never per frame and never while streaming.
 *
 * @param nextUserMessageId the next user bubble's id, or null for the last one.
 */
internal fun chatProgressReplyPreview(
    messages: List<ChatMessage>,
    userMessageId: String,
    nextUserMessageId: String?,
): String {
    var user = -1
    var stop = -1
    var i = 0
    while (i < messages.size) {
        val id = messages[i].id
        if (user < 0) {
            if (id == userMessageId) user = i
        } else if (nextUserMessageId != null && id == nextUserMessageId) {
            stop = i
            break
        }
        i++
    }
    val reply: Int = ChatProgressRailModel.replyIndex(user, stop, messages.size) { index ->
        val message = messages[index]
        message.role == "assistant" && message.content.isNotBlank()
    }
    if (reply < 0) return ""
    return ChatProgressRailModel.firstLine(messages[reply].content, ChatProgressRailModel.REPLY_MAX_CHARS)
}

/**
 * [T-coding-m13-rail] Waits (a few seconds at most) until the row of the user
 * message [messageId] has been published and the list has laid out the rows
 * that came with it. Used after the loaded part of a long chat was widened to
 * reach a message the rail pointed at; the jump itself happens afterwards.
 */
internal suspend fun awaitChatProgressRailRow(
    listState: LazyListState,
    messageId: String,
    rowIndexByKey: () -> Map<String, Int>,
) {
    val key: String = "user:" + messageId
    withTimeoutOrNull(RAIL_ROW_WAIT_MS) {
        snapshotFlow {
            val map: Map<String, Int> = rowIndexByKey()
            map.containsKey(key) && listState.layoutInfo.totalItemsCount >= map.size
        }.first { ready -> ready }
    }
}

private const val RAIL_ROW_WAIT_MS: Long = 3_000L

/**
 * [T-coding-m13-rail] Space to leave under the rail, measured from the bottom
 * of the chat area. The rail shares the right edge with the two round scroll
 * buttons, which sit `base` + 0dp and `base` + 46dp up and are 36dp tall
 * (`base` is 80dp above the floating tool bar, 8dp without it), so the rail
 * ends 8dp above the upper button. Was a fixed 190dp.
 */
internal fun chatProgressRailBottomGap(hasFloatingToolBar: Boolean): Dp =
    (if (hasFloatingToolBar) 80.dp else 8.dp) + 46.dp + 36.dp + 8.dp

/**
 * [T-coding-m13-rail] Space above the rail. The chat area already starts
 * below the title bar, so this is only breathing room. Was 96dp, which
 * counted the title bar a second time.
 */
internal val ChatProgressRailTopGap: Dp = 12.dp

/** Touch strip: everything the rail listens on. Was 16dp. */
private val RailWidth: Dp = 24.dp
/** Height of one tick's row. Was 11dp. */
private val SlotHeight: Dp = 14.dp
private val TickThickness: Dp = 3.dp
private val ActiveTickThickness: Dp = 4.dp
// [T-coding-m13-rail] Ticks were 9dp / 13dp long with a 3dp gap, reaching
// 16dp in from the edge: onto the last characters of a full-width line (the
// message column is inset 16dp). Now they end 12dp in at most.
private val TickLength: Dp = 6.dp
private val ActiveTickLength: Dp = 10.dp
private val TickEndGap: Dp = 2.dp
/** The faint track drawn behind the ticks while a finger is on the rail. */
private val TrackWidth: Dp = 16.dp
private val BubbleGap: Dp = 8.dp
private val BubbleMaxWidth: Dp = 248.dp
/** Closest the bubble gets to the top and bottom of the chat area. */
private val BubbleEdgeMargin: Dp = 8.dp
/** How far from its resting position the list still counts as "at the newest end". */
private val NewestEndSlack: Dp = 32.dp
/** Shortest gap between two scrub haptics, so a fast drag over hundreds of messages does not buzz. */
private const val SCRUB_HAPTIC_GAP_MS: Long = 40L
/**
 * [T-coding-m14-rail] How far to the side of the rail a dragging finger may
 * stray before letting go there cancels the jump.
 */
private val CancelDistance: Dp = 56.dp

/**
 * [T-chat-progress-rail] One tick per user message on the chat's right edge.
 * The tick for the message the viewport is in is highlighted.
 *
 * [T-coding-m13-rail] No cap on the number of messages: still one tick per
 * message, however many there are.
 *
 * [T-coding-m14-rail] The rail is a short NUMBER WHEEL, not a strip as tall
 * as the chat: at most [ChatProgressRailModel.WHEEL_SLOTS] ticks, centred in
 * the space the caller gives it (between the header and the scroll buttons,
 * so clear of the top bar and the composer, about where a thumb rests). With
 * more messages than ticks it is a window onto the conversation; the ticks
 * near an end with more messages beyond it shrink and fade like the edge of
 * a wheel. While nobody touches it the window follows the chat.
 *
 * Touch, all inside the rail's own 24dp-wide strip. HOLDING IS A PREVIEW
 * ONLY: nothing below scrolls the chat until the finger lifts.
 *  - TAP a tick: jump to that tick's message.
 *  - PRESS (short or long): the bubble previews the pressed message; lifting
 *    the finger jumps to it.
 *  - PRESS AND DRAG up or down: the pointed message is highlighted and
 *    previewed. Near either end of the rail (and on past it) the wheel rolls
 *    to bring in older or newer messages, faster the further the finger
 *    goes ([ChatProgressRailModel.wheelAdvance]), so the whole conversation
 *    is reachable. The chat jumps once, to the selected message, on release.
 *  - Dragging well off the rail SIDEWAYS hides the preview; letting go there
 *    jumps nowhere. Coming back onto the rail carries on.
 *  While a finger is down a bubble beside the rail shows the pointed message:
 *  its position ("12/40"), its text and the first line of the reply. It
 *  sits on the tick row of the selected message and snaps from row to row;
 *  it does not track the finger, so dragging past either end of the ticks
 *  leaves it at the first or last one. It is gone the moment the finger
 *  lifts or the gesture is taken away.
 *
 * A press that turns into a SIDEWAYS swipe is dropped without consuming it,
 * so the system edge-back gesture and horizontal swipes are untouched; so is
 * a gesture the system takes away. Neither jumps.
 *
 * Cost: scrolling re-evaluates one `derivedStateOf` (a walk over the visible
 * rows with a map lookup each and a scan over an IntArray, no allocation)
 * and, only when the highlighted tick actually changes, redraws this one
 * canvas. A rolling wheel redraws that canvas once per frame and nothing
 * else; only when the pointed message changes does the bubble's content
 * recompose. The frame loop runs only while a drag is in progress on a
 * windowed rail. The one jump goes through a conflated channel.
 *
 * @param markers the user messages, oldest first.
 * @param rowIndexByKey position of every list row by key (oldest row = 0).
 * @param onJump scrolls to the message with this id.
 * @param replyPreview first line of the reply to a user message, given its id
 *   and the next user message's id (null for the last one).
 */
@Composable
internal fun ChatProgressRail(
    markers: () -> List<ChatProgressRailModel.Marker>,
    rowIndexByKey: () -> Map<String, Int>,
    listState: LazyListState,
    onJump: suspend (String) -> Unit,
    replyPreview: (String, String?) -> String,
    modifier: Modifier = Modifier,
) {
    val list: List<ChatProgressRailModel.Marker> = markers()
    if (list.size < ChatProgressRailModel.MIN_MARKERS) return

    val activeColor: Color = MaterialTheme.colorScheme.primary
    val idleColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)
    val trackColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    val bubbleColor: Color = MaterialTheme.colorScheme.inverseSurface
    val bubbleText: Color = MaterialTheme.colorScheme.inverseOnSurface
    val haptics = LocalHapticFeedback.current
    val jump = rememberUpdatedState(onJump)
    val reply = rememberUpdatedState(replyPreview)

    // Where this box sits inside the chat area (its parent layout) and how
    // tall that area is. The bubble is centred on a tick, so beside the first
    // or last tick it sticks out of this box; it only has to stay inside the
    // chat area. Read only in the bubble's layout-phase offset. -1: not known.
    val areaHeight = remember { mutableIntStateOf(-1) }
    val boxTopInArea = remember { mutableIntStateOf(0) }

    BoxWithConstraints(
        modifier = modifier
            .width(RailWidth)
            .onGloballyPositioned { coordinates ->
                val area = coordinates.parentLayoutCoordinates
                if (area != null && area.isAttached) {
                    areaHeight.intValue = area.size.height
                    boxTopInArea.intValue = area.localPositionOf(coordinates, Offset.Zero).y.toInt()
                } else {
                    areaHeight.intValue = -1
                }
            },
    ) {
        val room: Int = (maxHeight.value / SlotHeight.value).toInt()
        val count: Int = list.size
        val slots: Int = ChatProgressRailModel.slotCount(count, room)
        if (slots <= 0) return@BoxWithConstraints
        val newestEndSlackPx: Int = with(LocalDensity.current) { NewestEndSlack.roundToPx() }

        // Row position of each marker. Recomputed when the rows are republished
        // (not on scroll).
        val positions: State<IntArray> = remember(list) {
            derivedStateOf {
                val map = rowIndexByKey()
                IntArray(list.size) { i ->
                    map["user:" + list[i].messageId] ?: ChatProgressRailModel.UNKNOWN_POS
                }
            }
        }
        // The highlighted marker. Re-evaluated while scrolling; readers are
        // only notified when the value changes.
        val active: State<Int> = remember(list, listState, newestEndSlackPx) {
            derivedStateOf {
                val map = rowIndexByKey()
                val info = listState.layoutInfo
                val visible = info.visibleItemsInfo
                // reverseLayout: index 0 is the newest row, at the bottom, and
                // offsets grow upwards from the bottom of the content area.
                val atNewestEnd: Boolean = listState.firstVisibleItemIndex == 0 &&
                    listState.firstVisibleItemScrollOffset <= newestEndSlackPx
                val viewportEnd: Int = info.viewportEndOffset
                // [T-coding-m13-rail] Anchor: the newest row the reader has
                // reached (rowReached), not simply the row cut off by the top
                // edge. Rows the map does not know (banners) are skipped.
                var anchor = -1
                var i = 0
                while (i < visible.size && anchor < 0) {
                    val item = visible[i]
                    if (ChatProgressRailModel.rowReached(item.offset, item.size, viewportEnd, atNewestEnd)) {
                        val key = item.key
                        if (key is String) {
                            val pos = map[key]
                            if (pos != null) anchor = pos
                        }
                    }
                    i++
                }
                // Nothing reached (a list shorter than the viewport): fall
                // back to the topmost row the map knows.
                i = visible.size - 1
                while (i >= 0 && anchor < 0) {
                    val key = visible[i].key
                    if (key is String) {
                        val pos = map[key]
                        if (pos != null) anchor = pos
                    }
                    i--
                }
                if (anchor < 0) -1 else ChatProgressRailModel.activeMarker(positions.value, anchor)
            }
        }

        // The marker in the bubble (-1: no bubble) and whether a finger is on
        // the rail.
        val shown = remember(list) { mutableIntStateOf(-1) }
        val holding = remember(list) { mutableStateOf(false) }
        val bubbleHeight = remember { mutableIntStateOf(0) }
        // [T-coding-m14-rail] The tick row the bubble sits on (the row under
        // the finger, clamped onto the rail); whether the finger strayed off
        // the rail sideways (letting go there cancels); whether the wheel's
        // frame loop should run; and the finger position in ticks for it.
        val shownSlot = remember(list) { mutableIntStateOf(0) }
        val strayed = remember(list) { mutableStateOf(false) }
        val wheeling = remember(list) { mutableStateOf(false) }
        val fingerAt = remember(list) { mutableFloatStateOf(0f) }
        val lastHapticAt = remember { LongArray(1) }

        // [T-coding-m14-rail] Wheel position: the (fractional while rolling)
        // index of the marker at the top edge of the rail; always 0 while
        // every marker fits. Negative: not placed yet. Not keyed on the
        // list, so a new message does not make the ticks jump. Read in the
        // draw phase only: a rolling wheel recomposes nothing.
        val wheel = remember { mutableFloatStateOf(-1f) }
        val wheelPosition: () -> Float = {
            val placed: Float = wheel.floatValue
            if (placed < 0f) {
                ChatProgressRailModel.followWindowStart(-1, active.value, count, slots).toFloat()
            } else {
                placed.coerceIn(0f, ChatProgressRailModel.maxWindowStart(count, slots).toFloat())
            }
        }
        // Counts the releases that asked for a jump (see below).
        val releases = remember { mutableIntStateOf(0) }
        // The window follows the highlighted marker, except while a finger
        // is on the rail (the gesture owns it then). Runs only when the
        // highlighted marker changes or the finger lifts.
        LaunchedEffect(list, listState, slots, newestEndSlackPx) {
            var seenReleases: Int = releases.intValue
            snapshotFlow {
                if (holding.value) null else Pair(active.value, releases.intValue)
            }.collect { state ->
                if (state != null) {
                    val previous: Int = ChatProgressRailModel.wheelWindowStart(wheel.floatValue, count, slots)
                    if (state.second != seenReleases) {
                        // [T-coding-m14-rail] Just released with a jump: the
                        // chat has not moved yet, so the highlighted marker
                        // is still the old one. Leave the wheel where the
                        // finger left it (clicked onto a tick) instead of
                        // snapping back; it follows again from the next
                        // change of the highlighted marker.
                        seenReleases = state.second
                        if (previous >= 0) wheel.floatValue = previous.toFloat()
                    } else {
                        wheel.floatValue = ChatProgressRailModel.followWindowStart(
                            previous, state.first, count, slots,
                        ).toFloat()
                    }
                }
            }
        }

        // Updates the pointed message for a finger at `ticks` (see
        // ChatProgressRailModel.fingerTicks) on the wheel as it is now, with
        // a light haptic per change, rate-limited.
        val point: (Float, Long) -> Unit = { ticks, nowMs ->
            val marker: Int = ChatProgressRailModel.wheelMarker(wheelPosition(), ticks, count, slots)
            shownSlot.intValue = ChatProgressRailModel.wheelSlot(ticks, slots)
            // Only while a finger is down: a frame that lands just after the
            // release must not bring the bubble back.
            if (holding.value && marker >= 0 && marker < list.size && marker != shown.intValue) {
                shown.intValue = marker
                val since: Long = nowMs - lastHapticAt[0]
                if (since >= SCRUB_HAPTIC_GAP_MS || since < 0L) {
                    lastHapticAt[0] = nowMs
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
            }
        }
        // [T-coding-m14-rail] The wheel: while a drag is in progress on a
        // windowed rail, roll once per frame at the speed the finger's
        // position asks for (or click onto the nearest tick when it asks for
        // none). Frame-driven; no timers.
        LaunchedEffect(list, slots) {
            snapshotFlow { wheeling.value }.collectLatest { rolling ->
                if (rolling && count > slots) {
                    var lastNanos = 0L
                    while (true) {
                        withFrameNanos { now ->
                            val dt: Float = if (lastNanos == 0L) 0f else (now - lastNanos).toFloat() / 1_000_000_000f
                            lastNanos = now
                            val before: Float = wheelPosition()
                            val after: Float = if (!wheeling.value) before else ChatProgressRailModel.wheelAdvance(
                                before, fingerAt.floatValue, dt, count, slots,
                            )
                            if (after != before) {
                                wheel.floatValue = after
                                point(fingerAt.floatValue, now / 1_000_000L)
                            }
                        }
                    }
                }
            }
        }

        // The marker to scroll to. Conflated: while the list is still
        // landing one jump, only the newest request is kept.
        val jumps = remember { Channel<Int>(Channel.CONFLATED) }
        LaunchedEffect(list) {
            for (index in jumps) {
                if (index >= 0 && index < list.size) jump.value(list[index].messageId)
            }
        }
        val shownIndex: Int = shown.intValue

        val railHeight: Dp = SlotHeight * slots
        val topGap: Dp = (maxHeight - railHeight) / 2

        Canvas(
            modifier = Modifier
                .align(Alignment.Center)
                .width(RailWidth)
                .height(railHeight)
                .pointerInput(list, slots, listState) {
                    val slop: Float = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down: PointerInputChange = awaitFirstDown(requireUnconsumed = false)
                        val railPx: Float = size.height.toFloat()
                        val railWidthPx: Float = size.width.toFloat()
                        val cancelPx: Float = CancelDistance.toPx()
                        // The tick under the finger stands for exactly one
                        // message. Pin the wheel: it must not move under a
                        // finger that is not dragging.
                        val startAtPress: Float = wheelPosition()
                        val downTicks: Float = ChatProgressRailModel.fingerTicks(down.position.y, railPx, slots)
                        val pressed: Int = ChatProgressRailModel.wheelMarker(startAtPress, downTicks, count, slots)
                        if (pressed < 0 || pressed >= list.size) return@awaitEachGesture
                        down.consume()
                        wheel.floatValue = startAtPress
                        fingerAt.floatValue = downTicks
                        shownSlot.intValue = ChatProgressRailModel.wheelSlot(downTicks, slots)
                        shown.intValue = pressed
                        strayed.value = false
                        holding.value = true
                        var scrubbing = false
                        var lifted = false
                        var off = false
                        var selected: Int = pressed
                        // [T-coding-m14-rail] PREVIEW ONLY while the finger
                        // is down: this loop moves the highlighted tick, the
                        // bubble and the wheel, and never asks the chat to
                        // scroll. The single jump is after the loop.
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                var change: PointerInputChange? = null
                                for (candidate in event.changes) {
                                    if (candidate.id == down.id) change = candidate
                                }
                                val current: PointerInputChange = change ?: break
                                if (!current.pressed) {
                                    lifted = true
                                    current.consume()
                                    break
                                }
                                if (!scrubbing) {
                                    val decision: Int = ChatProgressRailModel.dragDecision(
                                        current.position.x - down.position.x,
                                        current.position.y - down.position.y,
                                        slop,
                                    )
                                    // Sideways: not ours. Leave it unconsumed.
                                    if (decision == ChatProgressRailModel.DRAG_NOT_OURS) break
                                    if (decision == ChatProgressRailModel.DRAG_SCRUB) scrubbing = true
                                }
                                if (scrubbing) {
                                    current.consume()
                                    off = ChatProgressRailModel.offRail(current.position.x, railWidthPx, cancelPx)
                                    strayed.value = off
                                    // Off the rail the wheel stops and the
                                    // selection stays as it was.
                                    wheeling.value = !off
                                    if (!off) {
                                        val ticks: Float = ChatProgressRailModel.fingerTicks(
                                            current.position.y, railPx, slots,
                                        )
                                        fingerAt.floatValue = ticks
                                        point(ticks, current.uptimeMillis)
                                    }
                                }
                            }
                        } finally {
                            // Finger up, a sideways swipe, or the system
                            // taking the gesture away (edge-back): the bubble
                            // goes at once, with no delay and no fade, and
                            // the wheel stops.
                            wheeling.value = false
                            holding.value = false
                            strayed.value = false
                            selected = shown.intValue
                            shown.intValue = -1
                        }
                        // [T-coding-m14-rail] The one jump of the gesture: on
                        // release, to the selected message. Nothing when the
                        // gesture was cancelled or the finger let go off the
                        // rail.
                        val target: Int = ChatProgressRailModel.releaseTarget(
                            lifted, off, selected, list.size,
                        )
                        if (target >= 0) {
                            releases.intValue = releases.intValue + 1
                            jumps.trySend(target)
                        }
                    }
                },
        ) {
            val held: Boolean = holding.value && !strayed.value
            val pointed: Int = shown.intValue
            val marker: Int = if (held && pointed >= 0) pointed else active.value
            // [T-coding-m14-rail] Ticks are drawn from the wheel position,
            // which is fractional while the wheel rolls: one more tick than
            // fits is drawn and the strip is clipped to the rail.
            val position: Float = wheelPosition()
            val first: Int = position.toInt()
            val slotPx: Float = size.height / slots
            val endGap: Float = TickEndGap.toPx()
            // Messages beyond an end: that end shrinks and fades out.
            val fadeTop: Float = ChatProgressRailModel.wheelFadeStrength(position)
            val fadeBottom: Float = ChatProgressRailModel.wheelFadeStrength(
                ChatProgressRailModel.maxWindowStart(count, slots).toFloat() - position,
            )
            if (held) {
                val trackWidth: Float = TrackWidth.toPx()
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(size.width - trackWidth, 0f),
                    size = Size(trackWidth, size.height),
                    cornerRadius = CornerRadius(trackWidth / 2f, trackWidth / 2f),
                )
            }
            clipRect(left = 0f, top = 0f, right = size.width, bottom = size.height) {
                var index: Int = first
                while (index <= first + slots && index < count) {
                    val isActive = index == marker
                    // Centre of this tick, in ticks from the top of the rail.
                    val centre: Float = index.toFloat() - position + 0.5f
                    val scale: Float = if (isActive) {
                        1f
                    } else {
                        minOf(
                            ChatProgressRailModel.wheelTickScale(centre, fadeTop),
                            ChatProgressRailModel.wheelTickScale(slots.toFloat() - centre, fadeBottom),
                        )
                    }
                    val len: Float = (if (isActive) ActiveTickLength else TickLength).toPx() * scale
                    val thick: Float = (if (isActive) ActiveTickThickness else TickThickness).toPx()
                    drawRoundRect(
                        color = if (isActive) activeColor else idleColor.copy(alpha = idleColor.alpha * scale),
                        topLeft = Offset(size.width - endGap - len, slotPx * centre - thick / 2f),
                        size = Size(len, thick),
                        cornerRadius = CornerRadius(thick / 2f, thick / 2f),
                    )
                    index++
                }
            }
        }

        if (shownIndex >= 0 && shownIndex < list.size && !strayed.value) {
            val pointedMarker: ChatProgressRailModel.Marker = list[shownIndex]
            val nextId: String? = if (shownIndex + 1 < list.size) list[shownIndex + 1].messageId else null
            val replyText: String = remember(pointedMarker.messageId, nextId) {
                reply.value(pointedMarker.messageId, nextId)
            }
            val density = LocalDensity.current
            val railTopPx: Int = with(density) { topGap.roundToPx() }
            val railHeightPx: Int = with(density) { railHeight.roundToPx() }
            val leftPx: Int = with(density) { (RailWidth + BubbleGap).roundToPx() }
            val boxHeightPx: Int = constraints.maxHeight
            val marginPx: Int = with(density) { BubbleEdgeMargin.roundToPx() }
            val shape = RoundedCornerShape(12.dp)
            // Laid out past the rail's own 24dp (unbounded) and placed with a
            // layout-phase offset: centred on the tick row of the pointed
            // message, so it snaps from row to row and never follows the raw
            // finger.
            // Only nudged to stay inside the chat area, a margin off its edges.
            // Plain Column, not a Surface, so it never swallows touches.
            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .wrapContentSize(align = Alignment.TopEnd, unbounded = true)
                    .offset {
                        IntOffset(
                            x = -leftPx,
                            y = run {
                                val area: Int = areaHeight.intValue
                                val boxTop: Int = boxTopInArea.intValue
                                // Until the chat area is known: this box.
                                val minTop: Int = if (area < 0) 0 else marginPx - boxTop
                                val maxBottom: Int = if (area < 0) boxHeightPx else area - boxTop - marginPx
                                // [T-coding-m14-rail] The tick row of the
                                // pointed message (bubbleTopAtSlot clamps it
                                // onto the rail). A row, not the tick's own
                                // position, so the bubble holds still while
                                // the wheel rolls under it. Read here, in the
                                // layout phase.
                                ChatProgressRailModel.bubbleTopAtSlot(
                                    shownSlot.intValue,
                                    slots,
                                    railTopPx,
                                    railHeightPx,
                                    bubbleHeight.intValue,
                                    minTop,
                                    maxBottom,
                                )
                            },
                        )
                    }
                    .onSizeChanged { bubbleHeight.intValue = it.height }
                    .widthIn(max = BubbleMaxWidth)
                    .shadow(6.dp, shape)
                    .background(bubbleColor, shape)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = ChatProgressRailModel.positionLabel(shownIndex, list.size),
                    color = bubbleText.copy(alpha = 0.7f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    text = pointedMarker.preview.ifEmpty { "(no text)" },
                    color = bubbleText,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (replyText.isNotEmpty()) {
                    Text(
                        text = "\u21B3 " + replyText,
                        color = bubbleText.copy(alpha = 0.7f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            }
        }
    }
}
