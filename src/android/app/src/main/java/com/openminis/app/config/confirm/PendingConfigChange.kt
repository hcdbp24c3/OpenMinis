package com.openminis.app.config.confirm

import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.readable.ReadableSummary
import java.util.UUID

/**
 * One row in a pending change request. A single CLI call may carry
 * multiple changes (`set-batch`); they're presented in a single dialog
 * and confirmed/rejected as a unit (with per-row reject toggles).
 */
data class PendingConfigChangeItem(
    val id: String = UUID.randomUUID().toString(),
    /** Label shown in the row. Comes from the field's [displayName]. */
    val displayName: String,
    /** Dot path; shown in fine print. */
    val path: String,
    /** Old value (humanized). Empty for add-collection rows. */
    val oldDisplay: String,
    /** New value (humanized). Empty for remove rows. */
    val newDisplay: String,
    /** Verb shown in the row (set / append / remove / add / hide / revert). */
    val verb: String,
    val risk: ConfigRisk,
    /**
     * [T-config-readable] Human-readable description of this row, shown under
     * the raw old → new. User-facing only; never sent to the CLI.
     */
    val readable: ReadableSummary? = null,
    /** Per-row reject toggle, defaults true (allow). */
    val isApproved: Boolean = true,
)

/**
 * What kind of approval is waiting. Drives the popup notification's
 * title and where tapping it lands; the dialog itself is unchanged.
 */
enum class ApprovalKind {
    SHELL, VAULT, VAULT_REQUEST, SSH_TRUST, SSH_ACTION, CONFIG, GITHUB,
    TOOL_PERMISSION, SETTINGS_GATE, ANDROID_PERMISSION, SHIZUKU, ACCESSIBILITY, TRASH,
}

/** A queued CLI request awaiting user confirmation. */
data class PendingConfigChange(
    val id: String = UUID.randomUUID().toString(),
    val items: List<PendingConfigChangeItem>,
    val caption: String?,
    val kind: ApprovalKind = ApprovalKind.CONFIG,
    /** Chat that asked, when known: the popup tap opens that session. */
    val sessionId: String? = null,
)

/** Final disposition the gate reports back to the bridge. */
sealed class ConfirmOutcome {
    /** User approved with the given (possibly per-row toggled) item set. */
    data class Approved(val items: List<PendingConfigChangeItem>) : ConfirmOutcome()
    /** User cancelled. */
    object Rejected : ConfirmOutcome()
    /** No user response within the gate's timeout window. */
    object TimedOut : ConfirmOutcome()
}
