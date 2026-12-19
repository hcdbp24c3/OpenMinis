package com.openminis.app.ui.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R

/**
 * [fork: context ring] Round current-context indicator in the composer,
 * left of Voice/Send. The ring itself is the button — no filled disc and
 * border around it (that double circle read as a grey donut on device).
 * Colour is exactly three bands ([contextRingBand]), at the user's
 * request: green below the offload threshold, yellow from there to the
 * compaction threshold, red at/above it. No breathing red glow — that
 * alarm effect was removed earlier; the colour lives on the ring (and the
 * percent figure) only. Tap opens the token-usage
 * sheet (exact used/window, cap labelling, in/out/cache, compaction).
 *
 * A leaf composable taking only the measured usage, so usage updates (per
 * API call, not per token) never recompose the composer row. Always
 * rendered — an empty track before the first measurement — so the
 * mic/send cluster never shifts when usage first arrives.
 */

/**
 * Fill bands for the ring colour: green / yellow / red at the POLICY's own
 * edges ([contextPressureTier] — the same classification as the hint tier),
 * carried on [ContextUsage] from the instance the guards fire by. No
 * hardcoded percentages: a 1M window turns yellow at its 700K offload line
 * and red at its 800K compact line, a 48K window yellow at its exhaust line
 * and red only at the ceiling. Pure so tests pin boundaries.
 */
internal enum class ContextRingBand { GREEN, YELLOW, RED }

internal fun contextRingBand(
    usedTokens: Int,
    windowTokens: Int,
    offloadThresholdTokens: Int,
    compactThresholdTokens: Int,
): ContextRingBand = when (
    contextPressureTier(usedTokens, windowTokens, offloadThresholdTokens, compactThresholdTokens)
) {
    ContextUsage.Tier.NORMAL -> ContextRingBand.GREEN
    ContextUsage.Tier.WARNING -> ContextRingBand.YELLOW
    ContextUsage.Tier.CRITICAL -> ContextRingBand.RED
}

internal fun contextRingBand(usage: ContextUsage?): ContextRingBand =
    if (usage == null) {
        ContextRingBand.GREEN
    } else {
        contextRingBand(
            usage.usedTokens,
            usage.windowTokens,
            usage.offloadThresholdTokens,
            usage.compactThresholdTokens,
        )
    }

/** The one colour per band, shared by the composer ring and the stats dial. */
internal fun contextRingBandColor(band: ContextRingBand): Color = when (band) {
    ContextRingBand.GREEN -> Color(0xFF34D399)
    ContextRingBand.YELLOW -> Color(0xFFFBBF24)
    ContextRingBand.RED -> Color(0xFFF87171)
}

@Composable
internal fun ContextRingButton(
    usage: ContextUsage?,
    onClick: () -> Unit,
) {
    val target = (usage?.fraction ?: 0.0).coerceIn(0.0, 1.0).toFloat()
    val fraction by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 600),
        label = "contextRingFraction",
    )
    val percent = usage?.displayPercent
    val description = if (percent != null) {
        stringResource(R.string.context_ring_content_description, "$percent%")
    } else {
        stringResource(R.string.context_ring_unknown)
    }
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val bandColor = contextRingBandColor(contextRingBand(usage))
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(36.dp)) {
            val stroke = 3.5.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(
                color = track,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            if (fraction > 0f) {
                drawArc(
                    color = bandColor,
                    startAngle = -90f,
                    sweepAngle = 360f * fraction,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        Text(
            text = buildAnnotatedString {
                if (percent != null) {
                    append("$percent")
                    withStyle(SpanStyle(fontSize = 7.sp)) { append("%") }
                } else {
                    append("–")
                }
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (percent != null) {
                bandColor
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
            },
        )
    }
}
