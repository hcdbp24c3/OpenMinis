package com.openminis.app.i18n

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The language a notification (or any unwrapped context) resolves its
 * strings in, and how the preference and the system per-app locale are
 * reconciled. Both decisions are pure so the table can pin them: the
 * bug behind this was vi → en leaving notifications in Vietnamese,
 * because services/receivers read strings from an unwrapped context
 * and the two language stores were written by diverging writers.
 */
class LocaleWrapTest {

    private fun resolve(sdk: Int, pref: String?, system: List<String>) =
        LocaleWrap.resolveEffectiveTag(sdk, pref, system)

    @Test
    fun `pre-33 the preference is the only store`() {
        assertEquals("en", resolve(32, "en", emptyList()))
        assertEquals("vi", resolve(26, "vi", emptyList()))
        // No system per-app locale exists pre-33; even if a caller
        // somehow produced tags, they must not win.
        assertEquals("en", resolve(32, "en", listOf("vi")))
        assertEquals("", resolve(32, "", emptyList()))
        assertEquals("", resolve(32, null, emptyList()))
    }

    @Test
    fun `33 plus a non-empty system pick wins over the preference`() {
        // Picked in Android Settings after picking vi in the app.
        assertEquals("en", resolve(33, "vi", listOf("en")))
        assertEquals("en", resolve(35, "vi", listOf("en", "vi")))
        assertEquals("zh-Hant", resolve(33, "en", listOf("zh-Hant")))
    }

    @Test
    fun `33 plus an empty system list falls back to the preference`() {
        // Written pre-33 or by an older minis-config: never pushed to
        // the system, but still the user's last in-app pick.
        assertEquals("en", resolve(33, "en", emptyList()))
        assertEquals("", resolve(33, "", emptyList()))
        assertEquals("", resolve(33, null, listOf("")))
    }

    @Test
    fun `tags are trimmed and blanks skipped`() {
        assertEquals("en", resolve(33, " vi ", listOf(" ", " en ")))
        assertEquals("vi", resolve(32, " vi ", emptyList()))
    }

    private fun decide(sdk: Int, pref: String?, system: List<String>, synced: Boolean) =
        LanguageController.reconcileDecision(sdk, pref, system, synced)

    @Test
    fun `reconcile is a no-op pre-33 and when the stores agree`() {
        assertEquals(LanguageController.Decision.None, decide(32, "vi", emptyList(), false))
        assertEquals(LanguageController.Decision.None, decide(33, "vi", listOf("vi"), false))
        assertEquals(LanguageController.Decision.None, decide(33, "en", listOf("EN"), true))
        assertEquals(LanguageController.Decision.None, decide(33, "", emptyList(), false))
        assertEquals(LanguageController.Decision.None, decide(33, "", emptyList(), true))
    }

    @Test
    fun `reconcile lets a system pick win instead of forcing the preference back`() {
        assertEquals(
            LanguageController.Decision.SystemWins("en"),
            decide(33, "vi", listOf("en"), true),
        )
        // Even with no synced marker: the system pick is real, the
        // preference is the stale copy.
        assertEquals(
            LanguageController.Decision.SystemWins("en"),
            decide(35, "vi", listOf("en"), false),
        )
        assertEquals(
            LanguageController.Decision.SystemWins("vi"),
            decide(33, "", listOf("vi"), false),
        )
    }

    @Test
    fun `reconcile tells a cleared system pick from a never-pushed preference`() {
        // Pushed before, empty now: the user chose "system default" in
        // Android Settings.
        assertEquals(
            LanguageController.Decision.SystemCleared,
            decide(33, "vi", emptyList(), true),
        )
        // Never pushed: a pre-33 / old minis-config pick to push up once.
        assertEquals(
            LanguageController.Decision.PushPrefToSystem("en"),
            decide(33, "en", emptyList(), false),
        )
    }
}
