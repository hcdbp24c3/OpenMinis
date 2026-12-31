package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.agent.ShellApproval
import org.json.JSONObject

/**
 * [T-coding-m15-ssh] `shell_execute` on an SSH host.
 *
 * `ChatViewModel.executeShellCommand` keeps doing everything it does for a
 * local command — streaming lines into the tool card, the timeout, Stop, live
 * and final secret masking, the exit-code suffix. This object only changes WHAT
 * runs: [prepare] turns the model's command into one local command
 * (`sh /root/.minis-ssh-private/r_<id>.sh`, a launcher that execs ssh),
 * and [finish]
 * cleans up and explains a connection failure.
 *
 * What still applies, and where:
 *  - plan mode: `PlanMode.refusal` runs in `executeTool` before this, on the
 *    command as written, wherever it is going to run;
 *  - approval: [ShellApproval.check] is called here with the same switches and
 *    the same risk classifier, but with its own place label and its own grant
 *    key ([SshEnvironment.grantKey]) — an always-allow prefix given for the
 *    sandbox never covers a host, and one host's never covers another;
 *  - hooks: pre_tool / post_tool hooks run as before, i.e. LOCALLY in the
 *    sandbox around the call (they are the user's own scripts and see the tool
 *    arguments); a remote project's `.minis/hooks.json` is not read;
 *  - a sub agent uses its parent's environment and can neither be asked for an
 *    approval nor for a host-key decision.
 *
 * Stop / timeout: the launcher runs `ssh -tt`. The remote command gets a
 * pseudo-terminal, so when the local ssh process is killed the server closes
 * that terminal and the kernel sends SIGHUP to the remote command. Without a
 * terminal the remote command would keep running after Stop. The price is that
 * stdout and stderr arrive as one stream (they already are one stream in the
 * tool result) and that programs see a terminal; the script therefore sets
 * TERM=dumb and the pagers to `cat`, turns off CR translation, and gives the
 * command /dev/null as stdin. A command that detaches itself (`nohup … &`,
 * `setsid`) survives, which is what lets the model start long work on purpose.
 */
object SshShell {

    class Prepared internal constructor(
        /** Non-null: the tool result; nothing may run. */
        val refusal: String?,
        /** The sandbox command to run instead of the model's command. */
        val localCommand: String,
        /** Per-invocation binds the execution must carry (audit S-T10). */
        val bindMounts: Map<String, String> = emptyMap(),
        internal val profile: SshHostProfile?,
        internal val run: SshRunner.Prepared?,
        internal val sessionId: String,
        internal val rememberDir: String?,
        internal val clearDir: Boolean,
        internal val dir: String?,
    ) {
        /** Set once the run directory is gone, by [finish] or [abandon]. */
        internal var cleaned: Boolean = false
    }

    private fun refuse(text: String) = Prepared(text, "", emptyMap(), null, null, "", null, false, null)

    /**
     * Null = this call runs in the local sandbox, unchanged. Otherwise either a
     * refusal or the prepared remote run.
     *
     * @param persist false for a sub agent, which never moves the remote project.
     */
    suspend fun prepare(
        context: Context,
        activeSessionId: String,
        fsSessionId: String,
        args: JSONObject,
        command: String,
        isSubAgent: Boolean,
        persist: Boolean,
    ): Prepared? {
        // The user switched environments mid-turn: hand the call back once.
        SshEnvironment.switchNotice(context, fsSessionId)?.let { return refuse(it) }
        val profile = SshEnvironment.current(context, fsSessionId) ?: return null
        val wanted = if (args.has(SshEnvironment.ARG_ENVIRONMENT) && !args.isNull(SshEnvironment.ARG_ENVIRONMENT)) {
            args.optString(SshEnvironment.ARG_ENVIRONMENT, "").trim().lowercase()
        } else {
            ""
        }
        if (wanted == SshEnvironment.ENV_LOCAL) return null
        if (wanted.isNotEmpty() && wanted != SshEnvironment.ENV_REMOTE) {
            return refuse("Error: '${SshEnvironment.ARG_ENVIRONMENT}' must be \"${SshEnvironment.ENV_REMOTE}\" or \"${SshEnvironment.ENV_LOCAL}\".")
        }

        val stored = SshEnvironment.storedDir(context, fsSessionId, profile.id)
        val cwd = SshEnvironment.resolveCwd(
            if (args.has("cwd") && !args.isNull("cwd")) args.optString("cwd", "") else null,
            stored,
            profile,
        )
        cwd.error?.let { return refuse(it) }

        val script = SshCommand.shellScript(cwd.dir, command)
        SshCommand.scriptError(script)?.let { return refuse(it) }

        // Same gate, same switches, judged on the command as the model wrote it.
        ShellApproval.check(
            context = context,
            command = command,
            dir = SshEnvironment.approvalPlace(profile, cwd.dir),
            isSubAgent = isSubAgent,
            grantDir = SshEnvironment.grantKey(profile.id, cwd.dir),
            // [batch2-permissions] Session remembers apply on hosts too.
            sessionId = activeSessionId,
        )?.let { return refuse(it) }

        val session = SshRunner.Session(activeSessionId, fsSessionId)
        SshRunner.ensureTrusted(context, session, profile, isSubAgent)?.let { return refuse(it) }

        val (run, error) = SshRunner.prepare(context, profile, SshCommand.Mode.TTY, SshCommand.remoteLine(script))
        if (run == null) return refuse(error ?: SshRunner.NOT_READY)
        return Prepared(
            refusal = null,
            localCommand = run.command,
            bindMounts = run.bindMounts,
            profile = profile,
            run = run,
            sessionId = fsSessionId,
            rememberDir = if (persist) cwd.remember else null,
            clearDir = persist && cwd.clear,
            dir = cwd.dir,
        )
    }

    /**
     * After the command ended: remove the launcher and the one-shot secret,
     * remember the remote directory when the `cd` worked, and return the output
     * the model should read. Never throws.
     */
    fun finish(context: Context, prepared: Prepared, output: String, exitCode: Int): String {
        abandon(prepared)
        val profile = prepared.profile ?: return output
        return try {
            val failure = SshCommand.classify(exitCode, output)
            if (failure == null && exitCode != SshCommand.EXIT_CD_FAILED && exitCode != 124) {
                if (prepared.clearDir) SshEnvironment.setDir(context, prepared.sessionId, profile.id, null)
                prepared.rememberDir?.let { SshEnvironment.setDir(context, prepared.sessionId, profile.id, it) }
            }
            render(profile, prepared.dir, output, exitCode, failure, SshRunner.chainOrSelf(context, profile))
        } catch (_: Exception) {
            SshCommand.scrub(output, SshRunner.chainOrSelf(context, profile))
        }
    }

    /**
     * Delete the run directory without rendering a result: every exit
     * path after [prepare] that does not reach [finish] - a refusal
     * further down the shell path (vault_env parse/rejection, Stop
     * while preparing, an exception or cancellation around execute) -
     * must call this, or the hops' keys and passwords stay on disk
     * (audit 49182 TB-1). Idempotent and never throws; a refusal
     * [Prepared] (no run) is a no-op.
     */
    fun abandon(prepared: Prepared?) {
        if (prepared == null || prepared.cleaned) return
        prepared.cleaned = true
        SshRunner.cleanup(prepared.run)
    }

    /** Pure: the text for the model. */
    fun render(
        profile: SshHostProfile,
        dir: String?,
        output: String,
        exitCode: Int,
        failure: SshCommand.Failure?,
        hops: List<SshHostProfile> = listOf(profile),
    ): String {
        val clean = SshCommand.scrub(SshCommand.stripCarriageReturns(output), hops)
        if (failure != null) {
            // ssh's own message is replaced by ours; anything the command printed
            // before the connection broke is kept above it.
            val kept = clean.lines()
                .filterNot { isSshNoise(it) }
                .joinToString("\n").trim()
            val blamed = SshCommand.attributeHop(output, hops)
            val head = SshRunner.failureText(failure, profile, hops, blamed)
            val started = kept.isNotEmpty() && failure != SshCommand.Failure.NO_CLIENT && failure != SshCommand.Failure.NO_BASE64
            return if (started) {
                "$kept\n\n[SSH] The connection ended while the command was running: " +
                    SshCommand.describe(failure, SshHostResolver.displayName(blamed)) + " Whether the command finished on the host is unknown; check before repeating it."
            } else {
                head
            }
        }
        if (exitCode == SshCommand.EXIT_CD_FAILED) {
            return "$clean\n\n[SSH] The remote working directory ${dir ?: "~"} is not available on \"${SshHostResolver.displayName(profile)}\"; the command did not run. " +
                "Pass `cwd` with an existing directory, or `cwd: \"${SshEnvironment.HOME_TOKEN}\"` for the home directory."
        }
        return clean
    }

    private val NOISE = listOf(
        "ssh: ", "ssh_exchange_identification", "kex_exchange_identification", "client_loop:", "packet_write_wait",
        "timeout, server", "connection to ", "connection closed by", "connection reset by", "permission denied (",
        "host key verification failed", "@@@@@@@", "@    warning", "it is possible that someone", "someone could be eavesdropping",
        "it is also possible that a host key", "the fingerprint for the", "please contact your system administrator",
        "add correct host key in", "offending ", "host key for ", "no ed25519 host key is known", "no rsa host key is known",
        "no ecdsa host key is known", "(exit code: 255)", "received disconnect", "disconnected from", "authentication failed",
        "too many authentication failures", SshCommand.MARK_NO_CLIENT.lowercase(), SshCommand.MARK_NO_BASE64.lowercase(),
        "(exit code: ${SshCommand.EXIT_NO_CLIENT})", "(exit code: ${SshCommand.EXIT_NO_BASE64})",
    )

    internal fun isSshNoise(line: String): Boolean {
        val t = line.trim().lowercase()
        if (t.isEmpty()) return false
        return NOISE.any { t.startsWith(it) || (it.startsWith("(exit code") && t.contains(it)) }
    }
}
