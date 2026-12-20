package com.openminis.app.ui.theme

import android.content.Context
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [batch2-theme] Theme presets and a custom palette, native and local.
 *
 * One design-token source: a [DesignTokens] set (13 semantic colours) is the
 * only input, and both the Material3 colour scheme (Theme.kt) and the chat
 * palette ([chatPaletteFor]) are derived from it, so a preset can never tint
 * the settings screens one way and the chat another. The default preset's
 * tokens are the colours the app already shipped; the others are complete
 * light+dark pairs. A custom palette lets the user pick the four colours
 * that carry a theme (primary / background / surface / text) as hex; the
 * rest is derived, and the dark variant is derived from the same picks.
 *
 * Storage is the existing appearance prefs file, so MainActivity's pref
 * listener re-themes the app the moment a preset is tapped. Nothing leaves
 * the device.
 */
object ThemePresets {
    const val KEY_PRESET = "theme_preset"
    const val KEY_CUSTOM_PRIMARY = "theme_custom_primary"
    const val KEY_CUSTOM_BACKGROUND = "theme_custom_background"
    const val KEY_CUSTOM_SURFACE = "theme_custom_surface"
    const val KEY_CUSTOM_TEXT = "theme_custom_text"
    const val CUSTOM_ID = "custom"
    const val DEFAULT_ID = "default"

    /** Semantic colours as ARGB. The single source both palettes derive from. */
    data class DesignTokens(
        val primary: Long,
        val onPrimary: Long,
        val background: Long,
        val surface: Long,
        val surfaceElevated: Long,
        val text: Long,
        val secondaryText: Long,
        val outline: Long,
        val userBubble: Long,
        val codeBg: Long,
        val codeText: Long,
        val link: Long,
        val fab: Long,
    )

    data class Preset(val id: String, val light: DesignTokens, val dark: DesignTokens)

    private fun tokens(
        primary: Long, onPrimary: Long, background: Long, surface: Long, elevated: Long,
        text: Long, secondary: Long, outline: Long, bubble: Long,
        codeBg: Long, codeText: Long, link: Long, fab: Long,
    ) = DesignTokens(primary, onPrimary, background, surface, elevated, text, secondary,
        outline, bubble, codeBg, codeText, link, fab)

    val PRESETS: List<Preset> = listOf(
        Preset(
            DEFAULT_ID,
            light = tokens(0xFF528AD2, 0xFFFFFFFF, 0xFFF2F2F7, 0xFFFFFFFF, 0xFFF7F7FA,
                0xFF171D1C, 0xFF3F4947, 0xFFD1D1D6, 0xFFE9E9EF,
                0xFF000000, 0xFF34C759, 0xFF007AFF, 0xFFB7AF96),
            dark = tokens(0xFF6A94CE, 0xFF003737, 0xFF000000, 0xFF1C1C1E, 0xFF2C2C2E,
                0xFFDEE4E2, 0xFFBEC9C6, 0xFF38383A, 0xFF2F3A5C,
                0xFF262626, 0xFF8CF38C, 0xFF0A84FF, 0xFF504C42),
        ),
        Preset(
            "ocean",
            light = tokens(0xFF0E7C86, 0xFFFFFFFF, 0xFFEAF4F5, 0xFFFFFFFF, 0xFFF2FAFA,
                0xFF0C2426, 0xFF3D5A5E, 0xFFBFD9DB, 0xFFD7ECEE,
                0xFF062A2E, 0xFF4ADE80, 0xFF0E7C86, 0xFF7FB5B0),
            dark = tokens(0xFF3FB6C4, 0xFF00333A, 0xFF04181B, 0xFF0C272B, 0xFF14353A,
                0xFFD9F0F2, 0xFFA8C8CC, 0xFF274A4F, 0xFF14424A,
                0xFF0A2023, 0xFF6EE7A8, 0xFF3FB6C4, 0xFF2A4A4E),
        ),
        Preset(
            "forest",
            light = tokens(0xFF3E7C4F, 0xFFFFFFFF, 0xFFEFF5EE, 0xFFFFFFFF, 0xFFF5FAF4,
                0xFF16241A, 0xFF45584A, 0xFFC4D6C6, 0xFFDCEBDD,
                0xFF10241A, 0xFF7EE2A0, 0xFF2F7D4F, 0xFF9DB89A),
            dark = tokens(0xFF6FBF87, 0xFF0A2E18, 0xFF07130B, 0xFF12241A, 0xFF1B3324,
                0xFFDEF2E2, 0xFFAAC8B2, 0xFF2A4634, 0xFF1E4028,
                0xFF0D1F14, 0xFF8CF3AC, 0xFF6FBF87, 0xFF33473A),
        ),
        Preset(
            "sunset",
            light = tokens(0xFFD96C33, 0xFFFFFFFF, 0xFFFBF1EA, 0xFFFFFFFF, 0xFFFFF7F0,
                0xFF2A1A12, 0xFF6B4A3A, 0xFFE8CDBB, 0xFFF7DFCE,
                0xFF2E1508, 0xFFFFB37E, 0xFFC2571B, 0xFFD9A679),
            dark = tokens(0xFFFF9E64, 0xFF3A1A05, 0xFF180B05, 0xFF2A170D, 0xFF3A2113,
                0xFFFBE9DC, 0xFFD8B49C, 0xFF54341F, 0xFF4A2812,
                0xFF221106, 0xFFFFC08F, 0xFFFF9E64, 0xFF5C3D2A),
        ),
        Preset(
            "mono",
            light = tokens(0xFF333333, 0xFFFFFFFF, 0xFFF4F4F4, 0xFFFFFFFF, 0xFFFAFAFA,
                0xFF111111, 0xFF555555, 0xFFCCCCCC, 0xFFE4E4E4,
                0xFF111111, 0xFFF2F2F2, 0xFF111111, 0xFF8A8A8A),
            dark = tokens(0xFFE8E8E8, 0xFF111111, 0xFF000000, 0xFF1A1A1A, 0xFF262626,
                0xFFF2F2F2, 0xFFBBBBBB, 0xFF3A3A3A, 0xFF333333,
                0xFF1A1A1A, 0xFFF2F2F2, 0xFFFFFFFF, 0xFF4A4A4A),
        ),
    )

    fun preset(id: String?): Preset = PRESETS.firstOrNull { it.id == id } ?: PRESETS[0]

    // ------------------------------------------------------------------ pure

    /** `#RGB`, `#RRGGBB` or `#AARRGGBB` → ARGB; null when not a colour. */
    fun parseHex(raw: String): Long? {
        val t = raw.trim().removePrefix("#")
        if (t.isEmpty() || t.any { it !in "0123456789abcdefABCDEF" }) return null
        return when (t.length) {
            3 -> {
                val r = t[0].digitToInt(16); val g = t[1].digitToInt(16); val b = t[2].digitToInt(16)
                0xFF000000L or ((r * 17).toLong() shl 16) or ((g * 17).toLong() shl 8) or (b * 17).toLong()
            }
            6 -> 0xFF000000L or t.toLong(16)
            8 -> t.toLong(16)
            else -> null
        }
    }

    fun toHex(argb: Long): String = "#%06X".format(argb and 0xFFFFFF)

    /** [a] blended toward [b] by [fraction] (0 = a, 1 = b), per channel. */
    fun blend(a: Long, b: Long, fraction: Double): Long {
        val f = fraction.coerceIn(0.0, 1.0)
        fun channel(shift: Int): Long {
            val ca = (a shr shift) and 0xFF
            val cb = (b shr shift) and 0xFF
            return (ca + (cb - ca) * f).toLong().coerceIn(0, 255)
        }
        return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /** Relative luminance 0..1 (sRGB, gamma-naive — enough for a contrast pick). */
    fun luminance(argb: Long): Double {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /** Black or white, whichever reads on [argb]. */
    fun onColor(argb: Long): Long = if (luminance(argb) > 0.55) 0xFF111111 else 0xFFFFFFFF

    /** WCAG contrast ratio between two ARGB colours (1.0 = identical). */
    fun contrastRatio(a: Long, b: Long): Double {
        fun lin(argb: Long): Double {
            fun channel(shift: Int): Double {
                val c = ((argb shr shift) and 0xFF) / 255.0
                return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }
        val la = lin(a)
        val lb = lin(b)
        val (hi, lo) = if (la >= lb) la to lb else lb to la
        return (hi + 0.05) / (lo + 0.05)
    }

    /**
     * [audit-p1] [fg] adjusted until it reads on [bg] at [minRatio], by
     * blending toward whichever of black/white can reach the ratio. A
     * custom palette with text ≈ background used to make the whole app
     * unreadable, settings included, with no way back but guessing.
     */
    fun ensureContrast(fg: Long, bg: Long, minRatio: Double = 4.5): Long {
        if (contrastRatio(fg, bg) >= minRatio) return fg
        val towardBlack = contrastRatio(0xFF000000, bg) >= contrastRatio(0xFFFFFFFF, bg)
        val end = if (towardBlack) 0xFF000000 else 0xFFFFFFFF
        var lo = 0.0
        var hi = 1.0
        repeat(24) {
            val mid = (lo + hi) / 2
            if (contrastRatio(blend(fg, end, mid), bg) >= minRatio) hi = mid else lo = mid
        }
        return blend(fg, end, hi)
    }

    /**
     * A full token set from the four colours the user picks. The dark variant
     * is the same hues pulled toward black with light text, so one custom
     * palette works in both modes.
     */
    fun customTokens(primary: Long, background: Long, surface: Long, text: Long, dark: Boolean): DesignTokens {
        // [audit-p1] Contrast guard: text must read on both background and
        // surface, primary/link must read on background. The picks are
        // honoured as far as readability allows, never past it.
        val safeText = ensureContrast(ensureContrast(text, background), surface)
        val safePrimary = ensureContrast(primary, background, minRatio = 3.0)
        return if (!dark) {
            DesignTokens(
                primary = safePrimary,
                onPrimary = onColor(safePrimary),
                background = background,
                surface = surface,
                surfaceElevated = blend(surface, background, 0.35),
                text = safeText,
                secondaryText = ensureContrast(blend(safeText, background, 0.35), background, minRatio = 3.0),
                outline = blend(safeText, background, 0.78),
                userBubble = blend(safePrimary, surface, 0.82),
                codeBg = blend(safeText, 0xFF000000, 0.25),
                codeText = ensureContrast(
                    blend(safePrimary, 0xFFFFFFFF, 0.45),
                    blend(safeText, 0xFF000000, 0.25),
                    minRatio = 3.0,
                ),
                link = ensureContrast(safePrimary, surface, minRatio = 3.0),
                fab = blend(safePrimary, background, 0.45),
            )
        } else {
            val bg = blend(background, 0xFF000000, 0.93)
            val surf = blend(surface, 0xFF000000, 0.86)
            val darkText = ensureContrast(
                ensureContrast(blend(text, 0xFFFFFFFF, 0.88), bg), surf,
            )
            val darkPrimary = ensureContrast(
                blend(primary, 0xFFFFFFFF, 0.22), bg, minRatio = 3.0,
            )
            DesignTokens(
                primary = darkPrimary,
                onPrimary = onColor(darkPrimary),
                background = bg,
                surface = surf,
                surfaceElevated = blend(surf, 0xFFFFFFFF, 0.10),
                text = darkText,
                secondaryText = ensureContrast(blend(darkText, bg, 0.35), bg, minRatio = 3.0),
                outline = blend(darkText, bg, 0.72),
                userBubble = blend(primary, surf, 0.55),
                codeBg = blend(surf, 0xFF000000, 0.35),
                codeText = blend(primary, 0xFFFFFFFF, 0.55),
                link = darkPrimary,
                fab = blend(primary, bg, 0.55),
            )
        }
    }

    /** The chat palette derived from [tokens] — same source as the scheme. */
    fun chatPaletteFor(tokens: DesignTokens, dark: Boolean): ChatPalette {
        // [audit-p1] The default preset must reproduce the shipped palette
        // exactly; deriving it shifted text/inline-code/tool colours.
        val shipped = preset(DEFAULT_ID).let { if (dark) it.dark else it.light }
        if (tokens == shipped) return if (dark) DarkChatPalette else LightChatPalette
        fun c(argb: Long) = Color(argb)
        fun alpha(argb: Long, a: Double) = Color((argb and 0xFFFFFF) or ((a * 255).toLong() shl 24))
        val chatBg = if (dark) tokens.background else tokens.surface
        val secondaryBg = if (dark) tokens.surfaceElevated else tokens.background
        return ChatPalette(
            isDark = dark,
            background = c(chatBg),
            secondaryBg = c(secondaryBg),
            inputBg = c(if (dark) tokens.surfaceElevated else tokens.surface),
            inputIconBg = c(secondaryBg),
            inputIconBorder = if (dark) c(tokens.outline) else Color.Transparent,
            inputBorder = alpha(tokens.text, 0.30),
            primaryText = c(tokens.text),
            secondaryText = alpha(tokens.text, 0.60),
            tertiaryText = alpha(tokens.text, 0.30),
            disabledText = alpha(tokens.text, 0.18),
            userBubble = c(tokens.userBubble),
            toolBg = c(if (dark) blend(tokens.surfaceElevated, tokens.text, 0.08) else tokens.background),
            toolBorder = alpha(tokens.text, if (dark) 0.25 else 0.08),
            toolCapsuleBg = c(secondaryBg),
            separator = alpha(tokens.text, if (dark) 0.60 else 0.30),
            sendButton = c(tokens.text),
            sendButtonDisabled = alpha(tokens.text, 0.18),
            codeBlockBg = c(tokens.codeBg),
            codeBlockText = c(tokens.codeText),
            inlineCodeBg = c(if (dark) blend(tokens.surfaceElevated, tokens.text, 0.06) else tokens.background),
            inlineCodeText = c(blend(tokens.primary, tokens.text, 0.15)),
            link = c(tokens.link),
            blockquoteBar = alpha(tokens.primary, 0.50),
            thinking = c(tokens.link),
            warningBg = alpha(tokens.primary, 0.08),
            warningText = alpha(tokens.text, 0.45),
            tableBorder = if (dark) c(tokens.outline) else alpha(tokens.text, 0.12),
            inputShadow = if (dark) alpha(0xFF000000, 0.50) else Color.Transparent,
            toastBg = alpha(tokens.link, 0.18),
            thumbnailBorder = alpha(tokens.text, 0.20),
            sheetHeaderBg = c(if (dark) tokens.surfaceElevated else tokens.surface),
            sheetHeaderBorder = alpha(tokens.text, if (dark) 0.20 else 0.10),
            fabAccent = c(tokens.fab),
        )
    }

    // --------------------------------------------------------------- storage

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(
            com.openminis.app.ui.settings.PREF_APPEARANCE, Context.MODE_PRIVATE,
        )

    fun selectedId(context: Context): String = try {
        prefs(context).getString(KEY_PRESET, DEFAULT_ID) ?: DEFAULT_ID
    } catch (_: Exception) {
        DEFAULT_ID
    }

    fun select(context: Context, id: String) {
        try {
            prefs(context).edit().putString(KEY_PRESET, id).apply()
        } catch (_: Exception) {
        }
        _version.value = _version.value + 1
    }

    /** The four custom picks, falling back to the default preset's light set. */
    fun customPicks(context: Context): LongArray {
        val d = PRESETS[0].light
        fun read(key: String, fallback: Long): Long = try {
            prefs(context).getString(key, null)?.let { parseHex(it) } ?: fallback
        } catch (_: Exception) {
            fallback
        }
        return longArrayOf(
            read(KEY_CUSTOM_PRIMARY, d.primary),
            read(KEY_CUSTOM_BACKGROUND, d.background),
            read(KEY_CUSTOM_SURFACE, d.surface),
            read(KEY_CUSTOM_TEXT, d.text),
        )
    }

    fun setCustomPick(context: Context, key: String, argb: Long) {
        try {
            prefs(context).edit().putString(key, toHex(argb)).apply()
        } catch (_: Exception) {
        }
        _version.value = _version.value + 1
    }

    /** Tokens in force for [dark] right now. */
    fun tokensFor(context: Context, dark: Boolean): DesignTokens {
        val id = selectedId(context)
        return if (id == CUSTOM_ID) {
            val picks = customPicks(context)
            customTokens(picks[0], picks[1], picks[2], picks[3], dark)
        } else {
            val p = preset(id)
            if (dark) p.dark else p.light
        }
    }
}
