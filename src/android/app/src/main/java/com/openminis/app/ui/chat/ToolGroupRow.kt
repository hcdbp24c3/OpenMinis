package com.openminis.app.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.ui.theme.ChatColors
import com.openminis.app.ui.util.expandToggleClickable

/**
 * [T-port-fold-tools] The "› Ran N tools · Deep Thinking ×2 · 38s · 1 failed" row a folded run
 * of tool calls shows as (iOS ToolGroupRowView): 13 sp secondary text, a
 * 28 dp row, the chevron turned down while open, "failed" in red. Tapping
 * toggles the run open or closed in place; tapping the "N failed" segment
 * ([onFailedTap]) opens it at its failures instead. A cancelled call is
 * never a member (it ends the run and stays visible), so there is no
 * cancelled segment to show.
 */
@Composable
internal fun ToolGroupRow(
    item: FlatChatItem.AssistantToolGroup,
    onFailedTap: (() -> Unit)? = null,
    onToggle: () -> Unit,
) {
    val title = if (item.toolCount == 1) {
        stringResource(R.string.tool_fold_ran_one_tool)
    } else {
        stringResource(R.string.tool_fold_ran_n_tools, item.toolCount)
    }
    // [fork: single-tool thinking fold] The thinking folded into the run is
    // named in the header, so a one-tool group still says what it holds.
    val thinking = if (item.thinkingCount > 0) {
        stringResource(R.string.chat_thinking_block_title) +
            if (item.thinkingCount > 1) " \u00d7${item.thinkingCount}" else ""
    } else {
        null
    }
    val failed = stringResource(R.string.tool_fold_n_failed, item.failedCount)
    val failedHint = stringResource(R.string.tool_fold_failed_hint)
    val duration = item.durationMs?.let(::formatToolDuration)
    val hint = stringResource(if (item.expanded) R.string.tool_fold_collapse_hint else R.string.tool_fold_expand_hint)
    val spoken = buildList {
        add(title)
        thinking?.let(::add)
        duration?.let(::add)
        if (item.failedCount > 0) add(failed)
    }.joinToString(", ")
    val chevronAngle = animateFloatAsState(if (item.expanded) 90f else 0f, label = "toolGroupChevron")
    val text = buildAnnotatedString {
        append(title)
        if (thinking != null) {
            append(" \u00b7 ")
            append(thinking)
        }
        if (duration != null) {
            append(" · ")
            withStyle(SpanStyle(fontFeatureSettings = "tnum")) { append(duration) }
        }
    }
    Row(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                // [PAR-261101-22] Like a tool capsule (iOS c2680407e, 1ce26541b):
                // a folded run ending the list tucks beside a trailing
                // thumbnail, and stops short of it.
                .toolCapsuleCap()
                .previewTuckTail()
                .height(28.dp)
                // [ISS-017] Expand/collapse row: no ripple (expandToggleClickable).
                .expandToggleClickable(onClick = onToggle)
                // [T-fold-row-chevron-align] No start inset: the chevron's
                // visible left edge sits on the same line as the reply text and
                // the tool pills above and below. The 4 dp moved to the end, so
                // the tap target keeps its old width (was 4 + content + 4).
                .padding(start = 0.dp, end = 8.dp)
                .clearAndSetSemantics {
                    contentDescription = spoken
                    stateDescription = hint
                    role = Role.Button
                    onClick(label = hint) { onToggle(); true }
                    if (item.failedCount > 0 && onFailedTap != null) {
                        customActions = listOf(
                            CustomAccessibilityAction(failedHint) { onFailedTap(); true },
                        )
                    }
                },
        ) {
            FoldChevron(angle = chevronAngle.value, color = ChatColors.secondaryText)
            Spacer(Modifier.width(5.dp))
            Text(
                text = text,
                fontSize = 13.sp,
                color = ChatColors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (item.failedCount > 0) {
                Text(
                    text = " · ",
                    fontSize = 13.sp,
                    color = ChatColors.secondaryText,
                    maxLines = 1,
                )
                Text(
                    text = failed,
                    fontSize = 13.sp,
                    color = ToolErrorColor,
                    maxLines = 1,
                    modifier = if (onFailedTap != null) {
                        // Its own tap target inside the row's: opening at the
                        // failures, not toggling. No ripple, like the row.
                        // [T-fold-row-failed-align] The target takes the row's
                        // full height and centres the text in it, instead of
                        // vertical padding around the text: padding(top = 6.dp)
                        // inside the fixed 28 dp row pushed the glyphs below
                        // the centred main text (the row caps the padded box
                        // at 28 dp, so the text could not centre back), and
                        // "N failed" sat visibly lower than the rest of the
                        // header. Centred in the same 28 dp at the same
                        // 13 sp, its baseline is the main text's baseline.
                        Modifier
                            .fillMaxHeight()
                            .expandToggleClickable(onClick = onFailedTap)
                            .wrapContentHeight(Alignment.CenterVertically)
                            .padding(horizontal = 2.dp)
                    } else {
                        Modifier
                    },
                )
            }
        }
    }
}

/**
 * The "› Show remaining N tools" row closing a chunked group expansion
 * ([FlatChatItem.AssistantToolGroupMore]): the group row's metrics, tapping
 * reveals the rest of the run in place.
 */
@Composable
internal fun ToolGroupMoreRow(item: FlatChatItem.AssistantToolGroupMore, onReveal: () -> Unit) {
    val title = stringResource(R.string.tool_fold_show_remaining, item.hiddenCount)
    Row(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .toolCapsuleCap()
                .previewTuckTail()
                .height(28.dp)
                .expandToggleClickable(onClick = onReveal)
                .padding(start = 0.dp, end = 8.dp)
                .clearAndSetSemantics {
                    contentDescription = title
                    role = Role.Button
                    onClick(label = title) { onReveal(); true }
                },
        ) {
            FoldChevron(angle = 0f, color = ChatColors.secondaryText)
            Spacer(Modifier.width(5.dp))
            Text(
                text = title,
                fontSize = 13.sp,
                color = ChatColors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * [T-fold-row-chevron-align] The "›" drawn edge to edge in its own box, so its
 * visible left edge is the box's left edge. Material's KeyboardArrowRight
 * carries ~3-4 dp of empty space at 14 dp, which pushed the glyph right of the
 * text column. Rotated in graphicsLayer around the box centre, which is the
 * chevron's own centre, so it turns in place when the run opens (iOS
 * chevron.right, rotationEffect 90°).
 */
@Composable
private fun FoldChevron(angle: Float, color: androidx.compose.ui.graphics.Color) {
    androidx.compose.foundation.Canvas(
        modifier = Modifier
            .size(width = FoldChevronWidth, height = FoldChevronHeight)
            .graphicsLayer { rotationZ = angle },
    ) {
        val stroke = FoldChevronStroke.toPx()
        // Inset by half the stroke, so the round caps end exactly on the box
        // edges: the leftmost painted pixel is x = 0.
        val inset = stroke / 2f
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(inset, inset)
            lineTo(size.width - inset, size.height / 2f)
            lineTo(inset, size.height - inset)
        }
        drawPath(
            path = path,
            color = color,
            style = androidx.compose.ui.graphics.drawscope.Stroke(
                width = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round,
            ),
        )
    }
}

/** Visible size of the chevron (iOS chevron.right at 10 pt semibold). */
internal val FoldChevronWidth = 5.5.dp
internal val FoldChevronHeight = 10.dp
private val FoldChevronStroke = 1.6.dp
