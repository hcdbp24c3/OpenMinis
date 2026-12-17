package com.openminis.app.i18n

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import android.util.Log
import com.openminis.app.notification.NotificationChannels
import com.openminis.app.ui.settings.KEY_LANGUAGE
import com.openminis.app.ui.settings.PREF_APPEARANCE

/**
 * The one writer of the app language, and the reconciler of its two
 * stores.
 *
 * The pick lives in two places: the `appearance_prefs/app_language`
 * preference (the only store pre-API-33, and what [LocaleWrap] reads)
 * and, on API 33+, the system per-app locale
 * (`LocaleManager.applicationLocales`), which the user can ALSO change
 * in Android Settings. The writers used to diverge: the Appearance
 * picker wrote both, `minis-config set appearance.language` wrote only
 * the preference (so on API 33+ the UI never followed), and
 * MainActivity forced the preference back over the system on every
 * open (so a pick made in Android Settings was silently undone).
 *
 * [set] is now the only write path, used by the picker and by
 * minis-config alike. [reconcile], called when MainActivity opens,
 * makes the system win when it disagrees, and pushes a legacy
 * preference-only pick up to the system once.
 *
 * Activity recreation stays with the caller, as before: on API 33+
 * setting `applicationLocales` makes the system recreate activities;
 * pre-33 the picker recreates its activity, and a minis-config write
 * takes UI effect on the next recreation/launch (notifications,
 * channels and widgets still move at once via [set]).
 */
object LanguageController {

    private const val TAG = "LanguageController"

    /**
     * True once a pick has been pushed to the system per-app locale on
     * this device. It is what tells an empty `applicationLocales`
     * apart: empty after a push means the user cleared the pick in
     * Android Settings ("system default" — their latest word), while
     * empty with no push yet means a preference written pre-33 or by an
     * older minis-config that the system has never seen.
     */
    private const val KEY_SYSTEM_SYNCED = "app_language_system_synced"

    /** What [reconcile] should do about the two stores. Pure; tested. */
    internal sealed interface Decision {
        /** Stores agree (or pre-33, where the preference is the only store). */
        data object None : Decision

        /** System per-app locale differs from the preference: system wins. */
        data class SystemWins(val tag: String) : Decision

        /** The user cleared the pick in Android Settings: follow system. */
        data object SystemCleared : Decision

        /** A preference the system has never seen: push it up once. */
        data class PushPrefToSystem(val tag: String) : Decision
    }

    internal fun reconcileDecision(
        sdkInt: Int,
        prefTag: String?,
        systemTags: List<String>,
        systemSynced: Boolean,
    ): Decision {
        if (sdkInt < Build.VERSION_CODES.TIRAMISU) return Decision.None
        val pref = prefTag?.trim().orEmpty()
        val system = systemTags.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return when {
            system.isNotEmpty() ->
                if (system.equals(pref, ignoreCase = true)) Decision.None
                else Decision.SystemWins(system)
            pref.isEmpty() -> Decision.None
            systemSynced -> Decision.SystemCleared
            else -> Decision.PushPrefToSystem(pref)
        }
    }

    /**
     * Apply [code] ("" = follow system) everywhere: preference, system
     * per-app locale on API 33+, notification channel wording, widgets.
     */
    fun set(context: Context, code: String) {
        val tag = code.trim()
        val app = context.applicationContext
        app.getSharedPreferences(PREF_APPEARANCE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, tag)
            // Only a push on API 33+ counts as synced; a pick made on an
            // older release must still be pushed after an OS upgrade.
            .putBoolean(KEY_SYSTEM_SYNCED, Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            .apply()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                app.getSystemService(LocaleManager::class.java)?.applicationLocales =
                    if (tag.isEmpty()) LocaleList.getEmptyLocaleList()
                    else LocaleList.forLanguageTags(tag)
            }.onFailure { Log.w(TAG, "applicationLocales set failed: ${it.message}") }
        }
        // Channel names/descriptions are frozen at creation; re-word the
        // existing ones now. [LocaleWrap.forStrings] resolves the new
        // tag explicitly, so this is right even before the system
        // propagates the new configuration. For "" (follow system) the
        // base resources may still carry the old per-app locale until
        // that propagation lands; the recreated MainActivity's
        // [reconcile] refresh then settles it.
        NotificationChannels.refreshAll(app)
        runCatching { com.openminis.app.widget.WidgetRefresher.refreshNow(app) }
    }

    /**
     * Reconcile the preference with the system per-app locale (API 33+)
     * and refresh channel wording. Called from MainActivity on open:
     * a language picked in Android Settings wins over the preference
     * instead of being forced back, and a legacy preference-only pick
     * is pushed to the system once.
     */
    fun reconcile(context: Context) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val prefs = app.getSharedPreferences(PREF_APPEARANCE, Context.MODE_PRIVATE)
            val decision = reconcileDecision(
                sdkInt = Build.VERSION.SDK_INT,
                prefTag = LocaleWrap.prefTag(app),
                systemTags = LocaleWrap.systemTags(app),
                systemSynced = prefs.getBoolean(KEY_SYSTEM_SYNCED, false),
            )
            when (decision) {
                is Decision.None -> {
                    // Agreement with a non-empty system pick also proves
                    // the push happened (e.g. first open after updating
                    // from a build without the synced marker).
                    if (LocaleWrap.systemTags(app).isNotEmpty()) {
                        prefs.edit().putBoolean(KEY_SYSTEM_SYNCED, true).apply()
                    }
                }
                is Decision.SystemWins -> {
                    prefs.edit()
                        .putString(KEY_LANGUAGE, decision.tag)
                        .putBoolean(KEY_SYSTEM_SYNCED, true)
                        .apply()
                    runCatching { com.openminis.app.widget.WidgetRefresher.refreshNow(app) }
                }
                is Decision.SystemCleared -> {
                    prefs.edit()
                        .putString(KEY_LANGUAGE, "")
                        .putBoolean(KEY_SYSTEM_SYNCED, true)
                        .apply()
                    runCatching { com.openminis.app.widget.WidgetRefresher.refreshNow(app) }
                }
                is Decision.PushPrefToSystem -> {
                    prefs.edit().putBoolean(KEY_SYSTEM_SYNCED, true).apply()
                    runCatching {
                        app.getSystemService(LocaleManager::class.java)?.applicationLocales =
                            LocaleList.forLanguageTags(decision.tag)
                    }.onFailure { Log.w(TAG, "applicationLocales push failed: ${it.message}") }
                }
            }
        }
        // Whatever the stores now say, existing channels follow it. This
        // is also the settle pass after a "follow system" pick, once the
        // recreated activity carries the device configuration.
        NotificationChannels.refreshAll(app)
    }
}
