package com.openminis.app.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.ui.components.rememberDecorativeTick
import com.openminis.app.ui.components.decorativePhase
import com.openminis.app.ui.components.decorativePingPong
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember

/**
 * [T-android-context-usage-hint] Rendering for the context-usage line and the
 * composer's inner glow.
 *
 * Split from [ContextUsageHint]'s pure model so the decision logic stays
 * JVM-testable; everything here needs a Composable scope or a theme colour and
 * is therefore verified on device rather than in unit tests.
 */

/**
 * Tier colours.
 *
 * Deliberately restrained, per the spec: this line appears while the user is
 * mid-task, and a saturated warning colour on the composer reads as an error
 * they must act on. Amber/red at reduced alpha says "worth knowing" without
 * hijacking attention. The two tiers are also distinguishable by the FIGURE
 * itself, so colour is reinforcement rather than the only signal — which is
 * what keeps this usable for a red/green colour-blind user.
 */
internal object ContextUsageColors {

    /** Number-segment colour inside the placeholder line. */
    @Composable
    fun textHighlight(tier: ContextUsage.Tier): Color = when (tier) {
        ContextUsage.Tier.NORMAL -> Color.Unspecified
        // Muted to sit in the PLACEHOLDER's register rather than shouting over
        // it. The surrounding label renders at onSurface alpha 0.25, so a
        // near-opaque saturated figure next to it read as an error badge
        // pasted onto a hint. These are desaturated toward the body text and
        // dropped to 0.55 alpha: still clearly amber/red, and still the
        // brightest thing on the line, but now the same VISUAL WEIGHT as the
        // text it is part of. Colour stays the reinforcement, never the only
        // signal — the figure itself carries the meaning.
        ContextUsage.Tier.WARNING -> androidx.compose.material3.MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        ContextUsage.Tier.CRITICAL -> androidx.compose.material3.MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
    }

}

/**
 * The full localized line with its number segments highlighted.
 *
 * Built by locating [ContextUsageHint.highlights] inside the RESOLVED string
 * rather than by concatenating coloured pieces: the resource carries
 * `%1$s`/`%2$s` and a translation is free to reorder or re-word around them,
 * so the only reliable way to colour the numbers is to find them after
 * formatting. A segment that cannot be found is simply left unstyled, so a
 * translation that alters the digits degrades to a plain line instead of
 * throwing.
 */
@Composable
internal fun contextUsageAnnotatedText(hint: ContextUsageHint): AnnotatedString {
    val percent = hint.highlights.getOrNull(0) ?: ""
    val size = hint.highlights.getOrNull(1) ?: ""
    val context = stringResource(R.string.chat_context_usage_hint, percent, size)
    // [T-quota-composer-hint] The quota segment follows the context figures.
    val full = hint.quotaText?.let { "$context · $it" } ?: context
    val highlight = ContextUsageColors.textHighlight(hint.tier)
    val quotaHighlight = ContextUsageColors.textHighlight(hint.quotaTier)
    return buildAnnotatedString {
        append(full)
        for (segment in hint.highlights) {
            if (segment.isEmpty()) continue
            val start = context.indexOf(segment)
            if (start < 0) continue
            addStyle(
                SpanStyle(color = highlight, fontWeight = FontWeight.Medium),
                start,
                start + segment.length,
            )
        }
        // Tinted by the quota's own tier; a normal quota stays plain text.
        val q = hint.quotaHighlight
        if (!q.isNullOrEmpty() && hint.quotaTier != ContextUsage.Tier.NORMAL) {
            val start = full.indexOf(q, startIndex = context.length)
            if (start >= 0) {
                addStyle(SpanStyle(color = quotaHighlight, fontWeight = FontWeight.Medium), start, start + q.length)
            }
        }
    }
}
