package com.openminis.app.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.CodingPanels
import com.openminis.app.tools.TodoItem
import com.openminis.app.tools.TodoList
import com.openminis.app.tools.TodoStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** [T-coding-m2-todo] Teal: progress, set apart from the amber of scheduled tasks. */
internal val TodoAccent = Color(0xFF30B0C7)

/**
 * [T-coding-m10-todo] Which conversations have their card open. Process-wide
 * and in memory only, so the choice survives leaving the chat and coming back
 * but is not something to store.
 */
internal object TodoCardState {
    val expanded = mutableStateMapOf<String, Boolean>()
}

/** [T-coding-m10-todo] How long the "no list yet" answer to /todo or show_panel stays up. */
private const val EMPTY_NOTICE_MS = 5_000L

/**
 * [T-coding-m2-todo] The agent's task list, pinned above the composer.
 *
 * [T-coding-m10-todo] Collapsed it is one row - a state dot, the step in hand,
 * "2/5" - over a thin progress bar, so it costs the chat a single line. A tap
 * opens the whole list (scrolling inside a capped height, so the composer is
 * never pushed off screen). There the user can tick an item (tap its state
 * icon), remove one (the cross), or clear the list; each change is stored and
 * the model is told on its next todo_write. A finished list folds itself into
 * "All n tasks done" with a dismiss, and a list the model has not touched for
 * a few turns says "may be outdated". Nothing is drawn while the conversation
 * has no list - except a short notice when the list was asked for by name
 * ([CodingPanels], the /todo command or the show_panel tool).
 *
 * [sessionId] is a lambda, not a value: a new chat gets its real id only once
 * the first message is sent, and that id is not Compose state. It is read here
 * on every recomposition, and the store changing is what recomposes this.
 *
 * Wording is literal English for now, like the Shell approval rows in
 * Settings, until it settles.
 */
@Composable
internal fun SessionTodoCard(
    sessionId: () -> String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val all by TodoStore.lists.collectAsState()
    val allMeta by TodoStore.meta.collectAsState()
    val panelRequest by CodingPanels.request.collectAsState()
    val id = sessionId()
    LaunchedEffect(id) {
        if (id.isNotEmpty()) {
            withContext(Dispatchers.IO) { TodoStore.ensureLoaded(context, id) }
        }
    }
    val items: List<TodoItem> = all[id].orEmpty()
    val allDone = TodoList.allDone(items)
    val stale = TodoList.isStale(items, allMeta[id])

    // [T-coding-m10-panels] "Show the todo list" from /todo or the show_panel
    // tool: open the card. With no list there is nothing to open, so say so
    // for a moment instead of doing nothing.
    var emptyNotice by remember(id) { mutableStateOf(false) }
    LaunchedEffect(panelRequest, id) {
        val request = panelRequest
        if (request != null && request.panel == CodingPanels.TODO && id.isNotEmpty() && request.sessionId == id) {
            TodoCardState.expanded[id] = true
            emptyNotice = true
            CodingPanels.consume(request.seq)
        }
    }
    LaunchedEffect(emptyNotice, items.isEmpty()) {
        if (emptyNotice && items.isEmpty()) {
            delay(EMPTY_NOTICE_MS)
            emptyNotice = false
        } else if (emptyNotice) {
            // There is a list after all (it was still loading): the notice is moot.
            emptyNotice = false
        }
    }
    // A list that just became finished folds itself away.
    LaunchedEffect(id, allDone) {
        if (allDone) TodoCardState.expanded[id] = false
    }

    val shape = RoundedCornerShape(12.dp)
    val onSurface = MaterialTheme.colorScheme.onSurface

    if (items.isEmpty()) {
        if (!emptyNotice) return
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
                .clip(shape)
                .background(TodoAccent.copy(alpha = 0.07f))
                .border(0.8.dp, TodoAccent.copy(alpha = 0.35f), shape)
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "No todo list in this conversation yet",
                modifier = Modifier.weight(1f),
                color = onSurface.copy(alpha = 0.7f),
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TodoCross(tint = onSurface.copy(alpha = 0.5f), onClick = { emptyNotice = false })
        }
        return
    }

    val expanded = TodoCardState.expanded[id] == true
    val done = TodoList.doneCount(items)
    val current = TodoList.headline(items)
    val progress by animateFloatAsState(targetValue = TodoList.progress(items), label = "todoProgress")
    // Rows whose long text the user opened; forgotten when the list is replaced.
    val openRows = remember(id, items) { mutableStateMapOf<Int, Boolean>() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(shape)
            .background(TodoAccent.copy(alpha = 0.07f))
            .border(0.8.dp, TodoAccent.copy(alpha = 0.35f), shape),
    ) {
        // Header: the whole row toggles the card.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { TodoCardState.expanded[id] = !expanded }
                .padding(start = 12.dp, end = if (expanded || allDone) 4.dp else 12.dp)
                .heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (expanded) {
                Text(
                    text = "Tasks",
                    modifier = Modifier.weight(1f),
                    color = onSurface.copy(alpha = 0.85f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            } else {
                TodoStateIcon(
                    status = if (allDone) TodoList.DONE else current?.status ?: TodoList.PENDING,
                    idle = onSurface.copy(alpha = 0.4f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (allDone) {
                        if (items.size == 1) "The task is done" else "All ${items.size} tasks done"
                    } else {
                        current?.content.orEmpty()
                    },
                    modifier = Modifier.weight(1f),
                    color = onSurface.copy(alpha = 0.85f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (stale) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "may be outdated",
                    color = onSurface.copy(alpha = 0.45f),
                    fontSize = 11.sp,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "$done/${items.size}",
                color = if (stale) onSurface.copy(alpha = 0.5f) else TodoAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (expanded) {
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Clear",
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            TodoCardState.expanded[id] = false
                            TodoStore.userEdit(context, id, emptyList())
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    color = onSurface.copy(alpha = 0.6f),
                    fontSize = 12.sp,
                )
            } else if (allDone) {
                // A finished list goes away by itself with the next message; this is "now".
                TodoCross(tint = onSurface.copy(alpha = 0.5f), onClick = { TodoStore.remove(context, id) })
            }
        }

        // Progress: a hairline under the header, in both states.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(TodoAccent.copy(alpha = 0.15f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .background(if (stale) onSurface.copy(alpha = 0.3f) else TodoAccent),
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 4.dp, top = 4.dp, bottom = 6.dp),
            ) {
                for ((index, item) in items.withIndex()) {
                    val isDone = item.status == TodoList.DONE
                    val isActive = item.status == TodoList.IN_PROGRESS
                    val open = openRows[index] == true
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (isActive) TodoAccent.copy(alpha = 0.10f) else Color.Transparent),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Tick / untick: a 36dp target around an 16dp icon.
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable { TodoStore.userEdit(context, id, TodoList.toggled(items, index)) },
                            contentAlignment = Alignment.Center,
                        ) {
                            TodoStateIcon(status = item.status, idle = onSurface.copy(alpha = 0.4f))
                        }
                        Text(
                            text = item.content,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { openRows[index] = !open }
                                .padding(vertical = 6.dp),
                            color = onSurface.copy(alpha = if (isDone) 0.45f else 0.85f),
                            fontSize = 13.sp,
                            fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                            maxLines = if (open) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TodoCross(
                            tint = onSurface.copy(alpha = 0.35f),
                            onClick = { TodoStore.userEdit(context, id, TodoList.removedAt(items, index)) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * [T-coding-m10-todo] The three states, drawn rather than typed so they look
 * the same in every font: an empty ring (pending), a ring with a filled centre
 * (in progress), a filled disc with a tick (done).
 */
@Composable
private fun TodoStateIcon(status: String, idle: Color) {
    Canvas(modifier = Modifier.size(16.dp)) {
        val stroke = 1.6.dp.toPx()
        val radius = (size.minDimension - stroke) / 2f
        when (status) {
            TodoList.DONE -> {
                drawCircle(color = TodoAccent, radius = size.minDimension / 2f)
                val w = size.width
                val h = size.height
                drawLine(Color.White, Offset(w * 0.28f, h * 0.52f), Offset(w * 0.44f, h * 0.68f), stroke, StrokeCap.Round)
                drawLine(Color.White, Offset(w * 0.44f, h * 0.68f), Offset(w * 0.73f, h * 0.35f), stroke, StrokeCap.Round)
            }
            TodoList.IN_PROGRESS -> {
                drawCircle(color = TodoAccent, radius = radius, style = Stroke(width = stroke))
                drawCircle(color = TodoAccent, radius = radius * 0.5f)
            }
            else -> drawCircle(color = idle, radius = radius, style = Stroke(width = stroke))
        }
    }
}

/** [T-coding-m10-todo] A small drawn cross in a 36dp touch target: remove / dismiss. */
@Composable
private fun TodoCross(tint: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(10.dp)) {
            val stroke = 1.5.dp.toPx()
            drawLine(tint, Offset(0f, 0f), Offset(size.width, size.height), stroke, StrokeCap.Round)
            drawLine(tint, Offset(0f, size.height), Offset(size.width, 0f), stroke, StrokeCap.Round)
        }
    }
}
