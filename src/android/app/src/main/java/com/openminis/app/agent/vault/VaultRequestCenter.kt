package com.openminis.app.agent.vault

import android.content.Context
import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.ConfirmOutcome
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem
import com.openminis.app.data.vault.SecureVaultStore
import com.openminis.app.data.vault.VaultApprovalMode
import com.openminis.app.data.vault.VaultEntry
import com.openminis.app.data.vault.VaultKind
import com.openminis.app.data.vault.VaultOrigin
import com.openminis.app.data.vault.VaultSecret
import com.openminis.app.data.vault.VaultSessionSecrets
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.resume

/**
 * [T-secure-vault] The runtime behind `vault_request` and vault use approval.
 *
 * Entry: the tool call suspends on a continuation while the app-level dialog
 * (VaultRequestHost, mounted at the root like the config-confirm dialog)
 * collects the secret. The value goes dialog -> store; it never enters the
 * tool arguments, the tool result, or any log line. One request at a time —
 * a second concurrent call queues behind the first rather than stacking
 * dialogs.
 *
 * Use: governed by the approval mode in Settings › Secure vault
 * ([VaultApprovalMode]). Never ask (default) uses an existing entry at
 * once — the only prompt is the fill form for a missing entry. First use
 * asks once per conversation + entry + scope through
 * [ConfigConfirmationGate], the same one-dialog approval the shell uses,
 * naming the entry — never the value. Strict asks on every use and a
 * strict approval is one-shot — it records no grant for later.
 * Boundaries that are not approval hold in every mode: origin binding,
 * scrubbing, the audit ledger, the sub-agent block, Allow-in-shell off,
 * and use-once claiming.
 */
object VaultRequestCenter {

    /** What the agent asked for. No secret material anywhere in here. */
    data class Request(
        val id: String = UUID.randomUUID().toString(),
        val sessionId: String?,
        /** Why the agent needs it, in the agent's words, shown to the user. */
        val purpose: String,
        val suggestedName: String,
        val kind: VaultKind,
        val host: String,
    )

    sealed class Outcome {
        /** Stored (or already existed); [entry] is metadata only. */
        data class Saved(val entry: VaultEntry, val alreadyExisted: Boolean) : Outcome()

        /** The user cancelled, or nobody answered in time. */
        object Cancelled : Outcome()
    }

    private val lock = Any()
    private val _pending = MutableStateFlow<Request?>(null)

    /** The request the dialog should show, if any. */
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    private val waiters = HashMap<String, CancellableContinuation<Outcome>>()
    private val queue = ArrayDeque<Request>()

    /** How long the entry dialog waits before the call is cancelled cleanly. */
    const val REQUEST_TIMEOUT_MS: Long = 5 * 60_000L

    /**
     * Ask the user for a credential. If an entry with the suggested name
     * already exists it is returned at once — the agent asked for "the
     * Coolify key", and re-typing it helps nobody. Otherwise the dialog
     * shows and this suspends until the user saves or cancels.
     */
    suspend fun request(context: Context, store: SecureVaultStore, request: Request): Outcome {
        store.entry(request.suggestedName)?.let {
            return Outcome.Saved(it, alreadyExisted = true)
        }
        val outcome = withTimeoutOrNull<Outcome>(REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                synchronized(lock) {
                    waiters[request.id] = cont
                    if (_pending.value == null) {
                        _pending.value = request
                    } else {
                        queue.addLast(request)
                    }
                }
                cont.invokeOnCancellation { resolve(request.id, Outcome.Cancelled) }
            }
        } ?: Outcome.Cancelled
        if (outcome is Outcome.Cancelled) resolve(request.id, Outcome.Cancelled)
        return outcome
    }

    /**
     * The dialog's Save: seal the secret into the store and release the
     * waiting tool call with metadata only.
     */
    fun submit(
        store: SecureVaultStore,
        requestId: String,
        name: String,
        username: String,
        secret: String,
        host: String,
        useOnce: Boolean,
    ) {
        val request = synchronized(lock) {
            _pending.value?.takeIf { it.id == requestId }
                ?: queue.firstOrNull { it.id == requestId }
        } ?: return
        val entry = store.put(
            name = name.ifBlank { request.suggestedName },
            kind = request.kind,
            host = host,
            secret = VaultSecret(username = username.trim(), secret = secret),
            useOnce = useOnce,
            auditScope = "request",
        )
        resolve(requestId, Outcome.Saved(entry, alreadyExisted = false))
    }

    fun cancel(requestId: String) = resolve(requestId, Outcome.Cancelled)

    private fun resolve(requestId: String, outcome: Outcome) {
        val cont: CancellableContinuation<Outcome>?
        synchronized(lock) {
            cont = waiters.remove(requestId)
            queue.removeAll { it.id == requestId }
            if (_pending.value?.id == requestId) {
                _pending.value = queue.removeFirstOrNull()
            }
        }
        if (cont != null && cont.isActive) cont.resume(outcome)
    }

    // ── use approval ────────────────────────────────────────────────────────

    /** (sessionId, entryId, scope) triples the user approved this process. */
    private val grants = HashSet<Triple<String, String, String>>()

    internal fun grantKey(sessionId: String?, entryId: String, scope: String) =
        Triple(sessionId ?: "", entryId, scope)

    internal fun isGranted(sessionId: String?, entryId: String, scope: String): Boolean =
        synchronized(lock) { grantKey(sessionId, entryId, scope) in grants }

    internal fun grant(sessionId: String?, entryId: String, scope: String) {
        synchronized(lock) { grants += grantKey(sessionId, entryId, scope) }
    }

    internal fun clearGrantsForTest() {
        synchronized(lock) { grants.clear() }
    }

    /**
     * The whole approval-mode rule in one place: Never ask never asks;
     * First use asks until this conversation+entry+scope is granted;
     * Strict always asks, so a remembered grant never waives it.
     */
    internal fun needsApproval(granted: Boolean, mode: VaultApprovalMode): Boolean =
        when (mode) {
            VaultApprovalMode.NEVER -> false
            VaultApprovalMode.FIRST_USE -> !granted
            VaultApprovalMode.STRICT -> true
        }

    /** Legacy strict-toggle form of [needsApproval]. */
    internal fun needsApproval(granted: Boolean, strict: Boolean): Boolean =
        needsApproval(
            granted,
            if (strict) VaultApprovalMode.STRICT else VaultApprovalMode.FIRST_USE,
        )

    internal const val SUB_AGENT_BLOCKED =
        "a sub agent cannot use the secure vault. Report what is needed to the " +
            "parent agent, which can run it itself. Do not work around it."

    /**
     * May [entry] be used for [scope] ("shell env NAME", "fetch <origin>")
     * in this conversation, under approval [mode]? The dialog names the
     * entry and where it goes, never the value. Returns null when
     * allowed, else the tool-result text explaining the refusal.
     * Sub agents are refused in every mode, Never ask included.
     */
    suspend fun approveUse(
        sessionId: String?,
        entry: VaultEntry,
        scope: String,
        detail: String,
        isSubAgent: Boolean,
        mode: VaultApprovalMode = VaultApprovalMode.NEVER,
        bypass: Boolean = false,
    ): String? {
        if (isSubAgent) {
            return "Error: using vault entry \"${entry.name}\" is refused: $SUB_AGENT_BLOCKED"
        }
        // [T-full-access-preset] An explicitly selected FULL_ACCESS preset
        // waives the use dialog for entries that are ALREADY stored. It
        // does not create secrets or bypass the origin binding, the
        // sub-agent block above, or any other rule — those are not prompts.
        if (bypass) return null
        if (!needsApproval(isGranted(sessionId, entry.id, scope), mode)) return null
        val change = PendingConfigChange(
            items = listOf(
                PendingConfigChangeItem(
                    displayName = "Use vault entry \"${entry.name}\"",
                    path = scope,
                    oldDisplay = "",
                    newDisplay = detail,
                    verb = "use",
                    risk = ConfigRisk.SENSITIVE,
                ),
            ),
            caption = "The value stays inside the app: it is injected where shown and " +
                "scrubbed from output. It is not shown to the model." +
                if (mode == VaultApprovalMode.STRICT) {
                    " Strict vault mode is on, so approval is asked for every use."
                } else {
                    ""
                },
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change)) {
            is ConfirmOutcome.Approved -> {
                if (outcome.items.any { it.isApproved }) {
                    // A strict approval covers this one use only; recording
                    // a grant would let a later first-use use skip the
                    // dialog on the strength of an approval given under
                    // strict rules.
                    if (mode == VaultApprovalMode.FIRST_USE) grant(sessionId, entry.id, scope)
                    null
                } else {
                    DECLINED
                }
            }
            ConfirmOutcome.Rejected -> DECLINED
            ConfirmOutcome.TimedOut ->
                "Error: using vault entry \"${entry.name}\" needs the user's approval and " +
                    "they did not answer in time. It was NOT used. Tell the user what is waiting."
        }
    }

    private const val DECLINED =
        "Error: the user declined this vault use. The credential was NOT used. " +
            "Do not retry it or reach the same result another way; ask the user how to proceed."

    /**
     * Resolve an entry for use: sub-agent block, origin binding,
     * approval, use-once claim, secret open, session scrub registration,
     * last-used stamp, audit. Returns the secret, or the error text the
     * model should read. The caller deletes a use-once entry after the
     * use is dispatched ([consumeIfUseOnce]); a use that never dispatches
     * because resolving failed releases its claim here.
     *
     * [scopeKind] is "shell" or "fetch" (the audit scope); [target] is
     * the fetch origin, null for shell use; [auditTarget] names where the
     * credential goes (origin or env name) without any value.
     */
    suspend fun resolveForUse(
        store: SecureVaultStore,
        sessionId: String?,
        entry: VaultEntry,
        scope: String,
        detail: String,
        target: VaultOrigin?,
        isSubAgent: Boolean,
        bypass: Boolean = false,
        scopeKind: String = if (target != null) "fetch" else "shell",
        auditTarget: String = target?.toString().orEmpty(),
    ): Pair<VaultSecret?, String?> {
        // Mode read fresh from the store at each use: changing it in
        // Settings applies to the very next use, grants notwithstanding.
        val mode = store.approvalMode
        fun denied(error: String): Pair<VaultSecret?, String?> {
            store.recordAudit(
                event = "use_denied", entry = entry, scope = scopeKind,
                result = "denied", approvalMode = mode, target = auditTarget,
            )
            return null to error
        }
        if (isSubAgent) {
            return denied(
                "Error: using vault entry \"${entry.name}\" is refused: $SUB_AGENT_BLOCKED",
            )
        }
        if (target != null && !SecureVaultStore.originAllowed(entry.host, target)) {
            return denied(
                "Error: vault entry \"${entry.name}\" is bound to " +
                    "\"${entry.host}\" and cannot be sent to \"$target\". " +
                    "Ask the user for a credential for that origin with vault_request.",
            )
        }
        approveUse(sessionId, entry, scope, detail, isSubAgent, mode = mode, bypass = bypass)
            ?.let { return denied(it) }
        // Claim before opening: a parallel second use of a use-once entry
        // is refused here instead of both dispatching the credential.
        val claim = store.claimUseOnce(entry)
        if (claim < 0L) {
            return denied(
                "Error: vault entry \"${entry.name}\" is use-once and is already " +
                    "being used by a parallel call, or no longer exists. It was NOT " +
                    "used again. Ask the user for a new credential if one is still needed.",
            )
        }
        val secret = store.secret(entry)
        if (secret == null) {
            store.releaseUseOnceClaim(entry, claim)
            return denied(
                "Error: vault entry \"${entry.name}\" exists but its value " +
                    "cannot be opened on this device (the keystore key is gone, e.g. after a " +
                    "device transfer). Ask the user to enter it again with vault_request " +
                    "under a new name, or replace it in Settings > Secure vault.",
            )
        }
        VaultSessionSecrets.register(secret)
        store.markUsed(entry)
        store.recordAudit(
            event = "use", entry = entry, scope = scopeKind,
            result = "allowed", approvalMode = mode, target = auditTarget,
        )
        return secret to null
    }

    /** Delete a use-once entry after its use. No-op for ordinary entries. */
    fun consumeIfUseOnce(store: SecureVaultStore, entry: VaultEntry) {
        if (entry.useOnce) store.delete(entry.id)
    }
}
