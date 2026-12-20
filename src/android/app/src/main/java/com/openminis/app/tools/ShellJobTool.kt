package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.HarnessOutput
import com.openminis.app.agent.PlanMode
import com.openminis.app.agent.SessionProject
import com.openminis.app.agent.ShellApproval
import com.openminis.app.agent.ShellJobRules
import com.openminis.app.agent.ShellJobs
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * [T-coding-m14-jobs] `shell_job`: start a long-running command without
 * blocking the turn, then list, read and stop it.
 *
 * A separate tool rather than new parameters on `shell_execute`: that tool's
 * schema is shared word for word with iOS, every call of it returns "the
 * output", and a `background` flag would give one tool two result shapes. Here
 * the four actions and their results stay small and explicit.
 *
 * `start` is gated exactly like `shell_execute`: plan mode (read-only commands
 * only), then [ShellApproval.check] with the same project grants. Output is
 * masked on the way to the model ([HarnessOutput.forModel]). Refused for a sub
 * agent: it cannot ask for approval and would leave jobs nobody watches.
 */
object ShellJobTool {
    const val NAME = "shell_job"

    val ACTIONS: List<String> = listOf("start", "list", "output", "kill")

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Run a long-running command in the background (a dev server, a watcher, a long build) and keep working. " +
            "action=\"start\": starts `command` under /bin/sh in the project directory and returns a job id at once; " +
            "its output goes to a log file. action=\"output\": returns what the job printed since your last read " +
            "(pass `offset` to read from a byte position). action=\"list\": the jobs of this conversation and their state. " +
            "action=\"kill\": stops the job. Use shell_execute for anything that finishes within its timeout. " +
            "At most " + ShellJobRules.MAX_RUNNING_PER_SESSION + " jobs run at once; a job stops at its time limit, " +
            "when the conversation is closed, or when Android stops the app. Stop the jobs you started when they are no longer needed.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 3-8 word summary of what this tool call does, shown to the user (e.g. 'Start the dev server')."),
            "action" to AgentToolParam("string", "\"start\", \"list\", \"output\" or \"kill\".", enumValues = ACTIONS),
            "command" to AgentToolParam("string", "For start: the shell command to run in the background. POSIX sh; do not add `&` or `nohup`."),
            "job_id" to AgentToolParam("string", "For output and kill: the id returned by start, e.g. job-1."),
            "timeout" to AgentToolParam("integer", "For start: time limit in seconds (default: " + ShellJobRules.DEFAULT_TIMEOUT_S + ", maximum: " + ShellJobRules.MAX_TIMEOUT_S + "). The job is stopped when it is reached."),
            "offset" to AgentToolParam("integer", "For output: byte position in the log to read from. Omit to continue after your last read; 0 reads from the start."),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf("tool_title", "action", "command", "job_id", "timeout", "offset"),
    )

    // ------------------------------------------------------------------ pure

    const val SUB_AGENT_REFUSAL =
        "Refused: a sub agent cannot use background jobs. Run the command with shell_execute, or report it to the " +
            "parent agent, which can start it in the background."

    const val DISABLED =
        "The shell_job tool is disabled in this app's settings and cannot be used. Do not try it again in this " +
            "conversation; run the command with shell_execute instead."

    fun unknownAction(raw: String): String =
        "Error: unknown action '" + raw + "'. Valid values for `action`: " + ACTIONS.joinToString(", ") + "."

    fun unknownJob(jobId: String, known: List<String>): String =
        "Error: no background job '" + jobId + "' in this conversation. " +
            (if (known.isEmpty()) "There are no jobs; start one with action \"start\"." else "Known jobs: " + known.joinToString(", ") + ".")

    fun describe(job: ShellJobs.Job, now: Long): String {
        val end = if (job.isRunning) now else job.endedAt
        return job.id + "  " + ShellJobRules.statusText(job.status, job.exitCode, job.killReason) +
            "  " + (if (job.isRunning) "for " else "after ") + ShellJobRules.age(end - job.startedAt) +
            "  log " + job.logGuestPath + " (" + job.logFile.length() + " bytes)" +
            "\n    " + ShellJobRules.oneLine(job.command, 160)
    }

    fun listText(jobs: List<ShellJobs.Job>, now: Long): String =
        if (jobs.isEmpty()) {
            "No background jobs in this conversation."
        } else {
            "Background jobs (" + jobs.count { it.isRunning } + " running):\n" + jobs.joinToString("\n") { describe(it, now) }
        }

    fun outputText(job: ShellJobs.Job, slice: ShellJobRules.Slice, masked: String, now: Long): String = buildString {
        append(job.id).append(": ").append(ShellJobRules.statusText(job.status, job.exitCode, job.killReason))
        append(if (job.isRunning) ", running for " else ", ran for ")
        append(ShellJobRules.age((if (job.isRunning) now else job.endedAt) - job.startedAt)).append('\n')
        if (slice.skipped > 0) {
            append("[").append(slice.skipped).append(" earlier bytes not shown; the whole log is at ").append(job.logGuestPath).append("]\n")
        }
        if (masked.isEmpty()) {
            append(if (slice.from == 0L && slice.size == 0L) "(no output yet)" else "(no new output since byte " + slice.from + ")")
        } else {
            append(masked)
            if (!masked.endsWith("\n")) append('\n')
            append("[bytes ").append(slice.from + slice.skipped).append("-").append(slice.next).append(" of ").append(slice.size)
                .append("; next offset ").append(slice.next).append("]")
        }
    }

    // --------------------------------------------------------------- execute

    suspend fun execute(
        argsJson: String,
        context: Context,
        sessionId: String,
        fsSessionId: String,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return ToolExecutionResult("Error: the arguments are not valid JSON.", false)
        }
        val title = args.optString("tool_title", NAME).ifEmpty { NAME }
        if (isSubAgent) return ToolExecutionResult(SUB_AGENT_REFUSAL, false, toolTitle = title)
        if (!ShellJobs.isEnabled(context)) return ToolExecutionResult(DISABLED, false, toolTitle = title)
        if (sessionId.isEmpty() || fsSessionId.isEmpty()) {
            return ToolExecutionResult("Error: this conversation cannot run background jobs yet.", false, toolTitle = title)
        }
        val action = args.optString("action", "").trim().lowercase()
        return try {
            when (action) {
                "start" -> start(args, argsJson, context, sessionId, fsSessionId, title)
                "list" -> {
                    val jobs = ShellJobs.list(sessionId)
                    jobs.forEach { if (!it.isRunning) it.endReported = true }
                    ToolExecutionResult(listText(jobs, System.currentTimeMillis()), true, toolTitle = title)
                }
                "output", "kill" -> {
                    val jobId = args.optString("job_id", "").trim()
                    val job = ShellJobs.find(sessionId, jobId)
                        ?: return ToolExecutionResult(unknownJob(jobId, ShellJobs.list(sessionId).map { it.id }), false, toolTitle = title)
                    if (action == "kill") {
                        val wasRunning = job.isRunning
                        if (wasRunning) {
                            ShellJobs.kill(job, "stopped by the agent")
                            var waited = 0
                            while (job.isRunning && waited < 3_000) {
                                delay(100)
                                waited += 100
                            }
                        }
                        job.endReported = !job.isRunning
                        val text = if (!wasRunning) {
                            job.id + " had already ended: " + ShellJobRules.statusText(job.status, job.exitCode, job.killReason) + "."
                        } else if (job.isRunning) {
                            job.id + " was told to stop but is still shutting down; check with action \"list\"."
                        } else {
                            job.id + " stopped. Its log stays at " + job.logGuestPath + "."
                        }
                        ToolExecutionResult(text, true, toolTitle = title)
                    } else {
                        output(args, context, job, title)
                    }
                }
                else -> ToolExecutionResult(unknownAction(args.optString("action", "")), false, toolTitle = title)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolExecutionResult("Error: shell_job failed (" + e.javaClass.simpleName + ").", false, toolTitle = title)
        }
    }

    private fun output(args: JSONObject, context: Context, job: ShellJobs.Job, title: String): ToolExecutionResult {
        val offset = if (args.has("offset") && !args.isNull("offset")) args.optLong("offset", job.readCursor) else job.readCursor
        val slice = ShellJobRules.readSlice(job.logFile, offset, ShellJobRules.DEFAULT_READ_CHARS)
        job.readCursor = slice.next
        if (!job.isRunning) job.endReported = true
        val clean = com.openminis.app.sandbox.TerminalSanitizer.sanitize(slice.text)
        val masked = HarnessOutput.forModel(context, clean)
        return ToolExecutionResult(outputText(job, slice, masked, System.currentTimeMillis()), true, toolTitle = title)
    }

    private suspend fun start(
        args: JSONObject,
        argsJson: String,
        context: Context,
        sessionId: String,
        fsSessionId: String,
        title: String,
    ): ToolExecutionResult {
        val command = args.optString("command", "")
        if (command.isBlank()) {
            return ToolExecutionResult("Error: 'command' is required for action \"start\".", false, toolTitle = title)
        }
        // Plan mode: judged as the shell command it is (read-only commands only).
        PlanMode.refusal(context, fsSessionId, "shell_execute", argsJson)?.let {
            return ToolExecutionResult(it, false, toolTitle = title)
        }
        // [batch4-worktree] An explicit cwd (a worktree child's is injected
        // by the dispatcher remap) wins over the parent project default.
        val projectDir = SessionProject.resolveForShell(
            context = context, sessionId = fsSessionId,
            cwdArg = args.optString("cwd", "").ifBlank { null }, persist = false,
        )
        val dir = projectDir.dir ?: SessionProject.DEFAULT_DIR
        // The same gate, with the same remembered grants, as shell_execute.
        ShellApproval.check(
            context = context,
            command = command,
            dir = dir,
            isSubAgent = false,
            grantDir = projectDir.dir,
            sessionId = sessionId,
        )?.let { return ToolExecutionResult(it, false, toolTitle = title) }

        val (job, refusal) = ShellJobs.start(
            context = context,
            sessionId = sessionId,
            fsSessionId = fsSessionId,
            command = command,
            title = if (title == NAME) "" else title,
            dir = dir,
            timeoutSeconds = args.optInt("timeout", 0),
        )
        if (job == null) return ToolExecutionResult(refusal ?: "Error: the job could not be started.", false, toolTitle = title)

        // Give a command that fails at once (typo, missing program) the chance to say so here.
        var waited = 0L
        while (job.isRunning && waited < ShellJobRules.START_WAIT_MS) {
            delay(150)
            waited += 150
        }
        val slice = ShellJobRules.readSlice(job.logFile, 0L, 1_500)
        job.readCursor = slice.next
        val first = HarnessOutput.forModel(context, com.openminis.app.sandbox.TerminalSanitizer.sanitize(slice.text)).trim()
        val text = buildString {
            if (job.isRunning) {
                append("Started ").append(job.id).append(" in ").append(dir).append(" (time limit ").append(job.timeoutSeconds).append("s). ")
                append("It keeps running while you work. Read new output with action \"output\" and job_id \"").append(job.id)
                append("\"; stop it with action \"kill\". Log: ").append(job.logGuestPath)
            } else {
                job.endReported = true
                append(job.id).append(" ended right away: ").append(ShellJobRules.statusText(job.status, job.exitCode, job.killReason))
                append(". Log: ").append(job.logGuestPath)
            }
            if (first.isNotEmpty()) append("\nFirst output:\n").append(first)
        }
        return ToolExecutionResult(text, job.isRunning || job.exitCode == 0, toolTitle = title)
    }
}
