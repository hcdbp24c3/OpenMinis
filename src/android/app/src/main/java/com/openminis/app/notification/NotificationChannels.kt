package com.openminis.app.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.annotation.StringRes
import com.openminis.app.R
import com.openminis.app.i18n.LocaleWrap

/**
 * The one registry of every notification channel the app posts on.
 *
 * Why this exists: a channel's name and description are frozen by the
 * system at creation. Every notifier used to guard-return when its
 * channel already existed, so the name/description stayed in whichever
 * language created the channel first — switching the app language
 * vi → en left the channel list (and anything reading it) in Vietnamese
 * forever, on every API level. Two channels also had hard-coded English
 * names. Android's contract is the way out: calling
 * `createNotificationChannel` again with the same id updates ONLY the
 * name and description and keeps the user's importance/sound/vibration
 * choices, so re-creating is safe and is how a language change reaches
 * channels that already exist.
 *
 * Rules:
 * - [ensure] creates the channel if missing, and re-creates it when the
 *   existing name/description differ from what the current app language
 *   resolves to. Call it at post/start time, not only at init: a
 *   notifier constructed before a language switch must not keep posting
 *   under the old channel wording.
 * - [refreshAll] re-wordings every channel that ALREADY exists and
 *   creates none: channels stay lazily created by their owners, so the
 *   system settings list does not fill with channels for features the
 *   user never used. Called on a language change and when the main
 *   activity opens (which is also how a pick made in Android Settings
 *   gets picked up).
 * - Names/descriptions resolve through [LocaleWrap.forStrings], never
 *   the raw service/application context (see LocaleWrap).
 *
 * Adding a channel: add its [Spec] here and post through [ensure]. The
 * registry-completeness source-scan test fails if a `CHANNEL_ID`
 * constant exists in main sources without a spec here, or if a channel
 * name literal reappears.
 */
object NotificationChannels {

    data class Spec(
        val id: String,
        @StringRes val nameRes: Int,
        @StringRes val descRes: Int? = null,
        val importance: Int,
        /** Null = leave the platform default, as the original creator did. */
        val showBadge: Boolean? = null,
        /** Only ever turned ON here; off is the original creators' default. */
        val enableVibration: Boolean = false,
    )

    val ALL: List<Spec> = listOf(
        Spec(
            id = "agent_status",
            nameRes = R.string.bg_service_channel_name,
            descRes = R.string.bg_service_channel_description,
            importance = NotificationManager.IMPORTANCE_LOW,
            showBadge = false,
        ),
        Spec(
            id = "overlay_permission_nudge",
            nameRes = R.string.bg_overlay_nudge_channel_name,
            descRes = R.string.bg_overlay_nudge_channel_description,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            showBadge = true,
        ),
        Spec(
            id = "minis_task_completed",
            nameRes = R.string.notif_task_completed_channel_name,
            descRes = R.string.notif_task_completed_channel_description,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
            showBadge = true,
        ),
        // Approval popups: HIGH so a backgrounded approval heads-up
        // instead of waiting in the shade. Replaces the old
        // minis_config_confirm channel (DEFAULT, frozen at creation),
        // which ApprovalNotifier deletes on install.
        Spec(
            id = "minis_approval_requests",
            nameRes = R.string.approval_notif_channel_name,
            descRes = R.string.approval_notif_channel_description,
            importance = NotificationManager.IMPORTANCE_HIGH,
            showBadge = true,
            enableVibration = true,
        ),
        Spec(
            id = "minis_file_guard",
            nameRes = R.string.file_guard_notif_channel,
            importance = NotificationManager.IMPORTANCE_HIGH,
        ),
        Spec(
            id = "minis_user_ask",
            nameRes = R.string.user_ask_notif_channel_name,
            descRes = R.string.user_ask_notif_channel_description,
            importance = NotificationManager.IMPORTANCE_HIGH,
            showBadge = true,
        ),
        Spec(
            id = "a11y_keep_online",
            nameRes = R.string.a11y_keep_online_channel,
            importance = NotificationManager.IMPORTANCE_LOW,
        ),
        Spec(
            id = "backup",
            nameRes = R.string.backup_notif_channel,
            importance = NotificationManager.IMPORTANCE_LOW,
        ),
        Spec(
            id = "oauth_wait",
            nameRes = R.string.oauth_wait_notif_channel,
            importance = NotificationManager.IMPORTANCE_LOW,
        ),
        Spec(
            id = "minis_alarms",
            nameRes = R.string.notif_alarm_channel_name,
            descRes = R.string.notif_alarm_channel_description,
            importance = NotificationManager.IMPORTANCE_HIGH,
            enableVibration = true,
        ),
        Spec(
            id = "minis_agent_notifications",
            nameRes = R.string.notif_agent_channel_name,
            descRes = R.string.notif_agent_channel_description,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        ),
    )

    private val byId: Map<String, Spec> = ALL.associateBy { it.id }

    fun spec(id: String): Spec? = byId[id]

    /**
     * Pure refresh decision: re-create only when the wording the system
     * holds differs from the wording the current language resolves to.
     * A missing description on either side counts as a difference when
     * the other side has one, so a channel created before its
     * description existed picks it up.
     */
    internal fun needsRefresh(
        existingName: String?,
        existingDesc: String?,
        desiredName: String,
        desiredDesc: String?,
    ): Boolean = existingName != desiredName || existingDesc != desiredDesc

    /** Create [id]'s channel if missing; re-word it if the language moved. */
    fun ensure(context: Context, id: String) {
        val spec = byId[id] ?: return
        apply(context, spec, createIfMissing = true)
    }

    /** Re-word every already-created channel in the current language. */
    fun refreshAll(context: Context) {
        for (spec in ALL) apply(context, spec, createIfMissing = false)
    }

    private fun apply(context: Context, spec: Spec, createIfMissing: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val strings = LocaleWrap.forStrings(context)
            val name = strings.getString(spec.nameRes)
            val desc = spec.descRes?.let { strings.getString(it) }
            val existing = manager.getNotificationChannel(spec.id)
            if (existing == null) {
                if (!createIfMissing) return
            } else if (!needsRefresh(existing.name?.toString(), existing.description, name, desc)) {
                return
            }
            // Same id as an existing channel: the system updates name and
            // description only and preserves the user's settings, so the
            // importance/badge/vibration below matter only at first
            // creation — where they reproduce the original creators'.
            val channel = NotificationChannel(spec.id, name, spec.importance).apply {
                if (desc != null) description = desc
                spec.showBadge?.let { setShowBadge(it) }
                if (spec.enableVibration) enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
    }
}
