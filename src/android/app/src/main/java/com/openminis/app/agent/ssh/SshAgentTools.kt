package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.agent.SecretRedactor
import com.openminis.app.agent.ShellApproval
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.AgentToolSwitch
import com.openminis.app.tools.ToolExecutionResult
import java.util.UUID
import org.json.JSONObject

/**
 * Agent-facing SSH tools, ported from dsh-ssh 0.6.5: `ssh_hosts`, `ssh_exec`
 * and the detached-job family `ssh_job_start/status/logs/list/kill/clear`.
 *
 * These complement the per-conversation SSH environment (SshEnvironment):
 * that switches a whole conversation onto one host, these let any
 * conversation offload a command or a long job to a named host and keep
 * working. Jobs run detached on the remote (SshJobs) and survive disconnects
 * and app restarts.
 *
 * Rules, same as the rest of the SSH layer:
 *  - the model sees host names, ids and aliases, never an address, a port or
 *    a credential (the resolver still accepts an address the user typed);
 *  - a host whose key is not pinned yet is REFUSED with instructions to Test
 *    it in Settings — these tools never prompt for trust and never accept a
 *    first key silently; a changed key fails closed in ssh itself
 *    (StrictHostKeyChecking=yes against the pins);
 *  - `ssh_exec` and `ssh_job_start` pass the same approval gate as
 *    `shell_execute`, with the per-host grant key, judged on the command as
 *    written. Plan mode is enforced by PlanMode.refusalFor before dispatch.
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
                "whether the host key is trusted, last test). Never includes addresses or credentials. " +
                "Call this before ssh_exec or ssh_job_start when you do not know the host names. " +
                "A host that is not trusted yet cannot be used: tell the user to Test it in Settings > Agent Tools > SSH hosts " +
                "and confirm the fingerprint; never try to bypass host-key checking.",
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
                "Each call is a fresh non-interactive session; nothing can be typed into it.",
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
                "downloads, training and long test suites. Do not add `&` or `nohup` yourself.",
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
            description = "List the detached SSH jobs this app started, newest first, with their last known state. " +
                "Use ssh_job_status for a live check of one job.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "host" to AgentToolParam("string", "Optional: only jobs on this host (name or id from ssh_hosts)."),
            ),
            required = listOf("tool_title"),
            propertyOrdering = listOf("tool_title", "host"),
        ),
        AgentToolDefinition(
            name = JOB_KILL,
            description = "Stop a detached SSH job and its whole process group on the host.",
            parameters = mapOf(
                "tool_title" to AgentToolParam("string", TITLE),
                "job_id" to AgentToolParam("string", JOB_ID_ARG),
                "signal" to AgentToolParam("string", "\"TERM\" (default), \"KILL\" or \"INT\".", enumValues = listOf("TERM", "KILL", "INT")),
            ),
            required = listOf("tool_title", "job_id"),
            propertyOrdering = listOf("tool_title", "job_id", "signal"),
        ),
        AgentToolDefinition(
            name = JOB_CLEAR,
            description = "Forget detached SSH job records that are finished, killed, dead, missing, or whose host was " +
                "deleted, and remove their job directories on the host when reachable. Jobs still believed running " +
                "are kept; check them with ssh_job_status first.",
            parameters = mapOf("tool_title" to AgentToolParam("string", TITLE)),
            required = listOf("tool_title"),
            propertyOrdering = listOf("tool_title"),
        ),
    )

    // ------------------------------------------------------------------ pure

    /**
     * The working directory for one call: the argument when given (absolute or
     * `~/…`, single line, no `..`), else the profile default, else empty
     * (remote home). Returns (dir, error).
     */
    fun resolveCwd(arg: String?, profile: SshHostProfile): Pair<String, String?> {
        val wanted = arg?.trim().orEmpty()
        if (wanted.isEmpty()) return profile.defaultDir to null
        if (wanted.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return "" to "Error: 'cwd' must be a single-line path on the host."
        }
        if (wanted.length > SshProfileRules.DIR_MAX) return "" to "Error: 'cwd' is too long."
        if (wanted.split('/').any { it == ".." }) return "" to "Error: 'cwd' must not contain '..' segments."
        if (wanted == "~" || wanted.startsWith("~/") || wanted.startsWith("/")) {
            return SshProfileRules.normalizeDir(wanted) to null
        }
        return "" to "Error: 'cwd' must be an absolute path on the host (starting with / or ~/), not \"$wanted\"."
    }

    fun clampTimeout(seconds: Int): Int =
        if (seconds <= 0) DEFAULT_TIMEOUT_S else seconds.coerceAtMost(MAX_TIMEOUT_S)

    /** Middle-truncate [text] to [cap] chars, marked (dsh-ssh's capOutput). */
    fun capOutput(text: String, cap: Int = MAX_OUTPUT_CHARS): String {
        if (text.length <= cap) return text
        val head = cap * 2 / 5
        val tail = cap - head
        return text.take(head) +
            "\n…[truncated ${text.length - cap} of ${text.length} chars]…\n" +
            text.takeLast(tail)
    }

    /** The ssh_hosts listing. Name/id/aliases only — never an address or port. */
    fun renderHosts(
        hosts: List<SshHostProfile>,
        trustedIds: Set<String>,
        fingerprints: Map<String, String>,
        jumpNames: Map<String, String>,
        lastTests: Map<String, SshHostStore.LastTest>,
    ): String {
        if (hosts.isEmpty()) {
            return "No SSH hosts are configured. The user can add one in Settings > Agent Tools > SSH hosts."
        }
        return buildString {
            append("SSH hosts (").append(hosts.size).append("):")
            for (p in hosts) {
                append("\n- \"").append(p.name).append("\" (id ").append(p.id).append(")")
                append("\n    aliases: ").append(SshHostResolver.aliases(p).joinToString(", ") { "\"$it\"" })
                append("\n    user ").append(p.user)
                append(", login ").append(if (p.auth == SshHostProfile.AUTH_KEY) "SSH key" else "password")
                if (p.defaultDir.isNotEmpty()) append(", default directory ").append(p.defaultDir)
                jumpNames[p.id]?.let { append(", via jump host \"").append(it).append('"') }
                if (p.id in trustedIds) {
                    append("\n    host key trusted")
                    fingerprints[p.id]?.let { append(" (").append(it).append(')') }
                } else {
                    append("\n    host key NOT trusted yet — cannot be used until the user Tests it in Settings and confirms the fingerprint")
                }
                lastTests[p.id]?.let { t ->
                    append("\n    last test: ").append(if (t.ok) "ok in ${t.millis} ms" else "failed")
                    if (t.system.isNotEmpty()) append(" · ").append(t.system)
                }
            }
        }
    }

    /** Why a tool call on [profile] may not run for trust reasons, or null. */
    fun untrustedText(profile: SshHostProfile): String =
        "Error: this call was NOT run. The host key of \"${profile.name}\" is not trusted yet, and these tools " +
            "never accept a first key silently. Tell the user to open Settings > Agent Tools > SSH hosts, tap " +
            "Test connection for \"${profile.name}\" and confirm the fingerprint. Do not retry until they have."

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
        if (!AgentToolSwitch.SSH.isEnabled(context)) {
            return fail("Error: the SSH tools are turned off in Settings > Agent Tools > SSH hosts. Do not try them again in this conversation.")
        }
        val session = SshRunner.Session(activeSessionId, fsSessionId)
        return try {
            when (name) {
                HOSTS -> ok(hostsText(context))
                EXEC -> exec(context, session, activeSessionId, args, isSubAgent, { ok(it) }, { fail(it) })
                JOB_START -> jobStart(context, session, activeSessionId, args, isSubAgent, { ok(it) }, { fail(it) })
                JOB_STATUS -> jobStatus(context, session, args, { ok(it) }, { fail(it) })
                JOB_LOGS -> jobLogs(context, session, args, { ok(it) }, { fail(it) })
                JOB_LIST -> jobList(context, args, { ok(it) }, { fail(it) })
                JOB_KILL -> jobKill(context, session, args, { ok(it) }, { fail(it) })
                JOB_CLEAR -> jobClear(context, session, { ok(it) })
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
        val byId = hosts.associateBy { it.id }
        val trusted = HashSet<String>()
        val fingerprints = HashMap<String, String>()
        val jumpNames = HashMap<String, String>()
        val lastTests = HashMap<String, SshHostStore.LastTest>()
        for (p in hosts) {
            val pinned = SshKnownHosts.pinned(context, p.host, p.port)
            if (pinned.isNotEmpty()) {
                trusted.add(p.id)
                fingerprints[p.id] = SshKnownHosts.typeLabel(pinned[0].type) + " " + SshKnownHosts.fingerprint(pinned[0])
            }
            byId[p.jumpHostId]?.let { jumpNames[p.id] = it.name }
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
        SshRunner.jumpRefusal(context, profile)?.let { return it }
        if (!SshKnownHosts.isPinned(context, profile.host, profile.port)) return untrustedText(profile)
        return null
    }

    private fun clean(context: Context, profile: SshHostProfile, output: String): String =
        SecretRedactor.forToolOutput(
            context,
            capOutput(SshCommand.scrub(SshCommand.stripCarriageReturns(output), profile)),
        )

    /** The failure text for a run, or null when the result is the command's own. */
    private fun runFailure(profile: SshHostProfile, r: SshRunner.Result): String? {
        SshCommand.classify(r.exitCode, r.output)?.let { return SshRunner.failureText(it, profile) }
        if (r.exitCode == -1 && r.output.startsWith("Error: ")) return r.output
        return null
    }

    private suspend fun exec(
        context: Context, session: SshRunner.Session, activeSessionId: String,
        args: JSONObject, isSubAgent: Boolean,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (profile, resolveError) = resolveArg(context, args)
        if (profile == null) return fail(resolveError.orEmpty())
        val command = args.optString("command", "")
        if (command.isBlank()) return fail("Error: 'command' is required.")
        val (cwd, cwdError) = resolveCwd(args.optString("cwd", ""), profile)
        if (cwdError != null) return fail(cwdError)
        trustGate(context, profile)?.let { return fail(it) }
        ShellApproval.check(
            context = context,
            command = command,
            dir = SshEnvironment.approvalPlace(profile, cwd.ifEmpty { null }),
            isSubAgent = isSubAgent,
            grantDir = SshEnvironment.grantKey(profile.id, cwd.ifEmpty { null }),
            sessionId = activeSessionId,
        )?.let { return fail(it) }
        val timeoutS = clampTimeout(args.optInt("timeout", DEFAULT_TIMEOUT_S))
        val script = SshCommand.shellScript(cwd.ifEmpty { null }, command)
        val r = SshRunner.runTty(context, session, profile, script, timeoutS * 1000L)
        runFailure(profile, r)?.let { return fail(it) }
        if (r.exitCode == 124) {
            return fail(
                "Error: the command on \"${profile.name}\" timed out after $timeoutS s and was hung up. " +
                    "For long work use ssh_job_start, which runs detached on the host.",
            )
        }
        if (r.exitCode == SshCommand.EXIT_CD_FAILED) {
            return fail("Error: the directory ${cwd.ifEmpty { "~" }} is not available on \"${profile.name}\"; the command did not run.")
        }
        val body = clean(context, profile, r.output).trimEnd()
        val text = (if (body.isEmpty()) "(no output)" else body) +
            "\n[ssh_exec on \"${profile.name}\" exited ${r.exitCode} in ${r.durationMs} ms]"
        return if (r.exitCode == 0) ok(text) else fail(text)
    }

    private suspend fun jobStart(
        context: Context, session: SshRunner.Session, activeSessionId: String,
        args: JSONObject, isSubAgent: Boolean,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (profile, resolveError) = resolveArg(context, args)
        if (profile == null) return fail(resolveError.orEmpty())
        val command = args.optString("command", "")
        if (command.isBlank()) return fail("Error: 'command' is required.")
        val (cwd, cwdError) = resolveCwd(args.optString("cwd", ""), profile)
        if (cwdError != null) return fail(cwdError)
        trustGate(context, profile)?.let { return fail(it) }
        ShellApproval.check(
            context = context,
            command = command,
            dir = SshEnvironment.approvalPlace(profile, cwd.ifEmpty { null }),
            isSubAgent = isSubAgent,
            grantDir = SshEnvironment.grantKey(profile.id, cwd.ifEmpty { null }),
            sessionId = activeSessionId,
        )?.let { return fail(it) }
        val id = SshJobs.newJobId(UUID.randomUUID().toString().replace("-", ""))
        val r = SshRunner.runScript(context, session, profile, SshJobs.startScript(id, command, cwd), 60_000L)
        runFailure(profile, r)?.let { return fail(it) }
        if (r.exitCode != 0) {
            return fail("Error: the job could not be started on \"${profile.name}\" (status ${r.exitCode}). Check that the home directory is writable.")
        }
        val job = SshJobs.Job(
            id = id,
            hostId = profile.id,
            hostName = profile.name,
            label = args.optString("label", "").trim().take(SshJobs.LABEL_MAX),
            command = command.take(SshJobs.COMMAND_MAX),
            cwd = cwd,
            pid = SshJobs.parsePid(r.output),
            status = SshJobs.Status.RUNNING,
            startedAt = System.currentTimeMillis(),
        )
        SshJobs.add(context, job)
        return ok(
            "Started detached job $id on \"${profile.name}\"${if (job.pid > 0) " (pid ${job.pid})" else ""}. " +
                "It keeps running through disconnects. Log: ~/${SshJobs.REMOTE_DIR}/$id/log. " +
                "Poll with ssh_job_status, read with ssh_job_logs; do not poll in a tight loop.",
        )
    }

    /** The job named by `job_id` and its host, or the error text. */
    private fun jobAndHost(
        context: Context, args: JSONObject,
    ): Triple<SshJobs.Job?, SshHostProfile?, String?> {
        val id = args.optString("job_id", "").trim()
        if (id.isEmpty()) return Triple(null, null, "Error: 'job_id' is required. Call ssh_job_list for known jobs.")
        val job = SshJobs.find(context, id)
            ?: return Triple(
                null, null,
                "Error: unknown job \"$id\". Known jobs: " +
                    SshJobs.list(context).joinToString(", ") { it.id }.ifEmpty { "(none)" } + ".",
            )
        val profile = SshHostStore.profile(context, job.hostId)
            ?: return Triple(
                job, null,
                "Error: job ${job.id} ran on \"${job.hostName}\", which has been deleted, so it cannot be reached. " +
                    "Its record can be forgotten with ssh_job_clear; a process still running there was not killed.",
            )
        return Triple(job, profile, null)
    }

    private suspend fun jobStatus(
        context: Context, session: SshRunner.Session, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (job, profile, error) = jobAndHost(context, args)
        if (job == null || profile == null) return fail(error.orEmpty())
        trustGate(context, profile)?.let { return fail(it) }
        val r = SshRunner.runScript(context, session, profile, SshJobs.probeScript(job.id), 45_000L)
        runFailure(profile, r)?.let { return fail(it) }
        val probe = SshJobs.parseProbe(r.output)
        val updated = job.copy(
            // A killed runner never writes its exit file, so the probe reads
            // "dead"; the record's own killed state is the truer one.
            status = if (job.status == SshJobs.Status.KILLED && probe.state == SshJobs.Status.DEAD) {
                SshJobs.Status.KILLED
            } else {
                probe.state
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
        return ok(SshJobs.describe(updated, orphan = false))
    }

    private suspend fun jobLogs(
        context: Context, session: SshRunner.Session, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (job, profile, error) = jobAndHost(context, args)
        if (job == null || profile == null) return fail(error.orEmpty())
        trustGate(context, profile)?.let { return fail(it) }
        val lines = args.optInt("lines", 100).coerceIn(1, 2000)
        val r = SshRunner.runScript(context, session, profile, SshJobs.logsScript(job.id, lines), 45_000L)
        runFailure(profile, r)?.let { return fail(it) }
        val body = clean(context, profile, r.output).trimEnd()
        return ok(
            "Log of ${job.id} on \"${profile.name}\" (last $lines lines, ${SshJobs.statusText(job)}):\n" +
                body.ifEmpty { "(no output yet)" },
        )
    }

    private fun jobList(
        context: Context, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        var jobs = SshJobs.list(context)
        val hostRef = args.optString("host", "").trim()
        if (hostRef.isNotEmpty()) {
            val (profile, resolveError) = resolveArg(context, args)
            if (profile == null) return fail(resolveError.orEmpty())
            jobs = jobs.filter { it.hostId == profile.id }
        }
        if (jobs.isEmpty()) return ok("No detached SSH jobs. Start one with ssh_job_start.")
        val existing = SshHostStore.profiles(context).map { it.id }.toSet()
        val running = jobs.count { it.status == SshJobs.Status.RUNNING }
        return ok(
            "Detached SSH jobs (${jobs.size}, $running believed running; ssh_job_status checks live):\n" +
                jobs.joinToString("\n") { SshJobs.describe(it, orphan = it.hostId !in existing) },
        )
    }

    private suspend fun jobKill(
        context: Context, session: SshRunner.Session, args: JSONObject,
        ok: (String) -> ToolExecutionResult, fail: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val (job, profile, error) = jobAndHost(context, args)
        if (job == null || profile == null) return fail(error.orEmpty())
        trustGate(context, profile)?.let { return fail(it) }
        val signal = args.optString("signal", "TERM").trim().uppercase()
        if (signal !in listOf("TERM", "KILL", "INT")) {
            return fail("Error: 'signal' must be TERM, KILL or INT.")
        }
        val r = SshRunner.runScript(context, session, profile, SshJobs.killScript(job.id, signal), 45_000L)
        runFailure(profile, r)?.let { return fail(it) }
        return when (val state = SshJobs.parseKillState(r.output)) {
            "killed" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.KILLED, finishedAt = System.currentTimeMillis()))
                ok("Job ${job.id} on \"${profile.name}\" was sent SIG$signal (whole process group). Check ssh_job_status to confirm it stopped.")
            }
            "finished" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.FINISHED))
                ok("Job ${job.id} on \"${profile.name}\" had already finished; nothing was killed.")
            }
            "not-running", "no-pid" -> {
                SshJobs.update(context, job.copy(status = SshJobs.Status.DEAD))
                ok("Job ${job.id} on \"${profile.name}\" was not running ($state); nothing was killed.")
            }
            "marker-mismatch" -> fail(
                "Error: job ${job.id} was NOT killed: the pid in its pid file now belongs to a different process " +
                    "(recycled pid), so killing it could hit something unrelated. The job itself is gone.",
            )
            else -> fail("Error: killing job ${job.id} on \"${profile.name}\" gave an unexpected answer ($state). Check ssh_job_status.")
        }
    }

    private suspend fun jobClear(
        context: Context, session: SshRunner.Session,
        ok: (String) -> ToolExecutionResult,
    ): ToolExecutionResult {
        val jobs = SshJobs.list(context)
        if (jobs.isEmpty()) return ok("No detached SSH job records to clear.")
        val hosts = SshHostStore.profiles(context)
        val existing = hosts.map { it.id }.toSet()
        val (clearable, kept) = SshJobs.clearable(jobs, existing)
        // Best-effort remote cleanup for finished jobs on trusted hosts,
        // bounded so clear never becomes a long series of connections.
        var remoteRemoved = 0
        var attempts = 0
        for (job in clearable) {
            if (attempts >= 10) break
            val profile = hosts.firstOrNull { it.id == job.hostId } ?: continue
            if (trustGate(context, profile) != null) continue
            attempts++
            val r = SshRunner.runScript(context, session, profile, SshJobs.removeScript(job.id), 30_000L)
            if (r.exitCode == 0 && r.output.contains("removed")) remoteRemoved++
        }
        SshJobs.remove(context, clearable.map { it.id }.toSet())
        return ok(buildString {
            append("Cleared ").append(clearable.size).append(" job record(s)")
            if (remoteRemoved > 0) append(", removed ").append(remoteRemoved).append(" job director")
                .append(if (remoteRemoved == 1) "y" else "ies").append(" on the host(s)")
            append('.')
            if (kept.isNotEmpty()) {
                append(" Kept ").append(kept.size).append(" record(s) still believed running (")
                    .append(kept.joinToString(", ") { it.id })
                    .append("); check them with ssh_job_status, then clear again.")
            }
        })
    }
}
