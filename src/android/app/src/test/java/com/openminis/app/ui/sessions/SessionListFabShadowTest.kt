package com.openminis.app.ui.sessions

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [UI-261101-11] Both home buttons have no outer shadow: a shadow reads as a
 * halo. [T-android-design-d] New chat is now a solid cyan pill (mockup D)
 * instead of tinted glass; search keeps its glass. The ordering lesson
 * still holds: the surface (glass or fill) precedes the clip, and the clip
 * precedes the long-press clickable so the ripple takes the button shape.
 */
class SessionListFabShadowTest {
    private val src = ProductionSources.read("ui/sessions/SessionListScreen.kt")
    private val chatFab = src.substringAfter("val chatFab: @Composable () -> Unit = {").substringBefore("val searchFab:")
    private val searchFab = src.substringAfter("val searchFab: @Composable () -> Unit = {").substringBefore("\n    Row(")

    private val noElevation = "FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)"

    @Test fun `new chat pill fill is drawn before the clip, clip still before the long-press clickable`() {
        // [T-android-design-d] Solid pill, no glass under the fill.
        val fill = chatFab.indexOf(".background(MaterialTheme.colorScheme.primary, DesignD.PillShape)")
        val clip = chatFab.indexOf(".clip(DesignD.PillShape)\n") // the modifier line, not a comment mentioning it
        val click = chatFab.indexOf(".combinedClickable(")
        assertTrue("pill fill present", fill >= 0)
        // Primary/onPrimary pair: white on the diluted glass tint was 2.15-2.30:1 in light presets.
        assertTrue("pill label uses onPrimary", chatFab.contains("MaterialTheme.colorScheme.onPrimary"))
        assertTrue("no diluted fab tint on the pill", !chatFab.contains("minisFabColor"))
        assertTrue("no glass under the solid pill", !chatFab.contains(".chatGlass("))
        assertTrue("fill before clip", fill < clip)
        assertTrue("clip before combinedClickable (pill ripple)", clip in 0 until click)
    }

    @Test fun `neither button has a shadow, and their containers leave the glass showing`() {
        for ((name, fab) in listOf("chat" to chatFab, "search" to searchFab)) {
            assertEquals("$name shadow", 1, fab.split(".shadow(").size)
        }
        assertTrue("search glass", searchFab.contains(".chatGlass("))
        // Search is still a FloatingActionButton: its elevation and container
        // must stay off so only the glass shows.
        assertTrue("search elevation", searchFab.contains(noElevation))
        assertTrue("search container", searchFab.contains("containerColor = Color.Transparent"))
        // [PAR-261104-02] New chat is a plain Box (a FAB's own click swallowed
        // the long press): no elevation to zero. [T-android-design-d] Its
        // only fill is the solid pill colour.
        assertTrue("chat has no FAB elevation", !chatFab.contains("elevation ="))
        assertEquals("chat fills", 2, chatFab.split(".background(").size)
    }
}
