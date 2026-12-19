package com.openminis.app.ui.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [fork: stats] Context & usage sheet, restructured after AndroidHarness's
 * ContextPanel: dial card (percent, used/window, free chip, provenance),
 * "What fills the context" stacked breakdown against the whole window,
 * session token tiles, then compaction with its threshold. Numbers come
 * from the same live figure as the composer ring; session tiles sum every
 * persisted per-call usage row. No cost card: OpenMinis has no honest
 * per-model pricing to compute one from.
 */
@Composable
fun TokenUsageSheet(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
) {
    var stats by remember { mutableStateOf<ChatViewModel.SessionTokenStats?>(null) }
    var breakdown by remember { mutableStateOf<ContextBreakdown.Result?>(null) }
    val liveUsage by viewModel.contextUsage.collectAsState()
    val compacting by viewModel.isCompacting.collectAsState()
    val streaming by viewModel.isStreaming.collectAsState()
    // [fork: early compact] Not remember-frozen: a model/group switch while
    // the sheet is open must move the threshold and max-output figures with
    // it. The compact line itself comes from the live usage's policy edges.
    val maxOutput = viewModel.currentModelMaxOutputTokens
    val thinking = remember { viewModel.thinkingInfo() }

    LaunchedEffect(Unit) {
        stats = viewModel.loadSessionTokenStats()
        breakdown = withContext(Dispatchers.Default) { viewModel.contextBreakdown() }
    }

    StandardChatSheet(
        title = stringResource(R.string.token_usage_sheet_title),
        onDismiss = onDismiss,
        heightFraction = 0.85f,
        grouped = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            val s = stats
            val usage = liveUsage
            val window = usage?.windowTokens?.toLong() ?: 0L
            val used = usage?.usedTokens?.toLong() ?: (s?.context?.toLong() ?: 0L)
            val free = (window - used).coerceAtLeast(0)

            // ── Dial card ────────────────────────────────────────────────
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(contentAlignment = Alignment.Center) {
                        Canvas(modifier = Modifier.size(96.dp)) {
                            val stroke = 7.dp.toPx()
                            val inset = stroke / 2f
                            val arcSize = Size(size.width - stroke, size.height - stroke)
                            drawArc(
                                color = Color.White.copy(alpha = 0.10f),
                                startAngle = -90f, sweepAngle = 360f, useCenter = false,
                                topLeft = Offset(inset, inset), size = arcSize,
                                style = Stroke(width = stroke, cap = StrokeCap.Round),
                            )
                            val fraction = (usage?.fraction ?: 0.0).coerceIn(0.0, 1.0).toFloat()
                            if (fraction > 0f) {
                                drawArc(
                                    color = contextRingBandColor(contextRingBand(usage)),
                                    startAngle = -90f, sweepAngle = 360f * fraction, useCenter = false,
                                    topLeft = Offset(inset, inset), size = arcSize,
                                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                                )
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = usage?.let { "${it.displayPercent}%" } ?: "–",
                                fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                                color = if (usage != null) {
                                    contextRingBandColor(contextRingBand(usage))
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = stringResource(R.string.token_usage_context_used),
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (usage != null) {
                                stringResource(
                                    R.string.token_usage_used_of,
                                    TokenCountFormatter.short(used),
                                    TokenCountFormatter.short(window),
                                )
                            } else {
                                stringResource(R.string.token_usage_provenance_pending)
                            },
                            fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (usage != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.token_usage_free_chip, TokenCountFormatter.short(free)),
                                fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(MaterialTheme.colorScheme.secondaryContainer)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(
                                    if (usage.usedIsEstimate) {
                                        R.string.token_usage_provenance_estimate
                                    } else {
                                        R.string.token_usage_provenance_provider
                                    },
                                ),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "${formatExactTokens(used)} / ${formatExactTokens(window)}",
                                fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (usage.isUserCap) {
                                Text(
                                    text = stringResource(R.string.token_usage_context_cap) +
                                        " · " + stringResource(R.string.token_usage_model_window) +
                                        " ${TokenCountFormatter.short(usage.modelWindowTokens.toLong())}",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            maxOutput?.let {
                                Text(
                                    text = stringResource(R.string.token_usage_max_output) +
                                        " ${TokenCountFormatter.short(it.toLong())}",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // ── Breakdown ────────────────────────────────────────────────
            breakdown?.takeIf { it.slices.isNotEmpty() && window > 0 }?.let { bd ->
                Spacer(Modifier.height(12.dp))
                Card {
                    Text(
                        text = stringResource(R.string.token_usage_what_fills),
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color.White.copy(alpha = 0.08f)),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (slice in bd.slices) {
                            val f = slice.fractionOfWindow(window).toFloat()
                            if (f <= 0f) continue
                            Box(
                                modifier = Modifier
                                    .weight(f)
                                    .fillMaxSize()
                                    .background(sliceColor(slice.kind)),
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    for (slice in bd.slices) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier.size(10.dp).clip(CircleShape)
                                    .background(sliceColor(slice.kind)),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(sliceLabel(slice.kind)),
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = TokenCountFormatter.short(slice.tokens),
                                fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = String.format(
                                    java.util.Locale.US, "%.1f%%",
                                    slice.fractionOfWindow(window) * 100,
                                ),
                                fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(52.dp),
                            )
                        }
                    }
                    if (bd.largestToolResults.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.token_usage_largest_tool_results),
                            fontSize = 13.sp, fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        for ((name, tokens) in bd.largestToolResults) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(
                                    text = name, fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = TokenCountFormatter.short(tokens),
                                    fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (bd.prunedToolResults > 0 || bd.duplicateToolResults > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(
                                R.string.token_usage_pruned_tool_results,
                                bd.prunedToolResults, bd.duplicateToolResults,
                            ),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.token_usage_breakdown_footnote),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ── Session tiles ────────────────────────────────────────────
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.token_usage_session_tiles),
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
            )
            val tiles = buildList {
                add(stringResource(R.string.token_usage_fresh_input) to TokenCountFormatter.short(s?.input ?: 0L))
                add(stringResource(R.string.token_usage_cache_read) to TokenCountFormatter.short(s?.cacheRead ?: 0L))
                if ((s?.cacheWrite ?: 0L) > 0) {
                    add(stringResource(R.string.token_usage_cache_write) to TokenCountFormatter.short(s?.cacheWrite ?: 0L))
                }
                add(stringResource(R.string.token_usage_output) to TokenCountFormatter.short(s?.output ?: 0L))
                add(stringResource(R.string.token_usage_requests) to (s?.requests ?: 0).toString())
                add(
                    stringResource(R.string.token_usage_cache_hit_rate) to
                        (s?.cacheHitRate?.let { String.format(java.util.Locale.US, "%.1f%%", it) }
                            ?: stringResource(R.string.token_usage_unavailable)),
                )
                add(
                    stringResource(R.string.token_usage_output_speed) to
                        (s?.outputTokensPerSecond?.let { String.format(java.util.Locale.US, "%.1f tok/s", it) } ?: "—"),
                )
            }
            tiles.chunked(2).forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for ((label, value) in rowTiles) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(20.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(14.dp),
                        ) {
                            Text(
                                text = value, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = label, fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (rowTiles.size == 1) Spacer(Modifier.weight(1f))
                }
            }

            // ── Compaction ───────────────────────────────────────────────
            Spacer(Modifier.height(4.dp))
            Card {
                Text(
                    text = stringResource(R.string.chat_menu_auto_compact),
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                // [fork: early compact] Exact policy line, from the same
                // edges the ring bands use: "Auto-compacts at 800k tokens
                // (80% of window, 184.4k left)" plus the offload line.
                // No compact line (small native tier) says so truthfully
                // and names the exhaust/offload line instead when it has one.
                Text(
                    text = when {
                        usage != null && usage.compactThresholdTokens > 0 -> stringResource(
                            R.string.token_usage_compact_at,
                            TokenCountFormatter.short(usage.compactThresholdTokens.toLong()),
                            formatThresholdPercent(usage.compactThresholdPercent ?: 0.0),
                            TokenCountFormatter.short((usage.tokensUntilCompact ?: 0).toLong()),
                        )
                        usage != null && usage.offloadThresholdTokens > 0 -> stringResource(
                            R.string.token_usage_compact_none_offload_at,
                            TokenCountFormatter.short(usage.offloadThresholdTokens.toLong()),
                        )
                        else -> stringResource(R.string.token_usage_compact_none)
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (usage != null && usage.compactThresholdTokens > 0 && usage.offloadThresholdTokens > 0) {
                    Text(
                        text = stringResource(
                            R.string.token_usage_offload_at,
                            TokenCountFormatter.short(usage.offloadThresholdTokens.toLong()),
                        ),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                val enabled = !compacting && !streaming
                Text(
                    text = when {
                        streaming -> stringResource(R.string.token_usage_compact_streaming)
                        else -> stringResource(R.string.chat_compact_above_confirm)
                    },
                    fontSize = 15.sp, fontWeight = FontWeight.Medium,
                    color = if (enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    },
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = enabled) {
                            viewModel.runCompactNow()
                            onDismiss()
                        }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                )
                Text(
                    text = stringResource(R.string.slash_compact_subtitle),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // ── Thinking (compact, last) ─────────────────────────────────
            thinking?.let { t ->
                Spacer(Modifier.height(12.dp))
                Card {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(R.string.token_usage_section_thinking),
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = buildString {
                                append(
                                    if (t.enabled) {
                                        stringResource(R.string.common_on)
                                    } else {
                                        stringResource(R.string.common_off)
                                    },
                                )
                                if (t.enabled) append(" · ").append(t.level)
                            },
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(16.dp),
    ) { content() }
}

private fun sliceColor(kind: ContextBreakdown.Kind): Color = when (kind) {
    ContextBreakdown.Kind.SYSTEM -> Color(0xFF7B61FF)
    ContextBreakdown.Kind.TOOLS -> Color(0xFFFF9F43)
    ContextBreakdown.Kind.USER -> Color(0xFF2D9CDB)
    ContextBreakdown.Kind.ASSISTANT -> Color(0xFF2EE6A8)
    ContextBreakdown.Kind.TOOL_CALLS -> Color(0xFF17C3B2)
    ContextBreakdown.Kind.TOOL_RESULTS -> Color(0xFFFF7AC6)
    ContextBreakdown.Kind.IMAGES -> Color(0xFFFFD166)
    ContextBreakdown.Kind.REASONING -> Color(0xFF9B8CFF)
    ContextBreakdown.Kind.FREE -> Color.White.copy(alpha = 0.08f)
}

private fun sliceLabel(kind: ContextBreakdown.Kind): Int = when (kind) {
    ContextBreakdown.Kind.SYSTEM -> R.string.token_usage_slice_system
    ContextBreakdown.Kind.TOOLS -> R.string.token_usage_slice_tools
    ContextBreakdown.Kind.USER -> R.string.token_usage_slice_user
    ContextBreakdown.Kind.ASSISTANT -> R.string.token_usage_slice_assistant
    ContextBreakdown.Kind.TOOL_CALLS -> R.string.token_usage_slice_tool_calls
    ContextBreakdown.Kind.TOOL_RESULTS -> R.string.token_usage_slice_tool_results
    ContextBreakdown.Kind.IMAGES -> R.string.token_usage_slice_images
    ContextBreakdown.Kind.REASONING -> R.string.token_usage_slice_reasoning
    ContextBreakdown.Kind.FREE -> R.string.token_usage_slice_free
}

private fun formatExactTokens(n: Long): String =
    String.format(java.util.Locale.US, "%,d", n)

/** "80%" for a whole percent, "77.2%" otherwise — the caption's exact share. */
internal fun formatThresholdPercent(percent: Double): String =
    if (percent % 1.0 == 0.0) {
        "${percent.toInt()}%"
    } else {
        String.format(java.util.Locale.US, "%.1f%%", percent)
    }
