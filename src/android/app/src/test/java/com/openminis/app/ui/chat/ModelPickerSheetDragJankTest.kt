package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-picker-drag-jank] Dragging the Choose Model sheet down from its
 * content still stuttered after the overscroll fix (field video 2027-01-02,
 * build 49196): frame analysis showed a 325ms freeze mid-drag and the queued
 * delta bursting through after it — jank, not resistance. The sheet content
 * had no graphics layer, so every drag frame re-drew the whole 90%-height
 * sheet; the selected group row wrote snapshot state from a layout callback
 * while the sheet moved; and group rows resolved members by scanning the
 * full entry list (2,949 models on the field device) per member per
 * recompose. These pins keep all three from coming back, in both pickers.
 */
class ModelPickerSheetDragJankTest {

    @Test
    fun `group row height is padding plus the two text lines`() {
        // 24dp padding + 20sp name + 16sp subtitle, density 3, fontScale 1.
        assertEquals(
            180,
            estimateGroupRowHeightPx(
                density = 3f, fontScale = 1f,
                nameLineHeightSp = 20f, subtitleLineHeightSp = 16f,
            ),
        )
        // Font scale grows the text, not the padding.
        assertEquals(
            78,
            estimateGroupRowHeightPx(
                density = 1f, fontScale = 1.5f,
                nameLineHeightSp = 20f, subtitleLineHeightSp = 16f,
            ),
        )
    }

    @Test
    fun `selected row top walks header, rows, hairlines and expanded members`() {
        fun top(
            index: Int,
            expandedBefore: List<Int?> = emptyList(),
            edit: Boolean = true,
            density: Float = 1f,
            fontScale: Float = 1f,
        ) = estimateSelectedGroupRowTopPx(
            groupIndex = index,
            expandedResolvedMemberCountsBefore = expandedBefore,
            hasEditButton = edit,
            density = density,
            fontScale = fontScale,
            headerLineHeightSp = 24f,
            nameLineHeightSp = 20f,
            subtitleLineHeightSp = 16f,
        )
        // First group: the card's 6dp top padding + the header — the 48dp
        // Edit button floor.
        assertEquals(54, top(0))
        // Without Edit the header is 14+6dp padding around a 24sp line.
        assertEquals(50, top(0, edit = false))
        // Second group: padding + header + one 60dp row + 0.5dp hairline.
        assertEquals(229, top(1, density = 2f))
        // A preceding expanded group adds its RESOLVED member rows (52dp
        // each at fontScale 1) plus the hairline between them.
        assertEquals(219, top(1, expandedBefore = listOf(2)))
        // Density scales the whole estimate, padding included.
        assertEquals(162, top(0, density = 3f))
        // A missing entry reads as collapsed, never crashes.
        assertEquals(top(2), top(2, expandedBefore = listOf(null)))
        // Expanded with ZERO resolvable members (every id a ghost, or an
        // empty group) renders the one-line "no linked models" state:
        // 4+8dp padding around the 16sp subtitle line = +28dp, NOT the
        // ~52dp per raw id the old estimate charged.
        assertEquals(top(1) + 28, top(1, expandedBefore = listOf(0)))
        // Collapsed preceding group adds nothing beyond its row.
        assertEquals(top(1), top(1, expandedBefore = listOf(null)))
    }

    @Test
    fun `both picker sheets drag on a graphics layer without sheet elevation`() {
        for (rel in listOf(
            "ui/chat/ChatModelPickerSheet.kt",
            "ui/components/UnifiedModelPickerSheet.kt",
        )) {
            val src = ProductionSources.read(rel)
            assertTrue("$rel content must own a graphics layer", src.contains(".graphicsLayer()"))
            assertTrue("$rel must not re-render a sheet shadow per drag frame", src.contains("tonalElevation = 0.dp"))
            // The overscroll half of the drag contract stays.
            assertTrue("$rel keeps overscrollEffect = null", src.contains("overscrollEffect = null"))
            // Members resolve through the remembered map, never a linear
            // scan of the full entry list in composition.
            assertTrue("$rel builds entryById once per config", src.contains("val entryById = remember(config)"))
            assertFalse("$rel must not scan modelEntries with find", src.contains("config.modelEntries.find {"))
            assertFalse("$rel must not scan modelEntries with any", src.contains("config.modelEntries.any {"))
        }
    }

    @Test
    fun `no layout callback writes state while the main picker sheet moves`() {
        val src = ProductionSources.read("ui/chat/ChatModelPickerSheet.kt")
        assertFalse(
            "selected-row offset is estimated, not measured into state",
            src.contains(".onGloballyPositioned"),
        )
        assertTrue(src.contains("estimateSelectedGroupRowTopPx("))
    }

    @Test
    fun `jump estimate counts resolved members and rebuilds sections off-main`() {
        val src = ProductionSources.read("ui/chat/ChatModelPickerSheet.kt")
        // The estimate input is the resolved count (entryById/SystemVoice,
        // as rendered), never the raw memberEntryIds size — ghost ids
        // overshot the jump and hid its button (audit 49200 §1.1).
        assertTrue(src.contains("expandedResolvedMemberCountsBefore"))
        assertFalse(
            "raw member count must not feed the jump estimate",
            src.contains("expandedGroupIds.contains(it.id)) it.memberEntryIds.size"),
        )
        // Config emits mid-sweep rebuild sections off the main thread so a
        // provider landing mid-drag cannot freeze the sheet (audit §3.1);
        // the first build stays synchronous for sheet open.
        assertTrue(src.contains("withContext(Dispatchers.Default) { buildBaseSections(config) }"))
        assertTrue(src.contains("mutableStateOf(config to buildBaseSections(config))"))
    }

    @Test
    fun `unified picker sections are remembered, not rebuilt in the lazy DSL`() {
        val src = ProductionSources.read("ui/components/UnifiedModelPickerSheet.kt")
        assertTrue(
            "sections build once per config/query in composition",
            src.contains("val entriesByInstance = remember(config, modalityFilter, query)"),
        )
        // Exactly one construction site: the remembered one above the sheet.
        assertEquals(1, src.split("val entriesByInstance").size - 1)
    }
}
