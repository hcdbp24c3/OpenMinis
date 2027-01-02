package com.openminis.app.notification

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.openminis.app.MainActivity
import com.openminis.app.R
import com.openminis.app.accessibility.AccessibilityRecoveryManager
import com.openminis.app.agent.vault.VaultRequestCenter
import com.openminis.app.config.confirm.ApprovalKind
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.data.repository.BackgroundSettingsRepository
import com.openminis.app.i18n.LocaleWrap
import com.openminis.app.logging.AppLogger
import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.ui.fileguard.TrashConfirmUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Popup (heads-up) notification for every approval that waits while
 * Minis is in the background, so a background run is never silently
 * blocked on a dialog nobody can see.
 *
 * Sources reconciled in one pass, like [UserAskNotifier]:
 *  - the shared approval gate (shell, vault use First-use/Strict, SSH
 *    fingerprint trust + SSH actions, config changes, GitHub writes);
 *  - the vault fill form (missing entry);
 *  - offload tool permission (incl. Shizuku / accessibility CLIs),
 *    the settings gate, and Android runtime permission requests;
 *  - the accessibility repair prompt.
 * Plus capability nudges ([notifyCapability]) for Shizuku /
 * accessibility when the agent needs them and they are not granted —
 * those paths return an error instead of waiting, so there is no
 * pending dialog to observe.
 *
 * Rules: HIGH channel, only while backgrounded, once per request,
 * cancelled on resolve/timeout and on return to the app (the dialog
 * is visible then), body redacted + truncated, lock screen sees a
 * hidden public version. Actions are Open + Deny only — approving
 * shell/vault/SSH from a notification (possibly a locked screen)
 * would bypass reading the dialog, so Approve deliberately does not
 * exist here; Deny is the safe direction and needs no unlock.
 * Gated by the "Approval popups" toggle (default on) and the WAITING
 * event-sound toggle. Missing POST_NOTIFICATIONS never crashes: the
 * popup is held unmarked and posted if the permission arrives while
 * the request still waits.
 */
object ApprovalNotifier {
    private const val TAG = "ApprovalNotify"
    const val CHANNEL_ID = "minis_approval_requests"
    private const val NOTIFICATION_ID = 7302

    internal const val EXTRA_SOURCE = "approvalSource"
    internal const val EXTRA_ID = "approvalId"

    private val installed = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: Context
    private lateinit var settings: BackgroundSettingsRepository

    /** Keys currently posted, and keys already popped (no re-arm). Main thread. */
    private val posted = HashMap<String, String>()
    private val notified = HashSet<String>()
    private val capabilityLastNudge = HashMap<ApprovalKind, Long>()

    private val _heldForPermission = MutableStateFlow(false)

    /** True while a popup could not post for want of POST_NOTIFICATIONS. */
    val heldForPermission: StateFlow<Boolean> = _heldForPermission.asStateFlow()

    private data class Popup(
        val key: String,
        val kind: ApprovalKind,
        @StringRes val titleRes: Int,
        val body: String,
        val sessionId: String?,
        val denySource: String?,
        val denyId: String?,
        val timeoutMs: Long?,
        val waitingCount: Int = 1,
    )

    fun install(context: Context, backgroundSettings: BackgroundSettingsRepository) {
        if (!installed.compareAndSet(false, true)) return
        app = context.applicationContext
        settings = backgroundSettings
        // The old DEFAULT-importance config channel is replaced by the
        // HIGH approval channel; delete it so system settings does not
        // keep a dead entry.
        runCatching {
            app.getSystemService(NotificationManager::class.java)
                ?.deleteNotificationChannel("minis_config_confirm")
        }
        NotificationChannels.ensure(app, CHANNEL_ID)
        val foreground = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
            .map { it.isAtLeast(Lifecycle.State.STARTED) }
        scope.launch {
            combine(
                ConfigConfirmationGate.pending,
                ConfigConfirmationGate.pendingCount,
                VaultRequestCenter.pending,
                OffloadPermissionManager.pendingRequest,
                OffloadPermissionManager.pendingSettingsGate,
                OffloadPermissionManager.pendingAndroidPermission,
                AccessibilityRecoveryManager.pendingPrompt,
                TrashConfirmUi.question,
                foreground,
                settings.approvalNotificationsEnabled,
            ) { values -> values }
                .collect { runCatching { sync() }.onFailure {
                    AppLogger.warning(TAG, "sync failed: ${it.javaClass.simpleName}: ${it.message}")
                } }
        }
    }

    private fun appInForeground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun currentPopups(): List<Popup> {
        val out = ArrayList<Popup>()
        ConfigConfirmationGate.pending.value?.let { out += gatePopup(it) }
        VaultRequestCenter.pending.value?.let { req ->
            out += Popup(
                key = "vault-request:${req.id}",
                kind = ApprovalKind.VAULT_REQUEST,
                titleRes = R.string.approval_notif_title_vault_request,
                body = ApprovalNotificationPlan.summary(
                    listOf(req.suggestedName, req.purpose).filter { it.isNotBlank() }
                        .joinToString(" — "),
                ),
                sessionId = req.sessionId,
                denySource = "vault-request",
                denyId = req.id,
                timeoutMs = VaultRequestCenter.REQUEST_TIMEOUT_MS,
            )
        }
        OffloadPermissionManager.pendingRequest.value?.let { req ->
            val kind = when (req.toolName) {
                "shizuku_cli" -> ApprovalKind.SHIZUKU
                "a11y_cli" -> ApprovalKind.ACCESSIBILITY
                else -> ApprovalKind.TOOL_PERMISSION
            }
            out += Popup(
                key = "tool:${req.toolName}:${req.sessionId}",
                kind = kind,
                titleRes = titleRes(kind),
                body = ApprovalNotificationPlan.summary("${req.toolTitle} — ${req.description}"),
                sessionId = req.sessionId.takeIf {
                    it != OffloadPermissionManager.OFFLOAD_GLOBAL_SESSION_ID
                },
                denySource = "tool",
                denyId = req.toolName,
                timeoutMs = OffloadPermissionManager.DECISION_TIMEOUT_MS,
            )
        }
        OffloadPermissionManager.pendingSettingsGate.value?.let { req ->
            out += Popup(
                key = "settings-gate:${req.id}",
                kind = ApprovalKind.SETTINGS_GATE,
                titleRes = R.string.approval_notif_title_settings_gate,
                body = ApprovalNotificationPlan.summary("${req.title} — ${req.message}"),
                sessionId = null,
                denySource = "settings-gate",
                denyId = req.id,
                timeoutMs = OffloadPermissionManager.DECISION_TIMEOUT_MS,
            )
        }
        OffloadPermissionManager.pendingAndroidPermission.value?.let { req ->
            out += Popup(
                key = "android-permission:${req.permissions.joinToString(",")}",
                kind = ApprovalKind.ANDROID_PERMISSION,
                titleRes = R.string.approval_notif_title_android_permission,
                body = req.permissions.joinToString(", ") { it.substringAfterLast('.') },
                sessionId = null,
                denySource = "android-permission",
                denyId = req.permissions.joinToString(","),
                timeoutMs = OffloadPermissionManager.SYSTEM_DIALOG_TIMEOUT_MS,
            )
        }
        AccessibilityRecoveryManager.pendingPrompt.value?.let {
            out += Popup(
                key = "a11y-repair",
                kind = ApprovalKind.ACCESSIBILITY,
                titleRes = R.string.approval_notif_title_accessibility,
                body = "", // filled from strings at post time
                sessionId = null,
                denySource = "a11y-repair",
                denyId = "a11y-repair",
                timeoutMs = AccessibilityRecoveryManager.PROMPT_TIMEOUT_MS,
            )
        }
        TrashConfirmUi.question.value?.let { q ->
            out += Popup(
                key = "trash:${q.id}",
                kind = ApprovalKind.TRASH,
                titleRes = R.string.approval_notif_title_trash,
                body = "",
                sessionId = null,
                denySource = "trash",
                denyId = q.id,
                timeoutMs = 120_000L,
            )
        }
        return out
    }

    private fun gatePopup(change: PendingConfigChange): Popup = Popup(
        key = "gate:${change.id}",
        kind = change.kind,
        titleRes = titleRes(change.kind),
        body = ApprovalNotificationPlan.summary(
            change.caption?.takeIf { it.isNotBlank() }
                ?: change.items.joinToString(", ") { it.displayName },
        ),
        sessionId = change.sessionId,
        denySource = "gate",
        denyId = change.id,
        timeoutMs = ConfigConfirmationGate.TIMEOUT_MS,
        waitingCount = ConfigConfirmationGate.pendingCount.value.coerceAtLeast(1),
    )

    @StringRes
    private fun titleRes(kind: ApprovalKind): Int = when (kind) {
        ApprovalKind.SHELL -> R.string.approval_notif_title_shell
        ApprovalKind.VAULT -> R.string.approval_notif_title_vault
        ApprovalKind.VAULT_REQUEST -> R.string.approval_notif_title_vault_request
        ApprovalKind.SSH_TRUST -> R.string.approval_notif_title_ssh_trust
        ApprovalKind.SSH_ACTION -> R.string.approval_notif_title_ssh_action
        ApprovalKind.CONFIG -> R.string.approval_notif_title_config
        ApprovalKind.GITHUB -> R.string.approval_notif_title_github
        ApprovalKind.TOOL_PERMISSION -> R.string.approval_notif_title_tool
        ApprovalKind.SETTINGS_GATE -> R.string.approval_notif_title_settings_gate
        ApprovalKind.ANDROID_PERMISSION -> R.string.approval_notif_title_android_permission
        ApprovalKind.SHIZUKU -> R.string.approval_notif_title_shizuku
        ApprovalKind.ACCESSIBILITY -> R.string.approval_notif_title_accessibility
        ApprovalKind.TRASH -> R.string.approval_notif_title_trash
    }

    private fun sync() {
        val popups = currentPopups()
        val liveKeys = popups.map { it.key }.toSet()
        // Resolved / timed out: popup goes, and the key may pop again
        // for a genuinely new request.
        for (key in posted.keys.toList()) {
            if (key !in liveKeys) cancelPosted(key)
        }
        notified.retainAll(liveKeys)
        val foreground = appInForeground()
        val enabled = settings.approvalNotificationsEnabled.value
        if (foreground || !enabled) {
            // Dialog is on screen (or popups are off): clear posted
            // ones without re-arming the same request.
            for (key in posted.keys.toList()) cancelPosted(key)
            return
        }
        var held = false
        for (popup in popups) {
            if (!ApprovalNotificationPlan.shouldPost(
                    appInForeground = false,
                    enabled = true,
                    alreadyPosted = popup.key in notified,
                )
            ) continue
            if (!NotificationPermissionFlow.isGranted(app)) {
                held = true
                NotificationPermissionFlow.noteBlocked("approval", popup.key)
                continue
            }
            if (post(popup)) notified += popup.key
        }
        _heldForPermission.value = held
    }

    /**
     * Gate hook (ConfigConfirmationGate.backgroundNotifier): post the
     * front-of-queue approval now if backgrounded. Returns true only
     * when a popup actually posted, matching the gate's dedupe.
     */
    fun notifyGateIfBackgrounded(change: PendingConfigChange): Boolean {
        if (!installed.get()) return false
        val popup = gatePopup(change)
        if (!ApprovalNotificationPlan.shouldPost(
                appInForeground = appInForeground(),
                enabled = settings.approvalNotificationsEnabled.value,
                alreadyPosted = popup.key in notified,
            )
        ) return false
        if (!NotificationPermissionFlow.isGranted(app)) {
            _heldForPermission.value = true
            NotificationPermissionFlow.noteBlocked("approval", popup.key)
            return false
        }
        val ok = post(popup)
        if (ok) notified += popup.key
        return ok
    }

    fun cancelGate(changeId: String) {
        if (!installed.get()) return
        cancelPosted("gate:$changeId")
        notified.remove("gate:$changeId")
    }

    /**
     * Shizuku / accessibility needed by the agent but not granted:
     * those calls fail instead of waiting, so nudge (throttled) with a
     * tap straight to the granting screen.
     */
    fun notifyCapability(kind: ApprovalKind) {
        if (!installed.get()) return
        scope.launch {
            if (appInForeground() || !settings.approvalNotificationsEnabled.value) return@launch
            val now = System.currentTimeMillis()
            if (!ApprovalNotificationPlan.capabilityNudgeDue(capabilityLastNudge[kind], now)) {
                return@launch
            }
            if (!NotificationPermissionFlow.isGranted(app)) {
                _heldForPermission.value = true
                NotificationPermissionFlow.noteBlocked("approval-capability", kind.name)
                return@launch
            }
            val strings = LocaleWrap.forStrings(app)
            val popup = Popup(
                key = "capability:${kind.name}",
                kind = kind,
                titleRes = titleRes(kind),
                body = strings.getString(
                    if (kind == ApprovalKind.SHIZUKU) R.string.approval_notif_shizuku_body
                    else R.string.approval_notif_accessibility_body,
                ),
                sessionId = null,
                denySource = null,
                denyId = null,
                timeoutMs = null,
            )
            if (post(popup)) capabilityLastNudge[kind] = now
        }
    }

    private fun post(popup: Popup): Boolean {
        val nm = NotificationManagerCompat.from(app)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !nm.areNotificationsEnabled()) {
            return false
        }
        NotificationChannels.ensure(app, CHANNEL_ID)
        val strings = LocaleWrap.forStrings(app)
        val title = strings.getString(popup.titleRes)
        val body = popup.body.ifBlank {
            strings.getString(
                if (popup.kind == ApprovalKind.ACCESSIBILITY) {
                    R.string.approval_notif_accessibility_body
                } else {
                    R.string.approval_notif_body_waiting
                },
            )
        }
        val open = openIntent(popup)
        val builder = NotificationCompat.Builder(strings, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setSilent(EventSounds.isSilent(app, EventSounds.Event.WAITING))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(strings, CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(strings.getString(R.string.approval_notif_hidden_body))
                    .build(),
            )
            .addAction(0, strings.getString(R.string.approval_notif_open), open)
        if (popup.waitingCount > 1) {
            builder.setSubText(
                strings.getString(R.string.approval_notif_body_more, popup.waitingCount),
            )
            builder.setNumber(popup.waitingCount)
        }
        popup.timeoutMs?.let { builder.setTimeoutAfter(it) }
        if (popup.denySource != null && popup.denyId != null) {
            builder.addAction(
                0,
                strings.getString(R.string.approval_notif_deny),
                denyIntent(popup.denySource, popup.denyId),
            )
        }
        val tag = ApprovalNotificationPlan.tag(popup.key.substringBefore(':'), popup.key)
        return try {
            nm.notify(tag, NOTIFICATION_ID, builder.build())
            posted[popup.key] = tag
            AppLogger.info(TAG, "popup kind=${popup.kind} key=${popup.key.take(24)}")
            true
        } catch (se: SecurityException) {
            NotificationPermissionFlow.noteBlocked("approval", popup.key)
            false
        }
    }

    private fun openIntent(popup: Popup): PendingIntent {
        val link = ApprovalNotificationPlan.deepLink(popup.kind, popup.sessionId)
        val intent = if (link != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(link), app, MainActivity::class.java)
        } else {
            Intent(app, MainActivity::class.java)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            app, "open/${popup.key}".hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun denyIntent(source: String, id: String): PendingIntent {
        val intent = Intent(app, ApprovalNotificationReceiver::class.java)
            .setAction("com.openminis.app.APPROVAL_DENY")
            .setData(Uri.parse("minis-approval://$source/${Uri.encode(id)}"))
            .putExtra(EXTRA_SOURCE, source)
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            app, "deny/$source/$id".hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun cancelPosted(key: String) {
        val tag = posted.remove(key) ?: return
        NotificationManagerCompat.from(app).cancel(tag, NOTIFICATION_ID)
    }

    /** Receiver entry: clear the popup for a denied request. */
    internal fun cancelByKey(key: String) {
        if (!installed.get()) return
        cancelPosted(key)
        notified.remove(key)
    }
}
