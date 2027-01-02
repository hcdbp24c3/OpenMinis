package com.openminis.app.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openminis.app.accessibility.AccessibilityRecoveryManager
import com.openminis.app.agent.vault.VaultRequestCenter
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.fileguard.TrashConfirmGate
import com.openminis.app.offload.OffloadPermissionManager

/**
 * Deny action of an approval popup. Deny only — there is no Approve
 * action, so nothing here can grant shell/vault/SSH access from a
 * notification. Every branch matches the still-pending request by id
 * before resolving, so a stale popup cannot deny the next request.
 */
class ApprovalNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val source = intent.getStringExtra(ApprovalNotifier.EXTRA_SOURCE) ?: return
        val id = intent.getStringExtra(ApprovalNotifier.EXTRA_ID) ?: return
        when (source) {
            "gate" -> {
                ConfigConfirmationGate.rejectById(id)
                ApprovalNotifier.cancelGate(id)
            }
            "vault-request" -> {
                VaultRequestCenter.cancel(id)
                ApprovalNotifier.cancelByKey("vault-request:$id")
            }
            "tool" -> {
                val pending = OffloadPermissionManager.pendingRequest.value
                if (pending?.toolName == id) {
                    OffloadPermissionManager.respondToRequest(
                        OffloadPermissionManager.Response.DENY_ONCE,
                    )
                    ApprovalNotifier.cancelByKey("tool:${pending.toolName}:${pending.sessionId}")
                }
            }
            "settings-gate" -> {
                val pending = OffloadPermissionManager.pendingSettingsGate.value
                if (pending?.id == id) {
                    OffloadPermissionManager.respondToSettingsGate(
                        pending,
                        OffloadPermissionManager.SettingsGateDecision.CANCEL,
                    )
                    ApprovalNotifier.cancelByKey("settings-gate:$id")
                }
            }
            "android-permission" -> {
                val pending = OffloadPermissionManager.pendingAndroidPermission.value
                if (pending?.permissions?.joinToString(",") == id) {
                    OffloadPermissionManager.respondToAndroidPermission(
                        OffloadPermissionManager.AndroidPermissionResult.DENIED,
                    )
                    ApprovalNotifier.cancelByKey("android-permission:$id")
                }
            }
            "trash" -> {
                TrashConfirmGate.shared.respond(id, false)
                ApprovalNotifier.cancelByKey("trash:$id")
            }
            "a11y-repair" -> {
                AccessibilityRecoveryManager.respond(
                    AccessibilityRecoveryManager.Decision.CANCEL,
                )
                ApprovalNotifier.cancelByKey("a11y-repair")
            }
        }
    }
}
