package com.openminis.app.ui.navigation

import com.openminis.app.ProductionSources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device video 2026-12-20: navigating chat list <-> chat while the agent
 * ran showed both screens blended — rows/header/status ghosting through
 * each other. Root cause: NavHost transitions faded BOTH destinations
 * while sliding, and the panes had no opaque floor, so the leaving
 * screen's text showed through the entering one. The composer column
 * likewise had no scrim, so scrolled message text showed through the
 * gaps between the glass status bars (todo / review / plan / jobs).
 */
class StatusOverlapTransitionTest {

    @Test
    fun `nav transitions slide without fading both screens together`() {
        val nav = ProductionSources.read("ui/navigation/AppNavigation.kt")
        assertTrue(nav.contains("slideIntoContainer("))
        assertFalse(nav.contains("fadeIn(animationSpec"))
        assertFalse(nav.contains("fadeOut(animationSpec"))
    }

    @Test
    fun `both panes paint an opaque floor`() {
        val scaffold = ProductionSources.read("ui/navigation/ChatSplitScaffold.kt")
        // Root box + list pane + detail pane.
        val floors = scaffold.split(".background(MaterialTheme.colorScheme.background)").size - 1
        assertTrue("expected >=3 opaque floors, got $floors", floors >= 3)
    }

    @Test
    fun `composer column has an opaque scrim behind the status bars`() {
        val chat = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(chat.contains("Opaque scrim behind the status bars"))
        assertTrue(chat.contains("0.12f to ChatColors.background.copy(alpha = 0.94f)"))
    }
}
