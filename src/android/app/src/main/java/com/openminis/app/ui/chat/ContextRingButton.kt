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
import androidx.compose.ui.graphics.Brush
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
 * Colour comes from the fill band ([contextRingBand]): mint → teal → blue
 * → violet → amber as the window fills, as a sweep gradient along the arc.
 * No breathing red glow — that alarm effect was removed at the user's
 * request; the colour lives on the ring only. Tap opens the token-usage
 * sheet (exact used/window, cap labelling, in/out/cache, compaction).
 *
 * A leaf composable taking only the measured usage, so usage updates (per
 * API call, not per token) never recompose the composer row. Always
 * rendered — an empty track before the first measurement — so the
 * mic/send cluster never shifts when usage first arrives.
 */

/** Fill bands for the ring colour. Pure so tests can pin the boundaries. */
internal enum class ContextRingBand { LOW, MID, HIGH, VERY_HIGH, FULL }

internal fun contextRingBand(fraction: Double): ContextRingBand = when {
    fraction >= 0.95 -> ContextRingBand.FULL
    fraction >= 0.85 -> ContextRingBand.VERY_HIGH
    fraction >= 0.70 -> ContextRingBand.HIGH
    fraction >= 0.45 -> ContextRingBand.MID
    else -> ContextRingBand.LOW
}

/** Gradient stops (start → end along the arc) per band. */
internal fun contextRingBandColors(band: ContextRingBand): List<Color> = when (band) {
    ContextRingBand.LOW -> listOf(Color(0xFF2EE6A8), Color(0xFF17C3B2))
    ContextRingBand.MID -> listOf(Color(0xFF17C3B2), Color(0xFF2D9CDB))
    ContextRingBand.HIGH -> listOf(Color(0xFF2D9CDB), Color(0xFF7B61FF))
    ContextRingBand.VERY_HIGH -> listOf(Color(0xFF7B61FF), Color(0xFFFF7AC6))
    ContextRingBand.FULL -> listOf(Color(0xFFFF7AC6), Color(0xFFFF9F43))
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
    val colors = contextRingBandColors(contextRingBand(usage?.fraction ?: 0.0))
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
                    brush = Brush.sweepGradient(colors + colors.first()),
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
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f)
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
            },
        )
    }
}
