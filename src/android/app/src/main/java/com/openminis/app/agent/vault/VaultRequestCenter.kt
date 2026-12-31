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
 * ([VaultApprovalMode]). Never ask (default for a new vault) uses an
 * existing entry at once — the only prompt is the fill form for a missing
 * entry. First use asks once per conversation + entry + scope through
 * [ConfigConfirmationGate], the same one-dialog approval the shell uses,
 * naming the entry — never the value. Strict asks on every use and a
 * strict approval is one-shot — it records no grant for later. An
 * explicitly chosen First-use/Strict mode is not waived by the
 * FULL_ACCESS preset. Two boundaries sit outside the mode: an entry with
 * no origin binding is refused for web_fetch in every mode, and shell
 * use of a bound entry asks once per conversation even in Never-ask
 * (the binding pins fetch only; a shell command can send the value
 * anywhere, so the user sees that choice once). Origin binding,
 * scrubbing, the audit ledger, the sub-agent/headless block,
 * Allow-in-shell off, and use-once claiming hold in every mode.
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

        /**
         * An entry with the suggested name exists but is not what was
         * asked for (different kind, or bound to a different origin).
         * Returning it anyway would hand back a credential for the wrong
         * service; overwriting it would destroy the stored one.
         */
        data class Conflict(val entry: VaultEntry, val reason: String) : Outcome()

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
     * already exists and matches what was asked for (kind, and the
     * requested origin when one was named) it is returned at once — the
     * agent asked for "the Coolify key", and re-typing it helps nobody.
     * A same-name entry for a different kind/origin is a [Outcome.Conflict],
     * never silently returned or overwritten. Otherwise the dialog shows
     * and this suspends until the user saves or cancels.
     */
    suspend fun request(context: Context, store: SecureVaultStore, request: Request): Outcome {
        store.entry(request.suggestedName)?.let { existing ->
            val requestedBinding = SecureVaultStore.normalizeBinding(request.host).orEmpty()
            val kindMatches = existing.kind == request.kind
            val bindingMatches = requestedBinding.isEmpty() ||
                requestedBinding == existing.host
            return if (kindMatches && bindingMatches) {
                store.recordAudit(
                    event = "request", entry = existing, scope = "request",
                    result = "already_exists",
                )
                Outcome.Saved(existing, alreadyExisted = true)
            } else {
                Outcome.Conflict(
                    existing,
                    "a vault entry named \"${existing.name}\" already exists" +
                        (if (!kindMatches) {
                            " as a ${existing.kind.wire}, not a ${request.kind.wire}"
                        } else {
                            ""
                        }) +
                        (if (!bindingMatches) {
                            " bound to \"${existing.host.ifEmpty { "no origin" }}\", " +
                                "not \"$requestedBinding\""
                        } else {
                            ""
                        }) +
                        ". It was NOT returned or overwritten. Ask again under a " +
                        "different name, or ask the user to edit it in " +
                        "Settings > Secure vault.",
                )
            }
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
     * waiting tool call with metadata only. False when nothing was
     * stored — the chosen name already exists (the dialog stays open so
     * the user can rename; the existing entry is never overwritten), the
     * binding does not parse, or the Keystore refused — so the dialog can
     * say so instead of closing on a silent failure.
     */
    fun submit(
        store: SecureVaultStore,
        requestId: String,
        name: String,
        username: String,
        secret: String,
        host: String,
        useOnce: Boolean,
    ): Boolean {
        val request = synchronized(lock) {
            _pending.value?.takeIf { it.id == requestId }
                ?: queue.firstOrNull { it.id == requestId }
        } ?: return false
        val entry = runCatching {
            store.put(
                name = name.ifBlank { request.suggestedName },
                kind = request.kind,
                host = host,
                secret = VaultSecret(username = username.trim(), secret = secret),
                useOnce = useOnce,
                auditScope = "request",
            )
        }.getOrNull() ?: return false
        resolve(requestId, Outcome.Saved(entry, alreadyExisted = false))
        return true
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

    /**
     * The grant scope for one entry version: replacing the secret,
     * rebinding, or flipping use-once changes [VaultEntry.updatedAtMs]
     * (or the fields below), so an approval given for the old value
     * never waives a dialog for the new one.
     */
    internal fun grantScope(entry: VaultEntry, scope: String): String =
        scope + "|v=" + entry.updatedAtMs + "|" + entry.host + "|" +
            entry.kind.wire + "|" + entry.useOnce

    internal fun grantKey(sessionId: String, entryId: String, scope: String) =
        Triple(sessionId, entryId, scope)

    /**
     * A grant needs a conversation to belong to: with no session id
     * there is nothing to remember against, so First-use (and the
     * bound-entry shell rule) asks every time instead of sharing one
     * global grant across unrelated runs.
     */
    internal fun isGranted(sessionId: String?, entry: VaultEntry, scope: String): Boolean {
        if (sessionId.isNullOrEmpty()) return false
        return synchronized(lock) {
            grantKey(sessionId, entry.id, grantScope(entry, scope)) in grants
        }
    }

    internal fun grant(sessionId: String?, entry: VaultEntry, scope: String) {
        if (sessionId.isNullOrEmpty()) return
        synchronized(lock) { grants += grantKey(sessionId, entry.id, grantScope(entry, scope)) }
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

    /**
     * The whole ask/don't-ask decision, pure so the matrix is pinned:
     * FULL_ACCESS ([bypass]) waives only where Never-ask would not ask
     * anyway; an explicitly chosen First-use/Strict mode and the
     * bound-entry shell rule ([forceFirstUse]) win over the preset.
     */
    internal fun mustAsk(
        granted: Boolean,
        mode: VaultApprovalMode,
        bypass: Boolean,
        forceFirstUse: Boolean,
    ): Boolean {
        if (bypass && mode == VaultApprovalMode.NEVER && !forceFirstUse) return false
        return needsApproval(granted, mode) || (forceFirstUse && !granted)
    }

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
        // Shell use of a bound entry: ask once per conversation whatever
        // the mode (the binding pins fetch only). A remembered grant for
        // this entry version + scope waives it, like First-use.
        forceFirstUse: Boolean = false,
    ): String? {
        if (isSubAgent) {
            return "Error: using vault entry \"${entry.name}\" is refused: $SUB_AGENT_BLOCKED"
        }
        val granted = isGranted(sessionId, entry, scope)
        // [T-full-access-preset] FULL_ACCESS waives the use dialog only
        // where the vault mode itself would not ask (Never-ask, unbound
        // or fetch use). An explicitly chosen First-use/Strict mode —
        // and the bound-entry shell rule — wins over the preset: the
        // user set that protection on purpose, in a different screen.
        if (!mustAsk(granted, mode, bypass, forceFirstUse)) return null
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
                when {
                    mode == VaultApprovalMode.STRICT ->
                        " Strict vault mode is on, so approval is asked for every use."
                    forceFirstUse ->
                        " This entry is bound to \"${entry.host}\" for web_fetch; " +
                            "that binding does not limit a shell command, which can " +
                            "send the value anywhere. Approval is asked once per " +
                            "conversation for shell use."
                    else -> ""
                },
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change)) {
            is ConfirmOutcome.Approved -> {
                if (outcome.items.any { it.isApproved }) {
                    // A strict approval covers this one use only; recording
                    // a grant would let a later first-use use skip the
                    // dialog on the strength of an approval given under
                    // strict rules. First-use and the bound-entry shell
                    // rule remember this conversation + entry version.
                    if (mode == VaultApprovalMode.FIRST_USE || forceFirstUse) {
                        grant(sessionId, entry, scope)
                    }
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
     * One resolved use, ready to dispatch. The caller MUST settle it:
     * [markDispatched] once the secret actually went out (the shell
     * command started, the fetch request was written), or
     * [releaseUndispatched] when it never did (refused later, stopped
     * before start, connect failed). A use-once entry is deleted only
     * on dispatch; an undispatched claim is released so the credential
     * is not lost to a failure that never sent it.
     */
    class ResolvedUse(
        val entry: VaultEntry,
        val secret: VaultSecret,
        val claimToken: Long,
        val scopeKind: String,
        val auditTarget: String,
        val approvalMode: VaultApprovalMode,
    )

    /** The secret went out: audit it as dispatched, consume use-once. */
    fun markDispatched(store: SecureVaultStore, use: ResolvedUse) {
        store.recordAudit(
            event = "use", entry = use.entry, scope = use.scopeKind,
            result = "dispatched", approvalMode = use.approvalMode,
            target = use.auditTarget,
        )
        if (use.entry.useOnce) store.delete(use.entry.id)
    }

    /** The secret never went out: release the claim, audit the failure. */
    fun releaseUndispatched(store: SecureVaultStore, use: ResolvedUse) {
        store.releaseUseOnceClaim(use.entry, use.claimToken)
        store.recordAudit(
            event = "use", entry = use.entry, scope = use.scopeKind,
            result = "failed", approvalMode = use.approvalMode,
            target = use.auditTarget,
        )
    }

    /**
     * Resolve an entry for use: sub-agent block, origin binding (an
     * unbound entry is refused for fetch), approval, use-once claim,
     * secret open, session scrub registration, last-used stamp, audit
     * "allowed". Returns the [ResolvedUse] to settle after dispatch, or
     * the error text the model should read.
     *
     * Policy is re-validated after any approval dialog: if the entry's
     * binding/kind/use-once, the approval mode, or Allow-in-shell
     * changed while the dialog waited, the checks run again against the
     * fresh state instead of spending the old decision on a new secret.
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
    ): Pair<ResolvedUse?, String?> {
        var current = entry
        // Bounded re-validation loop: each pass either settles, refuses,
        // or notices the world changed under the dialog and re-checks.
        repeat(3) {
            // Mode and shell policy read fresh at every pass: changing
            // them in Settings applies to the very next use, grants
            // notwithstanding.
            val mode = store.approvalMode
            fun denied(error: String): Pair<ResolvedUse?, String?> {
                store.recordAudit(
                    event = "use_denied", entry = current, scope = scopeKind,
                    result = "denied", approvalMode = mode, target = auditTarget,
                )
                return null to error
            }
            if (isSubAgent) {
                return denied(
                    "Error: using vault entry \"${current.name}\" is refused: $SUB_AGENT_BLOCKED",
                )
            }
            if (scopeKind == "shell" && !store.shellAllowed) {
                return denied(
                    "Error: vault use in shell commands is turned off in " +
                        "Settings > Secure vault, so \"${current.name}\" was not injected.",
                )
            }
            if (target != null && current.host.isBlank()) {
                return denied(
                    "Error: vault entry \"${current.name}\" has no bound origin, so it " +
                        "cannot be sent by web_fetch — there is no origin it is known " +
                        "to belong to. Ask the user to bind it to its origin " +
                        "(e.g. \"https://api.example.com\") in Settings > Secure vault, " +
                        "or ask for a bound credential with vault_request. " +
                        "Do not work around this through a shell command.",
                )
            }
            if (target != null && !SecureVaultStore.originAllowed(current.host, target)) {
                return denied(
                    "Error: vault entry \"${current.name}\" is bound to " +
                        "\"${current.host}\" and cannot be sent to \"$target\". " +
                        "Ask the user for a credential for that origin with vault_request.",
                )
            }
            val forceFirstUse = scopeKind == "shell" && current.host.isNotBlank()
            approveUse(
                sessionId, current, scope, detail, isSubAgent,
                mode = mode, bypass = bypass, forceFirstUse = forceFirstUse,
            )?.let { return denied(it) }
            // Re-validate against fresh state before claiming/opening:
            // the dialog may have waited while the user edited the entry
            // or tightened policy in Settings.
            val fresh = store.entry(current.id)
                ?: return denied(
                    "Error: vault entry \"${current.name}\" no longer exists. " +
                        "It was NOT used. Ask the user for a new credential if one " +
                        "is still needed.",
                )
            val policyChanged = store.approvalMode != mode ||
                (scopeKind == "shell" && !store.shellAllowed)
            val entryChanged = fresh.host != current.host ||
                fresh.kind != current.kind || fresh.useOnce != current.useOnce ||
                fresh.updatedAtMs != current.updatedAtMs
            if (policyChanged || entryChanged) {
                current = fresh
                return@repeat
            }
            // Claim before opening: a parallel second use of a use-once
            // entry is refused here instead of both dispatching it.
            val claim = store.claimUseOnce(fresh)
            if (claim < 0L) {
                return denied(
                    "Error: vault entry \"${fresh.name}\" is use-once and is already " +
                        "being used by a parallel call, or no longer exists. It was NOT " +
                        "used again. Ask the user for a new credential if one is still needed.",
                )
            }
            val secret = store.secret(fresh)
            if (secret == null) {
                store.releaseUseOnceClaim(fresh, claim)
                return denied(
                    "Error: vault entry \"${fresh.name}\" exists but its value " +
                        "cannot be opened on this device (the keystore key is gone, e.g. after a " +
                        "device transfer). Ask the user to enter it again with vault_request " +
                        "under a new name, or replace it in Settings > Secure vault.",
                )
            }
            VaultSessionSecrets.register(secret)
            store.markUsed(fresh)
            store.recordAudit(
                event = "use", entry = fresh, scope = scopeKind,
                result = "allowed", approvalMode = mode, target = auditTarget,
            )
            return ResolvedUse(fresh, secret, claim, scopeKind, auditTarget, mode) to null
        }
        return null to "Error: vault entry \"${current.name}\" kept changing while " +
            "approval was pending, so it was NOT used. Try again."
    }

    /** Delete a use-once entry after its use. No-op for ordinary entries. */
    fun consumeIfUseOnce(store: SecureVaultStore, entry: VaultEntry) {
        if (entry.useOnce) store.delete(entry.id)
    }
}
