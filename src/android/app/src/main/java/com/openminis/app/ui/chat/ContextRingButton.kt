package com.openminis.app.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.ui.theme.ChatColors

/**
 * [fork: context ring] Round current-context indicator in the composer,
 * left of Voice/Send. Neutral at every fill level — no amber/red alarm
 * styling (the old inner glow was removed at the user's request); the
 * figure itself carries the information. Tap opens the token-usage sheet
 * (used/window, in/out/cache, compaction).
 *
 * A leaf composable taking only the measured fraction/percent, so usage
 * updates (per API call, not per token) never recompose the composer row.
 * Always rendered — an empty ring before the first measurement — so the
 * mic/send cluster never shifts when usage first arrives.
 */
@Composable
internal fun ContextRingButton(
    usage: ContextUsage?,
    onClick: () -> Unit,
) {
    val fraction = (usage?.fraction ?: 0.0).coerceIn(0.0, 1.0).toFloat()
    val percent = usage?.percent
    val description = if (percent != null) {
        stringResource(R.string.context_ring_content_description, "$percent%")
    } else {
        stringResource(R.string.context_ring_unknown)
    }
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    val arc = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
    Box(
        modifier = Modifier
            .size(38.dp)
            .background(ChatColors.inputIconBg, CircleShape)
            .border(0.5.dp, ChatColors.inputIconBorder, CircleShape)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(26.dp)) {
            val stroke = 2.5.dp.toPx()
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
                    color = arc,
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
            text = percent?.let { "$it" } ?: "–",
            fontSize = 9.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
        )
    }
}
