package com.openminis.app.agent

import android.content.Context
import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.ConfirmOutcome
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem

/**
 * [T-coding-m2-approval] Stops the agent's shell before a command that could
 * cost the user work, and asks.
 *
 * One policy, no presets and no off switch ([ShellPolicy]): read-only
 * commands run without asking; writes, dangerous commands, network
 * commands and vault-env commands ask first.
 *
 * The question is put through [ConfigConfirmationGate] on purpose. That gate
 * already is what an approval on a phone needs — one dialog at a time, mounted
 * at the app root, a 120 s timeout, and a notification when the app is in the
 * background — so the command rides it as a one-row change instead of growing a
 * second queue, dialog and notifier beside it.
 *
 * [T-coding-m13-grants] A command that is not dangerous, network or
 * vault-env can be remembered: the dialog carries a second row, off by default,
 * "Always allow `<prefix>` in this project". Switching it on before approving
 * stores a [ShellGrants] grant, and later commands it covers run without
 * asking. Dangerous commands never get that row and are never covered.
 *
 * Only the agent's `shell_execute` comes through here. The in-app terminal is
 * the user typing, and is never gated.
 */
object ShellApproval {
    /** Longest command shown in full in the dialog and the notification. */
    const val CAPTION_MAX_CHARS = 1_500

    /**
     * Preference keys left by the removed permission presets and approval
     * switches. Deleted on load so an old value (e.g. a preset that let
     * ordinary writes run, or a switch turned off) can never widen the
     * single policy. Only these keys are removed: the "shell_approval"
     * file is shared with [ShadowGit], whose key must survive.
     */
    internal val STALE_PREFS: List<Pair<String, List<String>>> = listOf(
        "permission_rules" to listOf("preset", "prompt_network", "categories_by_project"),
        "shell_approval" to listOf(
            "shell.approval.risky.enabled",
            "shell.approval.changes.enabled",
        ),
    )

    private val stalePrefsCleaned = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Idempotent; safe with any old values, and never throws. */
    fun cleanupStalePrefs(context: Context) {
        if (!stalePrefsCleaned.compareAndSet(false, true)) return
        try {
            for ((file, keys) in STALE_PREFS) {
                val prefs = context.applicationContext
                    .getSharedPreferences(file, Context.MODE_PRIVATE)
                if (keys.any { prefs.contains(it) }) {
                    val editor = prefs.edit()
                    keys.forEach { editor.remove(it) }
                    editor.apply()
                }
            }
        } catch (_: Exception) {
            // Cleanup is best-effort; the keys are never read again either way.
        }
    }

    // ------------------------------------------------------------------ pure

    fun caption(command: String): String {
        val trimmed = command.trim()
        return if (trimmed.length <= CAPTION_MAX_CHARS) {
            trimmed
        } else {
            trimmed.take(CAPTION_MAX_CHARS) + "\n… (${trimmed.length - CAPTION_MAX_CHARS} more characters)"
        }
    }

    /** [T-coding-m13-grants] Row ids, so the answer is read by row and not by position. */
    const val COMMAND_ITEM_ID = "shell-approval-command"
    const val REMEMBER_ITEM_ID = "shell-approval-remember"
    // Remember for this conversation only (in memory).
    const val REMEMBER_SESSION_ITEM_ID = "shell-approval-remember-session"

    /**
     * [T-coding-m13-grants] The optional second row of the dialog. It starts
     * switched OFF: remembering is something the user opts into each time.
     */
    fun rememberItem(prefix: String, dir: String): PendingConfigChangeItem =
        PendingConfigChangeItem(
            id = REMEMBER_ITEM_ID,
            displayName = "Always allow \"$prefix\"",
            path = "in $dir, without asking again",
            oldDisplay = "",
            newDisplay = "Switch on to remember. Remove it later in Settings > Agent Tools.",
            verb = "allow",
            risk = ConfigRisk.NORMAL,
            isApproved = false,
        )

    /** True when the user approved running the command itself (not merely the remember row). */
    fun commandApproved(items: List<PendingConfigChangeItem>): Boolean {
        val row = items.firstOrNull { it.id == COMMAND_ITEM_ID }
            ?: items.firstOrNull { it.id != REMEMBER_ITEM_ID && it.id != REMEMBER_SESSION_ITEM_ID }
        return row != null && row.isApproved
    }

    /** True when the command was approved AND the remember row was switched on. */
    fun rememberApproved(items: List<PendingConfigChangeItem>): Boolean =
        commandApproved(items) && items.any { it.id == REMEMBER_ITEM_ID && it.isApproved }

    /** The optional session-remember row, off by default. */
    fun rememberSessionItem(prefix: String, place: String = ""): PendingConfigChangeItem =
        PendingConfigChangeItem(
            id = REMEMBER_SESSION_ITEM_ID,
            displayName = "Allow \"$prefix\" for this chat",
            // [audit-p0a] The remember is scoped to this place (project or
            // SSH host); the row says so instead of implying the whole chat.
            path = if (place.isEmpty()) "until the app restarts" else "in $place, until the app restarts",
            oldDisplay = "",
            newDisplay = "Switch on to stop being asked in this conversation. " +
                "Remove it later in Settings > Agent Tools.",
            verb = "allow",
            risk = ConfigRisk.NORMAL,
            isApproved = false,
        )

    /** True when the command was approved AND the session row was switched on. */
    fun rememberSessionApproved(items: List<PendingConfigChangeItem>): Boolean =
        commandApproved(items) && items.any { it.id == REMEMBER_SESSION_ITEM_ID && it.isApproved }

    fun pendingChange(
        command: String,
        verdict: CommandRisk.Verdict,
        dir: String,
        rememberPrefix: String? = null,
        // Offered when there is a conversation to remember for.
        sessionRememberPrefix: String? = null,
        hasVaultEnv: Boolean = false,
        // [audit-p0a] Network commands ask every time: no remember rows.
        isNetwork: Boolean = false,
    ): PendingConfigChange =
        PendingConfigChange(
            items = listOf(
                PendingConfigChangeItem(
                    id = COMMAND_ITEM_ID,
                    displayName = "Shell command",
                    path = "in $dir",
                    oldDisplay = "",
                    newDisplay = when {
                        hasVaultEnv -> "uses a vault secret in its environment"
                        else -> verdict.reason ?: "changes files or state"
                    },
                    verb = "run",
                    risk = if (verdict.level == CommandRisk.Level.DANGEROUS) {
                        ConfigRisk.DESTRUCTIVE
                    } else {
                        ConfigRisk.SENSITIVE
                    },
                ),
            ) + (
                // Never for a dangerous, vault-env or network command,
                // whatever the caller passed: all three ask every time.
                if (verdict.level == CommandRisk.Level.NORMAL && !hasVaultEnv && !isNetwork) {
                    listOfNotNull(
                        rememberPrefix?.let { rememberItem(it, dir) },
                        sessionRememberPrefix?.let { rememberSessionItem(it, dir) },
                    )
                } else {
                    emptyList()
                }
                ),
            caption = caption(command),
        )

    fun subAgentRefusal(verdict: CommandRisk.Verdict): String =
        "Error: this command was NOT run. It needs the user's approval" +
            (verdict.reason?.let { " ($it)" } ?: "") +
            ", and a sub agent cannot ask the user. Do not retry it or work around it: " +
            "report it to the parent agent, which can run it with the user's approval."

    const val DECLINED_MESSAGE =
        "Error: the user declined this command. It was NOT run. Do not retry it and do not " +
            "reach the same result another way; tell the user what you wanted to do and ask how to proceed."

    val TIMED_OUT_MESSAGE: String
        get() = "Error: this command needs the user's approval and they did not answer within " +
            "${ConfigConfirmationGate.TIMEOUT_MS / 1000} seconds. It was NOT run. Do not retry it in a loop; " +
            "tell the user what is waiting on them."

    // ------------------------------------------------------------------ gate

    /**
     * Returns null when the command may run, or the tool-result text explaining
     * why it did not. Suspends on the user's answer when one is needed.
     */
    suspend fun check(
        context: Context,
        command: String,
        dir: String,
        isSubAgent: Boolean,
        grantDir: String? = null,
        // Conversation for session remembers; null = none.
        sessionId: String? = null,
        // The command carries vault_env bindings: it
        // always prompts, and no grant/session remember covers it.
        hasVaultEnv: Boolean = false,
    ): String? {
        cleanupStalePrefs(context)
        val verdict = CommandRisk.classify(command)
        // [audit-p0a] Judged once, before any covered exit: a network
        // command is never covered by a grant or a session
        // remember, and is never offered a remember row.
        val isNetwork = ShellPolicy.isNetworkCommand(command)
        // A prefix the user chose to stop being asked about, for this
        // project only, or a session remember. Dangerous, network and
        // vault-env commands never take these exits (enforced in
        // ShellGrants / ShellPolicy, and again by hasVaultEnv here).
        val canGrant = grantDir != null && verdict.level == CommandRisk.Level.NORMAL && !hasVaultEnv && !isNetwork
        val grants = if (canGrant) ShellGrants.list(context, grantDir!!) else emptyList()
        // [audit-p0a] Session remembers are scoped to this place: the
        // project directory, or the SSH grant key when on a host. The same
        // chat in another project (or on a host) asks again.
        val sessionScope = grantDir ?: dir
        val sessionGrants = if (sessionId != null && !hasVaultEnv && !isNetwork) {
            ShellPolicy.sessionGrantsFor(sessionId, sessionScope)
        } else {
            emptyList()
        }
        val covered = !hasVaultEnv && !isNetwork && verdict.level == CommandRisk.Level.NORMAL && (
            (canGrant && ShellGrants.isCovered(command, grants)) ||
                ShellGrants.isCovered(command, sessionGrants)
            )
        val prompt = ShellPolicy.needsPrompt(
            level = verdict.level,
            isNetwork = isNetwork,
            hasVaultEnv = hasVaultEnv,
            covered = covered,
        )
        if (!prompt) return null
        if (isSubAgent) return subAgentRefusal(verdict)
        val rememberPrefix = if (canGrant) ShellGrants.suggest(command, grants) else null
        val sessionPrefix = if (sessionId != null && !hasVaultEnv && !isNetwork &&
            verdict.level == CommandRisk.Level.NORMAL
        ) {
            ShellGrants.suggest(command, sessionGrants)
        } else {
            null
        }
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(
            pendingChange(command, verdict, dir, rememberPrefix, sessionPrefix, hasVaultEnv, isNetwork),
        )) {
            is ConfirmOutcome.Approved -> if (commandApproved(outcome.items)) {
                if (rememberPrefix != null && rememberApproved(outcome.items)) {
                    ShellGrants.add(context, grantDir!!, rememberPrefix)
                }
                if (sessionPrefix != null && sessionId != null && rememberSessionApproved(outcome.items)) {
                    ShellPolicy.addSessionGrant(sessionId, sessionScope, sessionPrefix)
                }
                null
            } else {
                DECLINED_MESSAGE
            }
            ConfirmOutcome.Rejected -> DECLINED_MESSAGE
            ConfirmOutcome.TimedOut -> TIMED_OUT_MESSAGE
        }
    }
}
