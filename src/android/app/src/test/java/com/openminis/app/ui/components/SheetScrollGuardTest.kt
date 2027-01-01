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
            // Behind the StandardChatSheet wrapper / nested in a
            // verticalScroll column — missed by the first sweep.
            "ui/chat/SessionMemorySheet.kt",
            "ui/browser/BrowserSettingsSheet.kt",
        )
        for (rel in sheetLists) {
            assertTrue(
                "$rel must disable stretch overscroll (see SheetScrollGuard)",
                ProductionSources.read(rel).contains("overscrollEffect = null"),
            )
        }
    }

    @Test
    fun `no bottom sheet lazy list keeps stretch overscroll`() {
        // Whole-tree sweep so a new sheet (direct ModalBottomSheet or via
        // the StandardChatSheet wrapper) cannot reintroduce the lag: any
        // file that hosts a sheet and a LazyColumn must disable overscroll
        // on every LazyColumn, unless allowlisted below because its lazy
        // lists live outside the sheet (full-screen content or dialogs,
        // where stretch overscroll is wanted / harmless).
        val allowlist = mapOf(
            // Chat transcript + pickers are full-screen; the sheet in this
            // file (ThinkingLevelSheet) is a plain Column.
            "ui/chat/ChatScreen.kt" to "full-screen lists, sheet is a Column",
            // Session list is the full-screen home list; Edit Session
            // sheet is a plain Column.
            "ui/sessions/SessionListScreen.kt" to "full-screen list, sheet is a Column",
            // File preview lists are full-screen; the editor sheet is a
            // text field.
            "ui/sandbox/FilePreviewScreen.kt" to "full-screen lists, sheet is a text field",
            // Lazy lists are inside AlertDialogs; the thinking sheet is a
            // plain Column.
            "ui/scheduled/ScheduledTaskEditScreen.kt" to "dialog lists, sheet is a Column",
            // Mount list is the full-screen settings list; AddMountSheet
            // has no lazy list.
            "ui/settings/MountedFoldersScreen.kt" to "full-screen list",
            // Lazy list is the full-screen skill file viewer; the sheets
            // have no lazy list.
            "ui/settings/SkillsManagementScreen.kt" to "full-screen list",
        )
        val sheetInvoke = Regex("""(?<![A-Za-z])(?:ModalBottomSheet|StandardChatSheet)\(""")
        val lazyInvoke = Regex("""(?<![A-Za-z])LazyColumn\(""")
        val root = ProductionSources.mainRoot() ?: error("production source root not found")
        val violations = mutableListOf<String>()
        for (file in ProductionSources.allKotlinFiles()) {
            val text = file.readText()
            if (!sheetInvoke.containsMatchIn(text)) continue
            val lazyCount = lazyInvoke.findAll(text).count()
            if (lazyCount == 0) continue
            val nullCount = text.split("overscrollEffect = null").size - 1
            if (nullCount >= lazyCount) continue
            val rel = file.relativeTo(root).path.replace('\\', '/')
            if (rel !in allowlist) {
                violations += "$rel: $lazyCount LazyColumn(s), $nullCount with overscrollEffect = null"
            }
        }
        assertTrue(
            "bottom-sheet LazyColumns must disable stretch overscroll " +
                "(see SheetScrollGuard), or be allowlisted with a reason:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
        // Keep the allowlist honest: a stale entry hides a future sheet.
        for (rel in allowlist.keys) {
            val text = ProductionSources.read(rel)
            assertTrue(
                "allowlist entry $rel no longer hosts a sheet + LazyColumn; remove it",
                sheetInvoke.containsMatchIn(text) && lazyInvoke.containsMatchIn(text),
            )
        }
    }
}
