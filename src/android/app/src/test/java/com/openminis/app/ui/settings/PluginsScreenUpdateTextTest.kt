package com.openminis.app.ui.settings

import com.openminis.app.plugins.PluginUpdates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m15-plugins] The wording the Plugins screen builds for updates and marketplaces. */
class PluginsScreenUpdateTextTest {

    private val available = PluginUpdates.State("a", PluginUpdates.AVAILABLE, change = "1.0.0 → 1.1.0", checkedAt = 1000L)
    private val current = PluginUpdates.State("b", PluginUpdates.CURRENT, checkedAt = 2000L)

    @Test
    fun theListOnlyMentionsAnUpdateThatIsWaiting() {
        assertEquals("v1.0.0 · On", PluginsScreenText.withUpdate("v1.0.0 · On", null))
        assertEquals("v1.0.0 · On", PluginsScreenText.withUpdate("v1.0.0 · On", current))
        assertEquals("v1.0.0 · On\nUpdate available: 1.0.0 → 1.1.0", PluginsScreenText.withUpdate("v1.0.0 · On", available))
    }

    @Test
    fun checkRows() {
        assertTrue(PluginsScreenText.checkSubtitle(null).contains("Installs nothing"))
        assertTrue(PluginsScreenText.checkSubtitle(current).startsWith("Up to date · checked "))
        assertTrue(PluginsScreenText.checkedSummary(listOf("a", "b"), emptyMap()).contains("Installs nothing"))
        val summary = PluginsScreenText.checkedSummary(listOf("a", "b", "gone"), mapOf("a" to available, "b" to current))
        assertTrue(summary, summary.startsWith("1 update available · 1 up to date · checked "))
        val result = PluginsScreenText.checkResult(available)
        assertTrue(result.startsWith("Update available: 1.0.0 → 1.1.0"))
        assertTrue(result.contains("Nothing was installed"))
        assertEquals("Up to date", PluginsScreenText.checkResult(current))
        assertEquals(
            "Could not check: Not found (404).",
            PluginsScreenText.checkResult(PluginUpdates.State("c", PluginUpdates.FAILED, detail = "Not found (404).")),
        )
    }

    @Test
    fun updateAllSaysWhatItLeftOut() {
        assertEquals("", PluginsScreenText.batchSummary(0, 0, 0, emptyList()))
        assertEquals("2 up to date · 1 without an update source", PluginsScreenText.batchSummary(0, 2, 1, emptyList()))
        assertEquals(
            "1 update ready · 2 up to date\n\nCould not be fetched:\n• Release Tools: Not found (404).",
            PluginsScreenText.batchSummary(1, 2, 0, listOf("Release Tools: Not found (404).")),
        )
        assertEquals("Could not be fetched:\n• X: no", PluginsScreenText.batchSummary(0, 0, 0, listOf("X: no")))
    }

    @Test
    fun marketplaceEntries() {
        assertEquals("v1.2.0 · Formats code", PluginsScreenText.entrySubtitle("1.2.0", "Formats code", false, false))
        assertEquals("v1.2.0 · Installed · Formats code", PluginsScreenText.entrySubtitle("1.2.0", "Formats code", true, false))
        assertEquals("Cannot be installed here", PluginsScreenText.entrySubtitle("", "", false, true))
        assertEquals("No description", PluginsScreenText.entrySubtitle("", "", false, false))
        assertEquals("Formats code", PluginsScreenText.entrySubtitle("", "Formats code", false, false))
        assertEquals("Version 1.2.0 · by Ada · development", PluginsScreenText.entryFacts("1.2.0", "Ada", "development"))
        assertEquals("No version given", PluginsScreenText.entryFacts("", "", ""))
        assertNull(PluginsScreenText.entriesFooter(10, 10, 0))
        assertEquals("Showing the first 60 of 75. Search to narrow the list.", PluginsScreenText.entriesFooter(60, 75, 0))
        assertEquals("1 entry in this list could not be read and is left out.", PluginsScreenText.entriesFooter(3, 3, 1))
        assertEquals("2 entries in this list could not be read and are left out.", PluginsScreenText.entriesFooter(3, 3, 2))
        assertEquals("1 plugin", PluginsScreenText.count(1, "plugin"))
        assertEquals("3 marketplaces", PluginsScreenText.count(3, "marketplace"))
    }

    @Test
    fun whereAPluginCameFrom() {
        assertEquals("Zip file: tools.zip", PluginsScreenText.sourceText("Zip file", "tools.zip", "", "", "", "", "", ""))
        assertEquals(
            "npm: @acme/tools@^1.0.0\nRegistry: https://npm.example.com\nRevision: 1.2.0",
            PluginsScreenText.sourceText("npm", "@acme/tools", "", "^1.0.0", "https://npm.example.com", "1.2.0", "", ""),
        )
        assertEquals(
            "Link: https://github.com/acme/tools  (folder plugins/a)\nRevision: 0123456789ab\nMarketplace: acme-tools › a",
            PluginsScreenText.sourceText(
                "Link", "https://github.com/acme/tools", "plugins/a", "", "", "0123456789abcdef0123456789abcdef01234567", "acme-tools", "a",
            ),
        )
        assertEquals("never", PluginsScreenText.whenText(0L))
        assertTrue(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}").matches(PluginsScreenText.whenText(1_700_000_000_000L)))
    }
}
