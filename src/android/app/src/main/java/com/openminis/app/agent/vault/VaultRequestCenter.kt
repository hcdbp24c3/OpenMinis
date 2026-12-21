package com.openminis.app.agent.vault

import android.content.Context
import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.ConfirmOutcome
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem
import com.openminis.app.data.vault.SecureVaultStore
import com.openminis.app.data.vault.VaultEntry
import com.openminis.app.data.vault.VaultKind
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
 * Use: the first use of an entry in a conversation (per host, for fetch)
 * asks through [ConfigConfirmationGate], the same one-dialog approval the
 * shell uses, naming the entry — never the value. Later uses in that
 * conversation proceed; a new conversation asks again. Strict mode
 * (Settings › Secure vault) removes the remembered grant: every use asks,
 * and a strict approval is one-shot — it records no grant for later.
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
     * The whole strict-mode rule in one place: a remembered grant only
     * waives the dialog when strict mode is off. Turning strict on therefore
     * re-asks even where this conversation was already approved.
     */
    internal fun needsApproval(granted: Boolean, strict: Boolean): Boolean =
        strict || !granted

    /**
     * May [entry] be used for [scope] ("shell env NAME", "fetch api.host")
     * in this conversation? Asks once per conversation+entry+scope through
     * the shared confirmation gate — or on every use when [strict] — the
     * dialog names the entry and where it goes, never the value. Returns
     * null when allowed, else the tool-result text explaining the refusal.
     */
    suspend fun approveUse(
        sessionId: String?,
        entry: VaultEntry,
        scope: String,
        detail: String,
        isSubAgent: Boolean,
        strict: Boolean = false,
        bypass: Boolean = false,
    ): String? {
        // [T-full-access-preset] An explicitly selected FULL_ACCESS preset
        // waives the use dialog for entries that are ALREADY stored. It does
        // not create secrets or bypass the host binding below — those checks
        // are rules, not prompts.
        if (bypass) return null
        if (!needsApproval(isGranted(sessionId, entry.id, scope), strict)) return null
        if (isSubAgent) {
            return "Error: using vault entry \"${entry.name}\" needs the user's approval, " +
                "and a sub agent cannot ask. Report this to the parent agent, which can " +
                "run it with the user's approval. Do not work around it."
        }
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
                if (strict) {
                    " Strict vault mode is on, so approval is asked for every use."
                } else {
                    ""
                },
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change)) {
            is ConfirmOutcome.Approved -> {
                if (outcome.items.any { it.isApproved }) {
                    // A strict approval covers this one use only; recording a
                    // grant would let a later non-strict use skip the dialog
                    // on the strength of an approval given under strict rules.
                    if (!strict) grant(sessionId, entry.id, scope)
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
     * Resolve an entry for use: approval, host binding, secret open, session
     * scrub registration, last-used stamp. Returns the secret, or the error
     * text the model should read. The caller deletes a use-once entry after
     * the use actually happens ([consumeIfUseOnce]).
     */
    suspend fun resolveForUse(
        store: SecureVaultStore,
        sessionId: String?,
        entry: VaultEntry,
        scope: String,
        detail: String,
        targetHost: String?,
        isSubAgent: Boolean,
        bypass: Boolean = false,
    ): Pair<VaultSecret?, String?> {
        if (targetHost != null && !SecureVaultStore.hostAllowed(entry.host, targetHost)) {
            return null to "Error: vault entry \"${entry.name}\" is bound to host " +
                "\"${entry.host}\" and cannot be sent to \"$targetHost\". " +
                "Ask the user for a credential for that host with vault_request."
        }
        // Strict read fresh from the store at each use: toggling it in
        // Settings applies to the very next use, grants notwithstanding.
        approveUse(sessionId, entry, scope, detail, isSubAgent, strict = store.strictMode, bypass = bypass)
            ?.let { return null to it }
        val secret = store.secret(entry)
            ?: return null to "Error: vault entry \"${entry.name}\" exists but its value " +
                "cannot be opened on this device (the keystore key is gone, e.g. after a " +
                "device transfer). Ask the user to enter it again with vault_request " +
                "under a new name, or replace it in Settings > Secure vault."
        VaultSessionSecrets.register(secret)
        store.markUsed(entry)
        return secret to null
    }

    /** Delete a use-once entry after its use. No-op for ordinary entries. */
    fun consumeIfUseOnce(store: SecureVaultStore, entry: VaultEntry) {
        if (entry.useOnce) store.delete(entry.id)
    }
}
