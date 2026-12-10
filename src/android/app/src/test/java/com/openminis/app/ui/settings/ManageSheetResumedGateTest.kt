package com.openminis.app.ui.settings

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-coding-m10-back-stuck] System back on Model Detail did nothing: the
 * provider screen, composed as the predictive-back preview, restored its
 * saved "sheet is open" flag and opened the All Models sheet in a new window
 * over Model Detail, which cancelled the gesture.
 *
 * Source guard: the sheet and the host's BackHandler may only exist once the
 * provider screen has been RESUMED, and the saved flag that reopens the sheet
 * after a model edit is still there.
 */
class ManageSheetResumedGateTest {
    private val host: String = ProductionSources.read("ui/settings/ProviderDetailScreen.kt")
    private val gate: String = ProductionSources.read("ui/components/ResumedGate.kt")

    @Test
    fun sheetAndBackHandlerSitInsideTheResumedGate() {
        val gateOpen = host.indexOf("if (manageSheetHostResumed) {")
        assertTrue("resumed gate present", gateOpen >= 0)
        val shown = host.indexOf("if (showManageModelsSheet) {")
        assertTrue("saved flag still decides visibility", shown > gateOpen)
        val between = host.substring(gateOpen, shown)
        assertFalse("the flag check is nested directly in the gate", between.contains("}"))
        val handler = host.indexOf("BackHandler { showManageModelsSheet = false }")
        val call = host.indexOf("ManageProviderModelsSheet(")
        assertTrue("back handler is behind the gate", handler > shown)
        assertTrue("sheet is behind the gate", call > handler)
    }

    @Test
    fun sheetIsComposedInExactlyOnePlace() {
        var count = 0
        var from = 0
        while (true) {
            val at = host.indexOf("ManageProviderModelsSheet(", from)
            if (at < 0) break
            count++
            from = at + 1
        }
        assertTrue("exactly one call site, the gated one (found $count)", count == 1)
    }

    @Test
    fun gateComesFromTheLifecycleLatchAndTheSavedFlagIsKept() {
        assertTrue(
            host.contains(
                "val manageSheetHostResumed = com.openminis.app.ui.components.rememberHasBeenResumed()",
            ),
        )
        assertTrue(
            host.contains("var showManageModelsSheet by rememberSaveable { mutableStateOf(false) }"),
        )
    }

    @Test
    fun gateOpensOnResumeOnlyAndStartsFromTheCurrentState() {
        assertTrue(gate.contains("currentState.isAtLeast(Lifecycle.State.RESUMED)"))
        assertTrue(gate.contains("event == Lifecycle.Event.ON_RESUME"))
        assertFalse("ON_START must not open the gate", gate.contains("ON_START"))
        assertTrue(gate.contains("owner.lifecycle.removeObserver(observer)"))
    }
}
