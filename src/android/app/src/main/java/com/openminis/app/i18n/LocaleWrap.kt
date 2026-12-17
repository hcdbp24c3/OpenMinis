package com.openminis.app.i18n

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.view.View
import com.openminis.app.ui.settings.KEY_LANGUAGE
import com.openminis.app.ui.settings.PREF_APPEARANCE
import java.util.Locale

/**
 * App-language plumbing for contexts the system does not wrap for us.
 *
 * On Android 13+ (`LocaleManager.applicationLocales`) the system propagates
 * the app-level locale to every Activity/Service Resources, including the
 * framework strings the system TextView uses to label its selection
 * `ActionMode` ("Cut" / "Copy" / "Paste" / "Select All"). On Android 12
 * and earlier — e.g. a MIUI 13 device from a field report —
 * there is no such system plumbing, so the text-selection ActionMode
 * stays in the device's system language regardless of the user's pick in
 * Settings → Appearance → Language.
 *
 * [wrap] is the Activity fix: apply the saved language to the base
 * Configuration in `attachBaseContext`, which is what every pre-Tiramisu
 * "in-app language switch" library (e.g. YariKsiyev/AndroidLocalizer)
 * does. On Tiramisu+ it is a no-op so we don't double-apply.
 *
 * [forStrings] is the same idea for everything that is NOT an Activity:
 * services, broadcast receivers and notifiers hold an unwrapped
 * application/service context, so on API < 33 their `getString` calls
 * resolved in the DEVICE language even after the user picked another app
 * language (notifications stayed Vietnamese after switching vi → en),
 * and on API 33+ they could still lag a language written only to prefs.
 * Call it at post/use time and never cache the result: the returned
 * context pins the configuration as of that call.
 */
object LocaleWrap {

    /**
     * Which language tag wins, as a pure decision so it is unit-testable.
     *
     * API 33+: a non-empty system per-app locale ([systemTags], from
     * `LocaleManager.applicationLocales`) is the user's latest word —
     * including a pick made in Android Settings — and wins over the
     * saved preference. An empty system list means "follow system" OR a
     * preference that was never pushed to the system (written pre-33 or
     * by an older `minis-config`); the preference is the only record of
     * that pick, so it applies. [LanguageController.reconcile] sorts out
     * which of those two an empty list really was and re-syncs the
     * stores; until it runs, preferring the preference keeps strings in
     * the language the user last chose in the app.
     *
     * API < 33: there is no system per-app locale; the preference is it.
     *
     * Returns "" for "follow the device language".
     */
    internal fun resolveEffectiveTag(sdkInt: Int, prefTag: String?, systemTags: List<String>): String {
        val pref = prefTag?.trim().orEmpty()
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            val system = systemTags.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (system.isNotEmpty()) return system
        }
        return pref
    }

    /** The saved preference tag ("" = follow system). */
    fun prefTag(base: Context): String = base
        .getSharedPreferences(PREF_APPEARANCE, Context.MODE_PRIVATE)
        .getString(KEY_LANGUAGE, "")
        .orEmpty()
        .trim()

    /** System per-app locale tags on API 33+; empty below or when unset. */
    fun systemTags(base: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
        val tags = runCatching {
            base.getSystemService(LocaleManager::class.java)?.applicationLocales?.toLanguageTags()
        }.getOrNull().orEmpty()
        return tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** The tag [forStrings] will apply for [base] right now ("" = device). */
    fun effectiveTag(base: Context): String =
        resolveEffectiveTag(Build.VERSION.SDK_INT, prefTag(base), systemTags(base))

    /**
     * A context whose resources follow the effective app language on ALL
     * API levels. When the effective tag is empty the device language is
     * already right and [base] comes back (with only [forceLtr] applied,
     * as in [wrap]). Otherwise a configuration context carrying that
     * locale over a copy of [base]'s current configuration — night mode,
     * font scale and the rest stay as they are at call time.
     *
     * Unlike [wrap] this never touches `Locale.setDefault`: it is called
     * from notifiers and receivers, where mutating process-global state
     * as a side effect of posting a notification would be a surprise.
     */
    fun forStrings(base: Context): Context {
        val tag = effectiveTag(base)
        if (tag.isEmpty()) return forceLtr(base)
        val locale = parseLocale(tag) ?: return forceLtr(base)
        if (locale.language.isBlank() || locale.language == "und") return forceLtr(base)
        val config = Configuration(base.resources.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocales(LocaleList(locale))
        } else {
            @Suppress("DEPRECATION")
            config.locale = locale
        }
        // [T-fa-locale] setLocales() just derived the layout direction from
        // the locale; keep it left-to-right (see forceLtr).
        config.setLayoutDirection(Locale.ENGLISH)
        return base.createConfigurationContext(config)
    }

    /**
     * Returns a Context whose Configuration.locales contains the saved
     * language as the primary locale. Safe to call from
     * `Activity.attachBaseContext` (uses raw SharedPreferences on the
     * provided base context — must not depend on Application state).
     *
     * When the saved language is empty (= "Follow system") or we're on
     * API 33+, the language is left alone and only [forceLtr] applies.
     * Activities keep this behaviour rather than [forStrings]: on API 33+
     * the system owns the Activity configuration and recreates it on a
     * per-app locale change, which a pinned configuration context would
     * fight.
     */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return forceLtr(base)
        val code = prefTag(base)
        if (code.isEmpty()) return forceLtr(base)
        val locale = parseLocale(code) ?: return forceLtr(base)
        val config = Configuration(base.resources.configuration)
        Locale.setDefault(locale)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val list = LocaleList(locale)
            LocaleList.setDefault(list)
            config.setLocales(list)
        } else {
            @Suppress("DEPRECATION")
            config.locale = locale
        }
        // [T-fa-locale] setLocales() just derived the layout direction from
        // the locale; keep it left-to-right (see forceLtr).
        config.setLayoutDirection(Locale.ENGLISH)
        return base.createConfigurationContext(config)
    }

    /**
     * [T-fa-locale] Keep the UI laid out left-to-right in every language.
     *
     * Persian and Arabic are the app's right-to-left languages, and with
     * `supportsRtl="true"` Android and Compose would mirror every screen for
     * them. The screens were never designed or checked mirrored, so a Persian
     * or Arabic user gets their text in today's layout instead. Each paragraph
     * still picks its own text direction from its content, so their sentences
     * read right to left inside their boxes.
     *
     * The check is the configuration's layout direction, not a language list,
     * so it covers fa and ar (FEAT-261105-03) and any later RTL language alike.
     *
     * [FEAT-261105-12] Settings-type screens are mirrored back for ar/fa,
     * per route, inside Compose - see SettingsRtl. This stays the app-wide
     * default for everything else.
     *
     * One place covers everything: every Activity wraps its base context
     * here, the Configuration's layout direction is what Views resolve
     * against, and Compose's LocalLayoutDirection is read from it.
     *
     * Only an RTL configuration is touched, so other languages get [base]
     * back unchanged. The override is otherwise empty (Configuration() is
     * fully unset; fontScale is cleared explicitly), so it cannot pin font
     * size, orientation, night mode or screen size at their attach-time
     * values.
     */
    private fun forceLtr(base: Context): Context {
        if (base.resources.configuration.layoutDirection != View.LAYOUT_DIRECTION_RTL) return base
        val ltr = Configuration().apply {
            fontScale = 0f
            setLayoutDirection(Locale.ENGLISH)
        }
        return base.createConfigurationContext(ltr)
    }

    /**
     * Parse a BCP-47-ish language tag the way our settings screen stores
     * it (just `en`, `zh`, `ja`, etc). For `zh-Hant` style tags we fall
     * back to `Locale.forLanguageTag`.
     */
    private fun parseLocale(code: String): Locale? {
        if (code.isBlank()) return null
        return if ('-' in code || '_' in code) {
            Locale.forLanguageTag(code.replace('_', '-'))
        } else {
            Locale(code)
        }
    }
}
