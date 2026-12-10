package com.openminis.app.ui.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openminis.app.agent.UnifiedDiff
import com.openminis.app.ui.chat.share.ChatShareDialogSystemBars

/**
 * [T-coding-m10-diff] What "Review changes" and the Git screen share: the
 * full-screen frame with its top bar, the buttons, and the diff itself — a file
 * header and numbered, tinted lines that live in the caller's own LazyColumn.
 */

private val DiffFontSize = 11.sp
private val GutterFontSize = 10.sp

/** A non-wrapped line longer than this is cut on screen; the wrap toggle shows (much) more. */
private const val LINE_CHARS_NOWRAP = 1_000
private const val LINE_CHARS_WRAP = 8_000

/** Colours for a diff, derived from the theme so they read in light and in dark. */
internal class DiffPalette(
    val addBg: Color,
    val removeBg: Color,
    val addFg: Color,
    val removeFg: Color,
    val hunkBg: Color,
    val hunkFg: Color,
    val gutter: Color,
    val text: Color,
    val muted: Color,
    val divider: Color,
)

@Composable
internal fun rememberDiffPalette(): DiffPalette {
    val scheme = MaterialTheme.colorScheme
    val surface = scheme.surface
    val onSurface = scheme.onSurface
    return remember(surface, onSurface) {
        val dark = surface.luminance() < 0.5f
        // The accents are tuned for dark surfaces; on a light one the same hue
        // needs a darker text shade, while the row tint stays a wash of the accent.
        val add = if (dark) ChangesAccent else Color(0xFF1A7F37)
        val remove = if (dark) Color(0xFFFF453A) else Color(0xFFCF222E)
        DiffPalette(
            addBg = ChangesAccent.copy(alpha = if (dark) 0.18f else 0.16f),
            removeBg = Color(0xFFFF453A).copy(alpha = if (dark) 0.20f else 0.14f),
            addFg = add,
            removeFg = remove,
            hunkBg = PlanAccent.copy(alpha = if (dark) 0.16f else 0.10f),
            hunkFg = if (dark) PlanAccent else Color(0xFF5B49C9),
            gutter = onSurface.copy(alpha = 0.42f),
            text = onSurface.copy(alpha = 0.92f),
            muted = onSurface.copy(alpha = 0.6f),
            divider = onSurface.copy(alpha = 0.12f),
        )
    }
}

/** The width of one monospace cell at the diff's font size. */
@Composable
internal fun rememberDiffCellWidth(): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(measurer, density) {
        val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = DiffFontSize)
        val px = try {
            measurer.measure("0000000000", style).size.width / 10f
        } catch (_: Exception) {
            0f
        }
        with(density) { if (px > 0f) px.toDp() else 6.6.dp }
    }
}

// ------------------------------------------------------------------ frame

/**
 * A full-screen dialog with its own top bar. Full-screen rather than a bottom
 * sheet: these screens hold a long scrolling diff and text fields, and a sheet
 * fights both the scroll and the keyboard. [onBack] turns the system back
 * gesture and the leading arrow into "one step back" instead of closing.
 */
@Composable
internal fun CodingPanelFrame(
    title: String,
    subtitle: String,
    working: Boolean,
    onRefresh: (() -> Unit)?,
    onBack: (() -> Unit)?,
    onClose: () -> Unit,
    titleTrailing: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = { if (onBack != null) onBack() else onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        ChatShareDialogSystemBars()
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                val onSurface = MaterialTheme.colorScheme.onSurface
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = if (onBack != null) 4.dp else 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = onSurface)
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            color = onSurface,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (subtitle.isNotEmpty()) {
                            // The end of a path is the part that tells projects apart.
                            Text(
                                text = subtitle,
                                color = onSurface.copy(alpha = 0.6f),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.StartEllipsis,
                            )
                        }
                    }
                    titleTrailing()
                    if (onRefresh != null) {
                        IconButton(onClick = onRefresh, enabled = !working) {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = "Refresh",
                                tint = onSurface.copy(alpha = if (working) 0.3f else 0.8f),
                            )
                        }
                    }
                    IconButton(onClick = onClose) {
                        Icon(Icons.Filled.Close, contentDescription = "Close", tint = onSurface.copy(alpha = 0.8f))
                    }
                }
                if (working) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    HorizontalDivider(color = onSurface.copy(alpha = 0.12f))
                }
                content()
            }
        }
    }
}

/** The small outlined button both screens use. */
@Composable
internal fun PanelButton(
    text: String,
    accent: Color,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val tint = if (enabled) accent else accent.copy(alpha = 0.35f)
    Text(
        text = text,
        modifier = modifier
            .clip(shape)
            .background(tint.copy(alpha = 0.08f))
            .border(0.8.dp, tint.copy(alpha = 0.4f), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        color = tint,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** A centred message for the loading, empty and error states. */
@Composable
internal fun PanelMessage(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        if (loading) CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
        Text(
            text = title,
            color = onSurface,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        if (body.isNotEmpty()) {
            Text(
                text = body,
                color = onSurface.copy(alpha = 0.65f),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) action()
    }
}

/** One line of notice inside a list: "diff truncated", "loading this file…". */
@Composable
internal fun PanelNotice(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        color = color,
        fontSize = 12.sp,
    )
}

// ------------------------------------------------------------------- diff

/** "+12 −4" in the diff's own green and red. Draws nothing for 0 / 0. */
@Composable
internal fun DiffCounts(added: Int, removed: Int, palette: DiffPalette) {
    if (added > 0) {
        Text(
            text = "+$added",
            color = palette.addFg,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
    if (removed > 0) {
        Text(
            text = "−$removed",
            modifier = Modifier.padding(start = if (added > 0) 6.dp else 0.dp),
            color = palette.removeFg,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/** The colour behind a one-letter status badge (A, M, D, R, C, B, U, ?). */
internal fun diffBadgeColor(letter: String, palette: DiffPalette): Color = when (letter) {
    "A", "?" -> palette.addFg
    "D" -> palette.removeFg
    "R", "C" -> palette.hunkFg
    "U" -> GitAccent
    else -> palette.muted
}

@Composable
internal fun DiffBadge(letter: String, description: String, palette: DiffPalette) {
    val color = diffBadgeColor(letter, palette)
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(shape)
            .background(color.copy(alpha = 0.14f))
            .border(0.8.dp, color.copy(alpha = 0.45f), shape)
            // The letter alone says little to a screen reader.
            .clearAndSetSemantics { if (description.isNotEmpty()) contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = letter,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
    }
}

/**
 * The header of one file: chevron, badge, path, counts, then whatever the
 * screen adds ([leading] before the chevron, [trailing] after the counts).
 * Tapping the row opens or closes the file's diff.
 */
@Composable
internal fun DiffFileHeader(
    path: String,
    badge: String,
    badgeDescription: String,
    added: Int,
    removed: Int,
    expanded: Boolean,
    palette: DiffPalette,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable RowScope.() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClickLabel = if (expanded) "Collapse $path" else "Expand $path", onClick = onToggle)
            .padding(start = if (leading != null) 4.dp else 12.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) leading()
        Icon(
            imageVector = if (expanded) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = palette.muted,
        )
        Box(modifier = Modifier.padding(horizontal = 6.dp)) { DiffBadge(badge, badgeDescription, palette) }
        // Start ellipsis: the file name at the end of the path stays readable.
        Text(
            text = path,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            color = palette.text,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis,
        )
        DiffCounts(added, removed, palette)
        if (trailing != null) trailing()
    }
}

/**
 * The rows of one file's diff, added to the caller's LazyColumn. Rows are
 * keyed by position within the file ([keyPrefix] must be unique per file), so
 * a long patch only ever composes what is on screen.
 *
 * Without [wrap] every row scrolls sideways together through [scroll]; all
 * rows are given the same content width so they share one scroll range.
 */
internal fun LazyListScope.diffRows(
    keyPrefix: String,
    file: UnifiedDiff.FileDiff,
    wrap: Boolean,
    palette: DiffPalette,
    cell: Dp,
    scroll: ScrollState,
) {
    val rows = file.rows
    val digits = maxOf(2, file.maxLineNo.toString().length)
    val gutterWidth = cell * (digits + 1)
    val contentWidth = cell * (file.maxColumns + 2)
    items(
        count = rows.size,
        key = { index -> "$keyPrefix#$index" },
        contentType = { index -> rows[index].kind },
    ) { index ->
        DiffLineRow(rows[index], gutterWidth, contentWidth, wrap, palette, cell, scroll)
    }
}

@Composable
private fun DiffLineRow(
    line: UnifiedDiff.Line,
    gutterWidth: Dp,
    contentWidth: Dp,
    wrap: Boolean,
    palette: DiffPalette,
    cell: Dp,
    scroll: ScrollState,
) {
    when (line.kind) {
        UnifiedDiff.Kind.HUNK -> Text(
            text = line.text,
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.hunkBg)
                .padding(horizontal = 12.dp, vertical = 3.dp),
            color = palette.hunkFg,
            fontFamily = FontFamily.Monospace,
            fontSize = DiffFontSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        UnifiedDiff.Kind.NOTE -> Text(
            text = line.text.removePrefix("\\ "),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 3.dp),
            color = palette.muted,
            fontSize = DiffFontSize,
            fontStyle = FontStyle.Italic,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        else -> {
            val added = line.kind == UnifiedDiff.Kind.ADD
            val removed = line.kind == UnifiedDiff.Kind.REMOVE
            val background = if (added) palette.addBg else if (removed) palette.removeBg else Color.Transparent
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(background),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = if (line.oldNo > 0) line.oldNo.toString() else "",
                    modifier = Modifier.width(gutterWidth),
                    color = palette.gutter,
                    fontFamily = FontFamily.Monospace,
                    fontSize = GutterFontSize,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                )
                Text(
                    text = if (line.newNo > 0) line.newNo.toString() else "",
                    modifier = Modifier.width(gutterWidth),
                    color = palette.gutter,
                    fontFamily = FontFamily.Monospace,
                    fontSize = GutterFontSize,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                )
                Text(
                    text = if (added) "+" else if (removed) "−" else " ",
                    modifier = Modifier.width(cell * 2.5f),
                    color = if (added) palette.addFg else palette.removeFg,
                    fontFamily = FontFamily.Monospace,
                    fontSize = DiffFontSize,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
                if (wrap) {
                    Text(
                        text = if (line.text.length > LINE_CHARS_WRAP) line.text.take(LINE_CHARS_WRAP) + "…" else line.text,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                        color = palette.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = DiffFontSize,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(scroll),
                    ) {
                        Text(
                            text = if (line.text.length > LINE_CHARS_NOWRAP) line.text.take(LINE_CHARS_NOWRAP) + "…" else line.text,
                            modifier = Modifier.width(contentWidth),
                            color = palette.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = DiffFontSize,
                            softWrap = false,
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                        )
                    }
                }
            }
        }
    }
}
