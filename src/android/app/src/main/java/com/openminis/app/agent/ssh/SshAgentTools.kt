package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.agent.CommandRisk
import com.openminis.app.agent.PermissionRules
import com.openminis.app.agent.SecretRedactor
import com.openminis.app.agent.ShellApproval
import com.openminis.app.config.ConfigRisk
import com.openminis.app.config.confirm.ConfigConfirmationGate
import com.openminis.app.config.confirm.ConfirmOutcome
import com.openminis.app.config.confirm.PendingConfigChange
import com.openminis.app.config.confirm.PendingConfigChangeItem
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.AgentToolSwitch
import com.openminis.app.tools.ToolExecutionResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Agent-facing SSH tools, ported from dsh-ssh 0.6.5: `ssh_hosts`, `ssh_exec`
 * and the detached-job family `ssh_job_start/status/logs/list/kill/clear`,
 * hardened after the 49171 audit (S-C1, S-C2, S-T3, S-T4, S-T6).
 *
 * Rules, same as the rest of the SSH layer:
 *  - the model sees host names (address material redacted), ids and
 *    aliases, never an address, a port or a credential (the resolver
 *    still accepts an address the user typed);
 *  - a host whose key is not pinned yet is REFUSED with instructions to
 *    Test it in Settings — these tools never prompt for trust and never
 *    accept a first key silently; a changed key fails closed in ssh
 *    itself (StrictHostKeyChecking=yes against the pins). A host behind a
 *    jump chain connects through every hop (generated config, per-hop
 *    auth/trust); any unpinned hop refuses the whole call, naming that hop;
 *  - sub agents get none of these tools (not offered, and refused here);
 *  - the first `ssh_exec`/`ssh_job_start` from a conversation to a host
 *    that is not that conversation's environment asks the user once for
 *    that host in that chat (read-only commands included: `cat`/`env` on
 *    a server the user did not attach to this chat is exactly what a
 *    prompt injection would reach for). A host the user attached to the
 *    conversation needs no such prompt. Dangerous/network commands still
 *    pass the ordinary shell approval on top;
 *  - `ssh_job_kill` and `ssh_job_clear` always ask (except FULL_ACCESS),
 *    with the job and command shown head-and-tail;
 *  - jobs belong to the conversation that started them: listing defaults
 *    to this conversation (`all=true` shows the rest), commands in
 *    listings are redacted, and a record is written before launch so an
 *    orphaned start is still reachable by id;
 *  - after any approval the host is re-checked against the store before
 *    connecting, so a delete/edit/forget/switch-off during the dialog
 *    cannot be connected through from a stale snapshot.
 * Plan mode is enforced by PlanMode.refusalFor before dispatch (read-only
 * exec and job inspection stay available; start/kill/clear do not).
 */
object SshAgentTools {

    const val HOSTS = "ssh_hosts"
    const val EXEC = "ssh_exec"
    const val JOB_START = "ssh_job_start"
    const val JOB_STATUS = "ssh_job_status"
    const val JOB_LOGS = "ssh_job_logs"
    const val JOB_LIST = "ssh_job_list"
    const val JOB_KILL = "ssh_job_kill"
    const val JOB_CLEAR = "ssh_job_clear"

    val NAMES: List<String> = listOf(HOSTS, EXEC, JOB_START, JOB_STATUS, JOB_LOGS, JOB_LIST, JOB_KILL, JOB_CLEAR)

    const val DEFAULT_TIMEOUT_S = 120
    const val MAX_TIMEOUT_S = 3600
    const val MAX_OUTPUT_CHARS = 65_536

    private const val TITLE = "A concise 3-8 word summary of what this tool call does, shown to the user. Use the same language as the user."
    private const val HOST_ARG =
        "Which saved SSH host: its exact name (preferred), id, shortened name, or a unique prefix/substring, as listed by ssh_hosts."
    private const val CWD_ARG =
        "Absolute directory ON THE HOST to run in (or ~/… ). Omit for the host's default directory, else its home directory."
    private const val JOB_ID_ARG = "The job id returned by ssh_job_start, e.g. job-a1b2c3d4e5f6."

    fun definitions(): List<AgentToolDefinition> = listOf(
        AgentToolDefinition(
            name = HOSTS,
            description = "List the SSH hosts the user configured (name, id, aliases, user, login kind, default directory, " +
                "jump host chain when it connects through one, whether every hop's host key is trusted, last test). " +
                "Never includes addresses or credentials. " +
                "Call this before ssh_exec or ssh_job_start when you do not know the host names. " +
                "A host that is not trusted yet cannot be used: tell the user to Test it in Settings > SSH " +
                "and confirm the fingerprint of each hop in order; never try to bypass host-key checking.",
            parameters = mapOf("tool_title" to AgentToolParam("string", TITLE)),
            required = listOf("tool_title"),
            propertyOrdering = listOf("tool_title"),
        ),
        AgentToolDefinition(
            name = EXEC,
            description = "Run a SHORT command on a saved SSH host and wait for its output (default timeout " +
                "$DEFAULT_TIMEOUT_S s). Use it to inspect or build on the user's server without switching this " +
                "conversation's environment. For anything likely to run over a minute — builds, downloads, training, " +
                "long test suites — use ssh_job_start instead so it runs detached on the host and survives disconnects. " +
                "Each call is a fresh non-interactive session; nothing can be typed into it. " +
                "The first command to a host from this conversation may ask the user for approval.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "host" to AgentToolParam("string", HOST_ARG),
                "command" to AgentToolParam("string", "The shell command to run on the host. POSIX sh/bash; multi-line is fine."),
                "cwd" to AgentToolParam("string", CWD_ARG),
                "timeout" to AgentToolParam("integer", "Timeout in seconds (default $DEFAULT_TIMEOUT_S, maximum $MAX_TIMEOUT_S). On timeout the remote command is hung up."),
            ),
            required = listOf("tool_title", "host", "command"),
            propertyOrdering = listOf("tool_title", "host", "command", "cwd", "timeout"),
        ),
        AgentToolDefinition(
            name = JOB_START,
            description = "Start a long-running command DETACHED on a saved SSH host and return a job id at once. " +
                "The job keeps running on the host through disconnects and app restarts; poll it with ssh_job_status, " +
                "read its output with ssh_job_logs, stop it with ssh_job_kill. Prefer this over ssh_exec for builds, " +
                "downloads, training and long test suites. Do not add `&` or `nohup` yourself. " +
                "The command runs under bash when the host has it, else sh.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "host" to AgentToolParam("string", HOST_ARG),
                "command" to AgentToolParam("string", "The shell command to run detached on the host. POSIX sh/bash; multi-line is fine."),
                "cwd" to AgentToolParam("string", CWD_ARG),
                "label" to AgentToolParam("string", "Short label for the job list, e.g. 'release build'."),
            ),
            required = listOf("tool_title", "host", "command"),
            propertyOrdering = listOf("tool_title", "host", "command", "cwd", "label"),
        ),
        AgentToolDefinition(
            name = JOB_STATUS,
            description = "Check a detached SSH job: running, finished (with exit code), killed, dead or missing. " +
                "Probes the host live. Poll this instead of waiting inline; do not poll in a tight loop.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "job_id" to AgentToolParam("string", JOB_ID_ARG),
            ),
            required = listOf("tool_title", "job_id"),
            propertyOrdering = listOf("tool_title", "job_id"),
        ),
        AgentToolDefinition(
            name = JOB_LOGS,
            description = "Read the tail of a detached SSH job's log on the host.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "job_id" to AgentToolParam("string", JOB_ID_ARG),
                "lines" to AgentToolParam("integer", "How many trailing log lines (default 100, maximum 2000)."),
            ),
            required = listOf("tool_title", "job_id"),
            propertyOrdering = listOf("tool_title", "job_id", "lines"),
        ),
        AgentToolDefinition(
            name = JOB_LIST,
            description = "List the detached SSH jobs started from THIS conversation, newest first, with their last " +
                "known state. Pass all=true to also see jobs from other conversations. " +
                "Use ssh_job_status for a live check of one job.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "host" to AgentToolParam("string", "Optional: only jobs on this host (name or id from ssh_hosts)."),
                "all" to AgentToolParam("boolean", "Also list jobs started from other conversations (default false)."),
            ),
            required = listOf("tool_title"),
            propertyOrdering = listOf("tool_title", "host", "all"),
        ),
        AgentToolDefinition(
            name = JOB_KILL,
            description = "Stop a detached SSH job and its whole process group on the host. The exact job id is " +
                "required (no prefix), and the user is asked to approve.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "job_id" to AgentToolParam("string", JOB_ID_ARG + " Exact id required."),
                "signal" to AgentToolParam("string", "\"TERM\" (default), \"KILL\" or \"INT\".", enumValues = listOf("TERM", "KILL", "INT")),
            ),
            required = listOf("tool_title", "job_id"),
            propertyOrdering = listOf("tool_title", "job_id", "signal"),
        ),
        AgentToolDefinition(
            name = JOB_CLEAR,
            description = "Forget detached SSH job records that are finished, killed, dead or missing, removing " +
                "their job directories on the host. A record is only forgotten once its directory is removed, " +
                "unless force=true (which also forgets records whose directory could not be removed, e.g. the " +
                "host was deleted). Jobs still believed running are kept; check them with ssh_job_status first. " +
                "The user is asked to approve.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "force" to AgentToolParam("boolean", "Forget records even when their remote directory could not be removed (default false)."),
            ),
            required = listOf("tool_title"),
            propertyOrdering = listOf("tool_title", "force"),
        ),
    )

    // ------------------------------------------------------------------ pure

    /**
     * The working directory for one call: the argument when given (absolute
     * or `~/…`, single line, no `..`), else the profile default, else
     * empty (remote home). Returns (dir, error).
     */
    fun resolveCwd(arg: String?, profile: SshHostProfile): Pair<String, String?> {
        val wanted = arg?.trim().orEmpty()
        if (wanted.isEmpty()) return profile.defaultDir to null
        if (wanted.any { SshProfileRules.isSpoofingChar(it) }) {
            return "" to "Error: 'cwd' must be a single-line path on the host."
        }
        if (wanted.length > SshProfileRules.DIR_MAX) return "" to "Error: 'cwd' is too long."
        if (wanted.split('/').any { it == ".." }) return "" to "Error: 'cwd' must not contain '..' segments."
        if (wanted == "~" || wanted.startsWith("~/") || wanted.startsWith("/")) {
            return SshProfileRules.normalizeDir(wanted) to null
        }
        return "" to "Error: 'cwd' must be an absolute path on the host (starting with / or ~/), not \"$wanted\"."
    }

    /** Why a timeout argument is unusable, or null (S-N8: no silent default). */
    fun timeoutError(seconds: Int): String? =
        if (seconds <= 0) {
            "Error: 'timeout' must be a positive number of seconds (default $DEFAULT_TIMEOUT_S, maximum $MAX_TIMEOUT_S)."
        } else {
            null
        }

    fun clampTimeout(seconds: Int): Int = seconds.coerceIn(1, MAX_TIMEOUT_S)

    /** Middle-truncate [text] to [cap] chars, marked (dsh-ssh's capOutput). */
    fun capOutput(text: String, cap: Int = MAX_OUTPUT_CHARS): String {
        if (text.length <= cap) return text
        val head = cap * 2 / 5
        val tail = cap - head
        return text.take(head) +
            "\n…[truncated ${text.length - cap} of ${text.length} chars]…\n" +
            text.takeLast(tail)
    }

    /** The refusal a sub agent gets for every SSH tool (S-C1). */
    fun subAgentRefusal(name: String): String =
        "Error: $name was NOT run. SSH tools are not available to sub agents: report what you need " +
            "from the host to the parent agent, which can run it with the user's approval."

    /** Whether [job] shows in a list for [sessionId] (S-C2). */
    fun jobVisibleInList(job: SshJobs.Job, sessionId: String, all: Boolean): Boolean =
        all || (job.sessionId.isNotEmpty() && job.sessionId == sessionId)

    /**
     * The ssh_hosts listing. Redacted name/id/aliases only — never an
     * address or port (S-T2). [fingerprints] carries every pinned key.
     */
    fun renderHosts(
        hosts: List<SshHostProfile>,
        trustedIds: Set<String>,
        fingerprints: Map<String, String>,
        jumpNames: Map<String, String>,
        lastTests: Map<String, SshHostStore.LastTest>,
    ): String {
        if (hosts.isEmpty()) {
            return "No SSH hosts are configured. The user can add one in Settings > SSH."
        }
        return buildString {
            append("SSH hosts (").append(hosts.size).append("):")
            for (p in hosts) {
                append("\n- \"").append(SshHostResolver.displayName(p)).append("\" (id ").append(p.id).append(")")
                append("\n    aliases: ").append(SshHostResolver.aliases(p).joinToString(", ") { "\"$it\"" })
                append("\n    user ").append(p.user)
                append(", login ").append(when (p.auth) {
                    SshHostProfile.AUTH_KEY -> "SSH key"
                    SshHostProfile.AUTH_PASTED_KEY -> "pasted private key"
                    else -> "password"
                })
                if (p.defaultDir.isNotEmpty()) {
                    append(", default directory ").append(SshJobs.redactForDescribe(p.defaultDir))
                }
                jumpNames[p.id]?.let { append(", via jump host ").append(it) }
                if (p.id in trustedIds) {
                    append("\n    host key trusted")
                    fingerprints[p.id]?.let { append(" (").append(it).append(')') }
                } else {
                    append("\n    host key NOT trusted yet — cannot be used until the user Tests it in Settings and confirms the fingerprint")
                }
                lastTests[p.id]?.let { t ->
                    append("\n    last test: ").append(if (t.ok) "ok in ${t.millis} ms" else "failed")
                    if (t.system.isNotEmpty()) {
                        append(" · ").append(SshProfileRules.cleanDisplayText(t.system))
                    }
                }
            }
        }
    }

    /**
     * Why a tool call on [profile] may not run for trust reasons, or null.
     * [hop] is the untrusted hop (the profile itself when direct).
     */
    fun untrustedText(profile: SshHostProfile, hop: SshHostProfile = profile): String {
        val label = SshHostResolver.displayName(hop)
        val via = if (hop.id == profile.id) "" else
            " It is a jump hop on the way to \"${SshHostResolver.displayName(profile)}\"; " +
                "Test connection on \"${SshHostResolver.displayName(profile)}\" walks the chain hop by hop."
        return "Error: this call was NOT run. The host key of \"$label\" is not trusted yet, and these tools " +
            "never accept a first key silently. Tell the user to open Settings > SSH, tap " +
            "Test connection for \"$label\" and confirm the fingerprint." + via + " Do not retry until they have."
    }

    // --------------------------------------------------------------- execute

    suspend fun execute(
        context: Context,
        activeSessionId: String,
        fsSessionId: String,
        name: String,
        argsJson: String,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return ToolExecutionResult("Error: the arguments are not valid JSON.", false, toolTitle = name)
        }
        val title = args.optString("tool_title", name).ifEmpty { name }
        fun fail(text: String) = ToolExecutionResult(text, false, toolTitle = title)
        fun ok(text: String) = ToolExecutionResult(text, true, toolTitle = title)
        if (isSubAgent) return fail(subAgentRefusal(name))
        if (!AgentToolSwitch.SSH.isEnabled(context)) {
            return fail("Error: the SSH tools are turned off in Settings > SSH. Do not try them again in this conversation.")
        }
        val session = SshRunner.Session(activeSessionId, fsSessionId)
        return try {
            when (name) {
                HOSTS -> ok(hostsText(context))
                EXEC -> exec(context, session, activeSessionId, fsSessionId, args, { ok(it) }, { fail(it) })
                JOB_START -> jobStart(context, session, activeSessionId, fsSessionId, args, { ok(it) }, { fail(it) })
                JOB_STATUS -> jobStatus(context, session, activeSessionId, args, { ok(it) }, { fail(it) })
                JOB_LOGS -> jobLogs(context, session, activeSessionId, args, { ok(it) }, { fail(it) })
                JOB_LIST -> jobList(context, activeSessionId, args, { ok(it) }, { fail(it) })
                JOB_KILL -> jobKill(context, session, args, { ok(it) }, { fail(it) })
                JOB_CLEAR -> jobClear(context, session, args, { ok(it) }, { fail(it) })
                else -> fail("Unknown tool: $name")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            fail("Error: $name failed unexpectedly. Nothing is known to have changed; check before repeating a command.")
        }
    }

    private fun hostsText(context: Context): String {
        val hosts = SshHostStore.profiles(context)
        val trusted = HashSet<String>()
        val fingerprints = HashMap<String, String>()
        val jumpNames = HashMap<String, String>()
        val lastTests = HashMap<String, SshHostStore.LastTest>()
        for (p in hosts) {
            val pinned = SshKnownHosts.pinned(context, p.host, p.port)
            if (pinned.isNotEmpty()) {
                // Every pinned key, not just the first (S-T8).
                fingerprints[p.id] = pinned.joinToString("; ") {
                    SshKnownHosts.typeLabel(it.type) + " " + SshKnownHosts.fingerprint(it)
                }
            }
            // Usable only when the whole chain is pinned and unbroken; a
            // target pinned behind an untrusted hop is still refused.
            val chain = SshHostResolver.jumpChain(hosts, p)
            if (chain is SshHostResolver.Chain.Ok &&
                chain.hops.all { SshKnownHosts.isPinned(context, it.host, it.port) }
            ) {
                trusted.add(p.id)
            }
            if (chain is SshHostResolver.Chain.Ok && chain.hops.size > 1) {
                jumpNames[p.id] = chain.hops.dropLast(1)
                    .joinToString(" then ") { "\"${SshHostResolver.displayName(it)}\"" }
            } else if (p.jumpHostId.isNotEmpty()) {
                jumpNames[p.id] = "a missing or broken jump chain (fix it in Settings)"
            }
            SshHostStore.lastTest(context, p.id)?.let { lastTests[p.id] = it }
        }
        return renderHosts(hosts, trusted, fingerprints, jumpNames, lastTests)
    }

    /** Resolve the `host` argument, or the error text naming the candidates. */
    private fun resolveArg(context: Context, args: JSONObject): Pair<SshHostProfile?, String?> {
        val ref = args.optString("host", "").trim()
        if (ref.isEmpty()) return null to "Error: 'host' is required. Call ssh_hosts for the configured names."
        val hosts = SshHostStore.profiles(context)
        return when (val r = SshHostResolver.resolve(hosts, ref)) {
            is SshHostResolver.Result.Found -> r.profile to null
            is SshHostResolver.Result.Ambiguous -> null to ("Error: " + SshHostResolver.ambiguousMessage(ref, r.matches))
            SshHostResolver.Result.Unknown -> null to ("Error: " + SshHostResolver.unknownMessage(ref, hosts))
        }
    }

    /** Null when [profile] may be connected to; otherwise the refusal text. */
    private fun trustGate(context: Context, profile: SshHostProfile): String? {
        val (hops, chainError) = SshRunner.chainOf(context, profile)
        if (hops == null) return chainError
        SshRunner.firstUnpinned(context, hops)?.let { return untrustedText(profile, it) }
        return null
    }

    /**
     * Re-check [profile] against the store right before connecting
     * (S-T6): still exists, same endpoint/user/login/jump, switch still
     * on, pin still present. Returns the refusal text, or null.
     */
    private fun recheck(context: Context, profile: SshHostProfile): String? {
        val label = SshHostResolver.displayName(profile)
        if (!AgentToolSwitch.SSH.isEnabled(context)) {
            return "Error: this call was NOT run. The SSH tools were turned off while approval was pending."
        }
        val stored = SshHostStore.profile(context, profile.id)
        if (stored == null || stored.host != profile.host || stored.port != profile.port ||
            stored.user != profile.user || stored.auth != profile.auth ||
            stored.vaultKeyId != profile.vaultKeyId || stored.jumpHostId != profile.jumpHostId
        ) {
            return "Error: this call was NOT run. The SSH host \"$label\" was deleted or changed " +
                "while approval was pending. Call ssh_hosts and issue the call again."
        }
        return trustGate(context, stored)
    }

    private fun clean(context: Context, profile: SshHostProfile, output: String): String =
        SecretRedactor.forToolOutput(
            context,
            capOutput(
                SshCommand.scrub(
                    SshCommand.stripCarriageReturns(output),
                    SshRunner.chainOrSelf(context, profile),
                ),
            ),
        )

    /** The failure text for a run, or null when the result is the command's own. */
    private fun runFailure(context: Context, profile: SshHostProfile, r: SshRunner.Result): String? {
        SshCommand.classify(r.exitCode, r.output)?.let {
            return SshRunner.failureText(context, it, profile, r.output)
        }
        if (r.exitCode == -1 && r.output.startsWith("Error: ")) return r.output
        return null
    }

    // -------------------------------------------------------------- approval

    private fun fullAccess(context: Context): Boolean =
        PermissionRules.currentPreset(context) == PermissionRules.Preset.FULL_ACCESS

    /**
     * One approval dialog through the shared gate. Null = approved (or
     * FULL_ACCESS); otherwise the refusal text. The caption shows the
     * command head-and-tail (ShellApproval.caption, S-T9).
     */
    private suspend fun approveAction(
        context: Context,
        displayName: String,
        place: String,
        detail: String,
        caption: String,
        destructive: Boolean = false,
    ): String? {
        if (fullAccess(context)) return null
        val change = PendingConfigChange(
            items = listOf(
                PendingConfigChangeItem(
                    id = ShellApproval.COMMAND_ITEM_ID,
                    displayName = displayName,
                    path = place,
                    oldDisplay = "",
                    newDisplay = detail,
                    verb = "run",
                    risk = if (destructive) ConfigRisk.DESTRUCTIVE else ConfigRisk.SENSITIVE,
                ),
            ),
            caption = ShellApproval.caption(caption),
            kind = com.openminis.app.config.confirm.ApprovalKind.SSH_ACTION,
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change)) {
            is ConfirmOutcome.Approved ->
                if (ShellApproval.commandApproved(outcome.items)) null else ShellApproval.DECLINED_MESSAGE
            ConfirmOutcome.Rejected -> ShellApproval.DECLINED_MESSAGE
            ConfirmOutcome.TimedOut -> ShellApproval.TIMED_OUT_MESSAGE
        }
    }

    /** (session, host endpoint) pairs the user approved in this process. */
    private val sessionHostApprovals: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun approvalKey(sessionId: String, profile: SshHostProfile): String =
        sessionId + "\u0000" + profile.id + "|" + profile.host.lowercase() + "|" +
            profile.port + "|" + profile.user

    /**
     * First-use approval for a host this conversation is not attached to
     * (S-C1). Returns (justApproved, refusal): justApproved means the user
     * approved this very command in the first-use dialog, so the ordinary
     * shell approval is only still needed for dangerous/network commands.
     */
    private suspend fun firstUseApproval(
        context: Context,
        activeSessionId: String,
        fsSessionId: String,
        profile: SshHostProfile,
        command: String,
    ): Pair<Boolean, String?> {
        if (fullAccess(context)) return false to null
        // The user attached this conversation to the host: that choice is
        // the approval, exactly like the environment shell.
        if (SshEnvironment.selectedId(context, fsSessionId) == profile.id) return false to null
        val key = approvalKey(activeSessionId, profile)
        if (key in sessionHostApprovals) return false to null
        val label = SshHostResolver.displayName(profile)
        val refusal = approveAction(
            context = context,
            displayName = "SSH command on \"$label\"",
            place = "first SSH command to this host from this chat",
            detail = "This conversation is not attached to \"$label\". Approving allows ssh_exec and " +
                "ssh_job_start to this host for the rest of this chat; dangerous commands still ask separately.",
            caption = command,
        )
        if (refusal != null) return false to refusal
        sessionHostApprovals.add(key)
        return true to null
    }

    /** Shell approval, unless the first-use dialog just covered this command. */
    private suspend fun shellApproval(
        context: Context,
        activeSessionId: String,
        profile: SshHostProfile,
        command: String,
        cwd: String,
        justApproved: Boolean,
    ): String? {
        if (justApproved &&
            CommandRisk.classify(command).level != CommandRisk.Level.DANGEROUS &&
            !PermissionRules.isNetworkCommand(command)
        ) {
            return null
        }
        return ShellApproval.check(
            context = context,
            command = command,
            dir = SshEnvironment.approvalPlace(profile, cwd.ifEmpty { null }),
            isSubAgent = false,
            grantDir = SshEnvironment.grantKey(profile.id, cwd.ifEmpty { null }),
            sessionId = activeSessionId,
        )
    }

    private suspend fun exec(
        context: Context, session: SshRunner.Session,
        activeSessionId: String, fsSessionId: String,
        args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (profile, resolveError) = resolveArg(context, args)
        if (profile == null) return fail(resolveError.orEmpty())
        val command = args.optString("command", "")
        if (command.isBlank()) return fail("Error: 'command' is required.")
        val (cwd, cwdError) = resolveCwd(args.optString("cwd", ""), profile)
        if (cwdError != null) return fail(cwdError)
        val timeoutArg = if (args.has("timeout") && !args.isNull("timeout")) {
            val raw = args.opt("timeout")
            (raw as? Number)?.toInt()
                ?: return fail("Error: 'timeout' must be a number of seconds.")
        } else {
            DEFAULT_TIMEOUT_S
        }
        timeoutError(timeoutArg)?.let { return fail(it) }
        trustGate(context, profile)?.let { return fail(it) }
        val (justApproved, firstRefusal) =
            firstUseApproval(context, activeSessionId, fsSessionId, profile, command)
        if (firstRefusal != null) return fail(firstRefusal)
        shellApproval(context, activeSessionId, profile, command, cwd, justApproved)
            ?.let { return fail(it) }
        recheck(context, profile)?.let { return fail(it) }
        val timeoutS = clampTimeout(timeoutArg)
        val script = SshCommand.shellScript(cwd.ifEmpty { null }, command)
        val r = SshRunner.runTty(context, session, profile, script, timeoutS * 1000L)
        runFailure(context, profile, r)?.let { return fail(it) }
        val label = SshHostResolver.displayName(profile)
        if (r.exitCode == 124) {
            return fail(
                "Error: the command on \"$label\" timed out after $timeoutS s and was hung up. " +
                    "For long work use ssh_job_start, which runs detached on the host.",
            )
        }
        if (r.exitCode == SshCommand.EXIT_CD_FAILED) {
            return fail("Error: the directory ${cwd.ifEmpty { "~" }} is not available on \"$label\"; the command did not run.")
        }
        val body = clean(context, profile, r.output).trimEnd()
        val text = (if (body.isEmpty()) "(no output)" else body) +
            "\n[ssh_exec on \"$label\" exited ${r.exitCode} in ${r.durationMs} ms]"
        return if (r.exitCode == 0) ok(text) else fail(text)
    }

    private suspend fun jobStart(
        context: Context, session: SshRunner.Session,
        activeSessionId: String, fsSessionId: String,
        args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (profile, resolveError) = resolveArg(context, args)
        if (profile == null) return fail(resolveError.orEmpty())
        val command = args.optString("command", "")
        if (command.isBlank()) return fail("Error: 'command' is required.")
        val (cwd, cwdError) = resolveCwd(args.optString("cwd", ""), profile)
        if (cwdError != null) return fail(cwdError)
        trustGate(context, profile)?.let { return fail(it) }
        val (justApproved, firstRefusal) =
            firstUseApproval(context, activeSessionId, fsSessionId, profile, command)
        if (firstRefusal != null) return fail(firstRefusal)
        shellApproval(context, activeSessionId, profile, command, cwd, justApproved)
            ?.let { return fail(it) }
        recheck(context, profile)?.let { return fail(it) }
        val label = SshHostResolver.displayName(profile)
        val id = SshJobs.newJobId(UUID.randomUUID().toString().replace("-", ""))
        // Record BEFORE launch (S-T3): if the connection drops, the app is
        // killed or the call is cancelled after the remote started the
        // job, the record (and its id) still exists to check/kill/clear.
        val pending = SshJobs.Job(
            id = id,
            hostId = profile.id,
            hostName = label,
            label = SshJobs.sanitizeLabel(args.optString("label", "")),
            command = SshJobs.storedCommand(command),
            cwd = cwd,
            pid = 0,
            status = SshJobs.Status.PENDING,
            startedAt = System.currentTimeMillis(),
            sessionId = activeSessionId,
        )
        SshJobs.add(context, pending)
        val r = try {
            SshRunner.runScript(context, session, profile, SshJobs.startScript(id, command, cwd), SshRunner.scaledTimeout(context, profile, 60_000L))
        } catch (e: kotlinx.coroutines.CancellationException) {
            SshJobs.update(context, pending.copy(status = SshJobs.Status.UNKNOWN))
            throw e
        }
        runFailure(context, profile, r)?.let {
            SshJobs.update(context, pending.copy(status = SshJobs.Status.UNKNOWN))
            return fail(
                it + " Job record $id was kept in case the job did start; check ssh_job_status " +
                    "before starting it again.",
            )
        }
        val pid = SshJobs.parsePid(r.output)
        if (r.exitCode != 0 || pid <= 0) {
            val state = SshJobs.parseKillState(r.output)
            SshJobs.update(
                context,
                pending.copy(
                    pid = pid,
                    status = if (state == "start-failed" && pid <= 0) {
                        SshJobs.Status.DEAD
                    } else {
                        SshJobs.Status.UNKNOWN
                    },
                ),
            )
            return fail(
                "Error: the job could not be confirmed started on \"$label\" (status ${r.exitCode}" +
                    (if (pid <= 0) ", no pid reported" else "") +
                    "). Record $id was kept; check ssh_job_status before retrying, and check that " +
                    "the home directory is writable.",
            )
        }
        val job = pending.copy(pid = pid, status = SshJobs.Status.RUNNING)
        SshJobs.update(context, job)
        return ok(
            "Started detached job $id on \"$label\" (pid $pid). " +
                "It keeps running through disconnects. Log: ~/${SshJobs.REMOTE_DIR}/$id/log. " +
                "Poll with ssh_job_status, read with ssh_job_logs; do not poll in a tight loop.",
        )
    }

    /** The job named by `job_id` and its host, or the error text. */
    private fun jobAndHost(
        context: Context, args: JSONObject, sessionId: String, exactOnly: Boolean = false,
    ): Triple<SshJobs.Job?, SshHostProfile?, String?> {
        val id = args.optString("job_id", "").trim()
        if (id.isEmpty()) return Triple(null, null, "Error: 'job_id' is required. Call ssh_job_list for known jobs.")
        val job = SshJobs.find(context, id, exactOnly = exactOnly)
            ?: return Triple(
                null, null,
                "Error: unknown job \"$id\"" +
                    (if (exactOnly) " (the exact job id is required here)" else "") +
                    ". Jobs from this conversation: " +
                    SshJobs.list(context)
                        .filter { jobVisibleInList(it, sessionId, all = false) }
                        .joinToString(", ") { it.id }.ifEmpty { "(none)" } +
                    ". ssh_job_list with all=true shows jobs from other conversations.",
            )
        val profile = SshHostStore.profile(context, job.hostId)
            ?: return Triple(
                job, null,
                "Error: job ${job.id} ran on \"${SshJobs.redactForDescribe(job.hostName)}\", which has been deleted, so it cannot be reached. " +
                    "Its record can be forgotten with ssh_job_clear (force=true); a process still running there was not killed.",
            )
        return Triple(job, profile, null)
    }

    private suspend fun jobStatus(
        context: Context, session: SshRunner.Session, activeSessionId: String, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (job, profile, error) = jobAndHost(context, args, activeSessionId)
        if (job == null || profile == null) return fail(error.orEmpty())
        recheck(context, profile)?.let { return fail(it) }
        val r = SshRunner.runScript(context, session, profile, SshJobs.probeScript(job.id), SshRunner.scaledTimeout(context, profile, 45_000L))
        runFailure(context, profile, r)?.let { return fail(it) }
        val probe = SshJobs.parseProbe(r.output)
        val youngPending = job.status == SshJobs.Status.PENDING &&
            System.currentTimeMillis() - job.startedAt < 120_000L
        val updated = job.copy(
            status = when {
                // A killed runner never writes its exit file, so the probe
                // reads "dead"; the record's own killed state is truer.
                job.status == SshJobs.Status.KILLED && probe.state == SshJobs.Status.DEAD ->
                    SshJobs.Status.KILLED
                // Identity could not be verified: keep the last known
                // live state instead of inventing dead/running.
                probe.state == SshJobs.Status.UNKNOWN && SshJobs.isLive(job.status) -> job.status
                probe.state == SshJobs.Status.MISSING && youngPending -> SshJobs.Status.PENDING
                else -> probe.state
            },
            exitCode = probe.exitCode ?: job.exitCode,
            pid = if (probe.pid > 0) probe.pid else job.pid,
            finishedAt = if (probe.state == SshJobs.Status.FINISHED && job.finishedAt == 0L) {
                System.currentTimeMillis()
            } else {
                job.finishedAt
            },
        )
        SshJobs.update(context, updated)
        val note = if (probe.state == SshJobs.Status.UNKNOWN) {
            "\nThe process identity could not be verified on the host (no /proc, ps or fresh " +
                "heartbeat), so the last known state is shown; the job was not signalled."
        } else {
            ""
        }
        return ok(SshJobs.describe(updated, orphan = false) + note)
    }

    private suspend fun jobLogs(
        context: Context, session: SshRunner.Session, activeSessionId: String, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (job, profile, error) = jobAndHost(context, args, activeSessionId)
        if (job == null || profile == null) return fail(error.orEmpty())
        recheck(context, profile)?.let { return fail(it) }
        val lines = args.optInt("lines", 100).coerceIn(1, 2000)
        val r = SshRunner.runScript(context, session, profile, SshJobs.logsScript(job.id, lines), SshRunner.scaledTimeout(context, profile, 45_000L))
        runFailure(context, profile, r)?.let { return fail(it) }
        val body = clean(context, profile, r.output).trimEnd()
        return ok(
            "Log of ${job.id} on \"${SshHostResolver.displayName(profile)}\" (last $lines lines, ${SshJobs.statusText(job)}):\n" +
                body.ifEmpty { "(no output yet)" },
        )
    }

    private fun jobList(
        context: Context, activeSessionId: String, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val all = args.optBoolean("all", false)
        val every = SshJobs.list(context)
        var jobs = every.filter { jobVisibleInList(it, activeSessionId, all) }
        val hidden = every.size - jobs.size
        val hostRef = args.optString("host", "").trim()
        if (hostRef.isNotEmpty()) {
            val (profile, resolveError) = resolveArg(context, args)
            if (profile == null) return fail(resolveError.orEmpty())
            jobs = jobs.filter { it.hostId == profile.id }
        }
        val existing = SshHostStore.profiles(context).map { it.id }.toSet()
        val running = jobs.count { SshJobs.isLive(it.status) }
        val header = if (jobs.isEmpty()) {
            "No detached SSH jobs" + if (all) "." else " from this conversation."
        } else {
            "Detached SSH jobs (${jobs.size}, $running believed running; ssh_job_status checks live):\n" +
                jobs.joinToString("\n") { SshJobs.describe(it, orphan = it.hostId !in existing) }
        }
        val footer = if (!all && hidden > 0) {
            "\n$hidden job(s) from other conversations are not shown; call ssh_job_list with all=true to see them."
        } else {
            ""
        }
        return ok(header + footer)
    }

    private suspend fun jobKill(
        context: Context, session: SshRunner.Session, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        // Exact id only for kill (S-N3), approval always (S-C1).
        val (job, profile, error) = jobAndHost(context, args, "", exactOnly = true)
        if (job == null || profile == null) return fail(error.orEmpty())
        val signal = args.optString("signal", "TERM").trim().uppercase()
        if (signal !in listOf("TERM", "KILL", "INT")) {
            return fail("Error: 'signal' must be TERM, KILL or INT.")
        }
        trustGate(context, profile)?.let { return fail(it) }
        val label = SshHostResolver.displayName(profile)
        approveAction(
            context = context,
            displayName = "Stop SSH job ${job.id}",
            place = "on \"$label\" · SIG$signal to the whole process group",
            detail = "Stops the detached job and its child processes. The job log stays on the host.",
            caption = job.command.ifEmpty { job.id },
            destructive = signal == "KILL",
        )?.let { return fail(it) }
        recheck(context, profile)?.let { return fail(it) }
        val r = SshRunner.runScript(context, session, profile, SshJobs.killScript(job.id, signal), SshRunner.scaledTimeout(context, profile, 45_000L))
        runFailure(context, profile, r)?.let { return fail(it) }
        return when (val state = SshJobs.parseKillState(r.output)) {
            "killed" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.KILLED, finishedAt = System.currentTimeMillis()))
                ok("Job ${job.id} on \"$label\" was sent SIG$signal and verified stopped (whole process group).")
            }
            "finished" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.FINISHED))
                ok("Job ${job.id} on \"$label\" had already finished; nothing was killed.")
            }
            "not-running", "no-pid" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.DEAD))
                ok("Job ${job.id} on \"$label\" was not running ($state); nothing was killed.")
            }
            "marker-mismatch" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.DEAD))
                fail(
                    "Error: job ${job.id} was NOT killed: the pid in its pid file now belongs to a different process " +
                        "(recycled pid), so killing it could hit something unrelated. The job itself is gone.",
                )
            }
            "unverified" -> fail(
                "Error: job ${job.id} was NOT killed: the process identity could not be verified on \"$label\" " +
                    "(no /proc, ps or fresh heartbeat), so nothing was signalled. Check ssh_job_status, " +
                    "or stop it on the host directly.",
            )
            "still-running" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.RUNNING))
                fail(
                    "Error: job ${job.id} on \"$label\" is STILL RUNNING after SIG$signal (verified on the host). " +
                        "It was not reported killed. Retry with signal KILL if it must stop.",
                )
            }
            else -> fail("Error: killing job ${job.id} on \"$label\" gave an unexpected answer ($state). Check ssh_job_status.")
        }
    }

    private suspend fun jobClear(
        context: Context, session: SshRunner.Session, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val force = args.optBoolean("force", false)
        val jobs = SshJobs.list(context)
        if (jobs.isEmpty()) return ok("No detached SSH job records to clear.")
        val hosts = SshHostStore.profiles(context)
        val existing = hosts.map { it.id }.toSet()
        val (candidates, kept) = SshJobs.clearable(jobs, existing)
        if (candidates.isEmpty()) {
            return ok(
                "Nothing to clear: ${kept.size} record(s) still believed running (" +
                    kept.joinToString(", ") { it.id } +
                    "); check them with ssh_job_status, then clear again.",
            )
        }
        approveAction(
            context = context,
            displayName = "Clear ${candidates.size} SSH job record(s)",
            place = if (force) "force: records are forgotten even if their directory remains" else "directories are removed on the host(s)",
            detail = "Removes the job directories (command and log) on the host(s) and forgets the records. " +
                if (force) {
                    "With force, a record is forgotten even when its directory could not be removed."
                } else {
                    "A record whose directory cannot be removed is kept and reported."
                },
            caption = candidates.joinToString("\n") { job ->
                job.id + "  " + SshJobs.statusText(job) + "  on \"" +
                    SshJobs.redactForDescribe(job.hostName) + "\"  " +
                    SshJobs.redactForDescribe(job.command.replace('\n', ' ')).take(120)
            },
            destructive = force,
        )?.let { return fail(it) }

        // Bounded remote cleanup; a record is dropped only once its
        // directory is gone, or with explicit force (S-T4). Left-over
        // directories are counted and named, never hidden.
        var remoteRemoved = 0
        var attempts = 0
        val drop = HashSet<String>()
        val dirsLeft = ArrayList<String>()
        val keptNotRemoved = ArrayList<String>()
        for (job in candidates) {
            val profile = hosts.firstOrNull { it.id == job.hostId }
            var removed = false
            if (profile != null && attempts < 10 && recheck(context, profile) == null) {
                attempts++
                val r = SshRunner.runScript(
                    context, session, profile,
                    SshJobs.removeScript(job.id, force = force), SshRunner.scaledTimeout(context, profile, 15_000L),
                )
                removed = r.exitCode == 0 && SshJobs.parseKillState(r.output) == "removed"
            }
            if (removed) {
                remoteRemoved++
                drop.add(job.id)
            } else {
                dirsLeft.add(job.id)
                if (force) drop.add(job.id) else keptNotRemoved.add(job.id)
            }
        }
        SshJobs.remove(context, drop)
        return ok(buildString {
            append("Cleared ").append(drop.size).append(" job record(s)")
            append(", removed ").append(remoteRemoved).append(" job director")
            append(if (remoteRemoved == 1) "y" else "ies").append(" on the host(s).")
            if (dirsLeft.isNotEmpty()) {
                append(" ").append(dirsLeft.size)
                    .append(" remote director").append(if (dirsLeft.size == 1) "y was" else "ies were")
                    .append(" NOT removed (").append(dirsLeft.joinToString(", ")).append(")")
                if (force) {
                    append("; their records were forgotten because force=true, so the directories " +
                        "(command and log) remain on the host until removed there.")
                } else {
                    append("; their records were kept. Retry when the host is reachable and trusted, " +
                        "or call ssh_job_clear with force=true to forget the records anyway.")
                }
            }
            if (kept.isNotEmpty()) {
                append(" Kept ").append(kept.size).append(" record(s) still believed running (")
                    .append(kept.joinToString(", ") { it.id })
                    .append("); check them with ssh_job_status, then clear again.")
            }
        })
    }
}
