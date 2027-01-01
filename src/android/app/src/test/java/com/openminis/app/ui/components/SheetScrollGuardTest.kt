package com.openminis.app.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-sheet-drag-overscroll] Dragging the Choose Model sheet down from
 * its content lagged the finger in stiff, ever-heavier steps (field video
 * 2027-01-01): the list's default stretch overscroll is the innermost
 * nested-scroll connection, so at the top of the list it absorbed a growing
 * share of every downward delta before the sheet saw the remainder.
 *
 * The fix is two halves that must stay together: the sheet lists run with
 * `overscrollEffect = null` (full delta reaches the sheet, 1:1 tracking) and
 * this guard still absorbs fling momentum so a flick cannot dismiss the
 * sheet by accident, while a deliberate finger drag passes through.
 */
class SheetScrollGuardTest {

    private val guard = sheetScrollGuardConnection()

    @Test
    fun `fling momentum downward is absorbed so it cannot dismiss the sheet`() {
        val consumed = guard.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(0f, 120f),
            source = NestedScrollSource.SideEffect,
        )
        assertEquals(Offset(0f, 120f), consumed)
    }

    @Test
    fun `a deliberate finger drag downward passes through to the sheet`() {
        val consumed = guard.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(0f, 120f),
            source = NestedScrollSource.UserInput,
        )
        assertEquals(Offset.Zero, consumed)
    }

    @Test
    fun `upward leftovers are never absorbed`() {
        for (source in listOf(NestedScrollSource.UserInput, NestedScrollSource.SideEffect)) {
            val consumed = guard.onPostScroll(
                consumed = Offset.Zero,
                available = Offset(0f, -120f),
                source = source,
            )
            assertEquals("source=$source", Offset.Zero, consumed)
        }
    }

    @Test
    fun `sheet lists run without stretch overscroll so drags track the finger`() {
        // Every ModalBottomSheet whose main content is a LazyColumn: with the
        // default stretch effect the drag-down-from-content gesture lags.
        val sheetLists = listOf(
            "ui/chat/ChatModelPickerSheet.kt",
            "ui/components/UnifiedModelPickerSheet.kt",
            "ui/browser/BrowserDownloadsSheet.kt",
            "ui/browser/BrowserHistorySheet.kt",
            "ui/chat/SpeechLanguagePickerSheet.kt",
            "ui/chat/RetryBadge.kt",
            "ui/chat/MoveToSessionSheet.kt",
            "ui/chat/MessageNavSheet.kt",
            "ui/chat/SubAgentPill.kt",
            "ui/settings/ManageProviderModelsSheet.kt",
            "ui/settings/EnvVarImportSheet.kt",
            "ui/sessions/GroupPickerSheet.kt",
        )
        for (rel in sheetLists) {
            assertTrue(
                "$rel must disable stretch overscroll (see SheetScrollGuard)",
                ProductionSources.read(rel).contains("overscrollEffect = null"),
            )
        }
    }
}
