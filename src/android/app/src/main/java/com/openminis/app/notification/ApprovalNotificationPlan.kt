package com.openminis.app.notification

import com.openminis.app.config.confirm.ApprovalKind

/**
 * Pure decisions for approval popup notifications: what may be shown,
 * where a tap lands, and when a capability nudge may repeat. No Android
 * types, so the rules are JVM-tested (ApprovalNotificationPlanTest).
 */
object ApprovalNotificationPlan {

    /** Notification tag per pending request; one popup per request. */
    fun tag(source: String, id: String): String = "approval-$source-$id"

    /**
     * Post only while the dialog cannot be seen: app away, toggle on,
     * and this request not already popped. Returning to the app cancels
     * posted popups but does not re-arm them for the same request.
     */
    fun shouldPost(
        appInForeground: Boolean,
        enabled: Boolean,
        alreadyPosted: Boolean,
    ): Boolean = !appInForeground && enabled && !alreadyPosted

    /** Capability nudges (Shizuku/a11y not granted) repeat at most this often. */
    const val CAPABILITY_NUDGE_COOLDOWN_MS: Long = 10 * 60_000L

    fun capabilityNudgeDue(lastNudgeMs: Long?, nowMs: Long): Boolean =
        lastNudgeMs == null || nowMs - lastNudgeMs >= CAPABILITY_NUDGE_COOLDOWN_MS

    /**
     * Where tapping lands. A known session opens that chat (the dialog
     * host is root-mounted, so it shows over it); capability kinds open
     * the exact settings screen that grants them; anything else just
     * foregrounds the app where the root dialog is waiting.
     */
    fun deepLink(kind: ApprovalKind, sessionId: String?): String? = when {
        kind == ApprovalKind.SHIZUKU -> "minis://settings/shizuku"
        kind == ApprovalKind.ACCESSIBILITY -> "minis://settings/system-permissions"
        !sessionId.isNullOrBlank() -> "minis://session/$sessionId"
        kind == ApprovalKind.SSH_TRUST || kind == ApprovalKind.SSH_ACTION ->
            "minis://settings/ssh"
        kind == ApprovalKind.VAULT || kind == ApprovalKind.VAULT_REQUEST ->
            "minis://settings/vault"
        else -> null
    }

    const val SUMMARY_MAX_CHARS = 240

    private val secretAssignment = Regex(
        """(?i)\b(token|password|passwd|secret|api[_-]?key|auth|credential|private[_-]?key)\b(\s*[:=]\s*|\s+)("[^"]*"|'[^']*'|\S+)""",
    )
    private val bearer = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val urlUserinfo = Regex("""://[^/\s:@]+:[^/\s@]+@""")
    private val longToken = Regex("""\b[A-Za-z0-9+/=_-]{40,}\b""")

    /**
     * One-line, lock-screen-safe summary. The dialog shows the full
     * caption; the popup must not: inline secrets are masked, long
     * token-looking runs are masked, and the text is cut short.
     */
    fun summary(raw: String?): String {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        text = secretAssignment.replace(text) { m -> "${m.groupValues[1]}=•••" }
        text = bearer.replace(text) { m -> "${m.groupValues[1]} •••" }
        text = urlUserinfo.replace(text, "://•••@")
        text = longToken.replace(text, "•••")
        text = text.replace(Regex("\\s+"), " ")
        return if (text.length <= SUMMARY_MAX_CHARS) text
        else text.take(SUMMARY_MAX_CHARS - 1).trimEnd() + "…"
    }
}
