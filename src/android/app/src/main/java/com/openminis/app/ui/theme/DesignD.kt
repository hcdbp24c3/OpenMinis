package com.openminis.app.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * [T-android-design-d] Design "D" tokens: the calm Standard motion and
 * connected grouped surfaces of direction A, with the tonal squircle
 * avatars / coloured chips of B and the large grouped radius of C.
 * Surfaces read these instead of hard-coding their own radii, durations
 * and avatar colours, so the three screens that carry the design (session
 * list, composer, settings home) stay in step.
 *
 * Colours that mean something in the active theme (composer outline, chip
 * containers) derive from [MaterialTheme.colorScheme], so theme presets
 * and custom palettes keep working. Only the avatar palette is fixed: it
 * is an identity colour per chat, like the category colours before it,
 * and must not shift when the user changes theme.
 */
object DesignD {
    // ── Motion (Standard: calm, no overshoot) ────────────────────────────
    /** Short state changes: chip colour, badge pop, icon morph. */
    const val MotionShortMs = 150

    /** Rows entering/leaving and placement inside a list. */
    const val MotionMediumMs = 250

    /** Pane-level movement (list ↔ chat stays the platform slide). */
    const val MotionLongMs = 350

    /** Material Standard easing: fast out, gentle settle, never bounces. */
    val MotionEasing: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    // ── Shapes ───────────────────────────────────────────────────────────
    /** One connected group: a date bucket, a folder, a settings section. */
    val GroupedRadius = 28.dp
    val GroupedShape = RoundedCornerShape(GroupedRadius)

    /** The composer card: grouped, a step tighter so it reads as a control. */
    val ComposerRadius = 24.dp
    val ComposerShape = RoundedCornerShape(ComposerRadius)

    /** Squircle avatar / settings icon tile. */
    val AvatarRadius = 14.dp
    val AvatarShape = RoundedCornerShape(AvatarRadius)

    /** Smaller icon tile inside settings rows. */
    val IconTileRadius = 10.dp
    val IconTileShape = RoundedCornerShape(IconTileRadius)

    /** Full pill: search field, New chat, chips. */
    val PillShape = RoundedCornerShape(percent = 50)

    // ── Running state ────────────────────────────────────────────────────
    /** The green of the Running badge/dot, readable on both themes. */
    val RunningGreen = Color(0xFF34C759)
    val RunningContainer = Color(0xFF123B22)
    val RunningOnContainer = Color(0xFF5EE38A)

    // ── Composer / chips (theme-derived) ─────────────────────────────────

    /** The thin cyan edge around the frosted composer. */
    val composerOutline: Color
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)

    /** Model chip: the theme's primary container pair. */
    val modelChipContainer: Color
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.primaryContainer
    val modelChipContent: Color
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.onPrimaryContainer

    /** Thinking chip: warm tonal pair, distinct from the model chip. */
    val thinkingChipContainer: Color
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.tertiaryContainer
    val thinkingChipContent: Color
        @Composable @ReadOnlyComposable
        get() = MaterialTheme.colorScheme.onTertiaryContainer

    // ── Avatar palette ───────────────────────────────────────────────────

    /**
     * Deep tonal container + bright letter, one pair per hue. Dark enough
     * that the letter reads on both themes (the tile is its own surface),
     * muted enough to sit in a long list without shouting.
     */
    val AvatarPalette: List<Pair<Color, Color>> = listOf(
        Color(0xFF0E4A5C) to Color(0xFF7FD4EC), // cyan
        Color(0xFF4A2560) to Color(0xFFD3A6F5), // purple
        Color(0xFF14532D) to Color(0xFF86EFAC), // green
        Color(0xFF7C2D12) to Color(0xFFFDBA74), // orange
        Color(0xFF6D1230) to Color(0xFFFDA4AF), // rose
        Color(0xFF2A2E7A) to Color(0xFFA5B4FC), // indigo
        Color(0xFF5C3D0E) to Color(0xFFFCD34D), // amber
        Color(0xFF0F4C4C) to Color(0xFF5EEAD4), // teal
    )

    /**
     * Stable palette index for [seed] (a chat title, falling back to its
     * id). FNV-1a over the UTF-8 bytes: the same seed always lands on the
     * same colour, across process restarts and devices, unlike
     * [String.hashCode] callers that seed from identity.
     */
    fun avatarIndex(seed: String): Int {
        var hash = 0x811C9DC5.toInt()
        for (byte in seed.encodeToByteArray()) {
            hash = hash xor (byte.toInt() and 0xFF)
            hash *= 0x01000193
        }
        return (hash and Int.MAX_VALUE) % AvatarPalette.size
    }

    /** Container/letter colours for [seed]. */
    fun avatarColors(seed: String): Pair<Color, Color> = AvatarPalette[avatarIndex(seed)]

    /**
     * The letter drawn on the avatar: the first letter-or-digit of the
     * title, upper-cased; "?" for a blank or symbol-only title.
     */
    fun avatarInitial(title: String?): String {
        val first = title?.firstOrNull { it.isLetterOrDigit() } ?: return "?"
        return first.uppercaseChar().toString()
    }
}
