package com.openminis.app.agent

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.ExecutionCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** [T-coding-m14-jobs] Masks command output on its way to the model, like `shell_execute` does. */
object HarnessOutput {
    fun forModel(context: Context, text: String): String {
        val envMasked = try {
            com.openminis.app.data.EnvVarRedactor.redactIfEnabled(text).first
        } catch (_: Throwable) {
            text
        }
        return SecretRedactor.forToolOutput(context, envMasked)
    }
}

/**
 * [T-coding-m14-jobs] Pure rules of the background jobs: limits, the wrapper
 * script, reading a slice of a log, and the texts the model reads.
 */
object ShellJobRules {
    const val MAX_RUNNING_PER_SESSION = 3
    const val MAX_RUNNING_TOTAL = 5
    const val MAX_KEPT_PER_SESSION = 8

    const val DEFAULT_TIMEOUT_S = 1_800
    const val MAX_TIMEOUT_S = 14_400

    /** A job whose log grows past this is stopped. */
    const val MAX_LOG_BYTES = 8L * 1024 * 1024

    const val DEFAULT_READ_CHARS = 6_000
    const val MAX_READ_CHARS = 20_000

    /** How long `start` waits for the first output or an early exit before it answers. */
    const val START_WAIT_MS = 1_500L

    enum class Status { RUNNING, EXITED, KILLED, TIMED_OUT }

    fun clampTimeout(seconds: Int): Int =
        if (seconds <= 0) DEFAULT_TIMEOUT_S else seconds.coerceIn(5, MAX_TIMEOUT_S)

    fun clampReadChars(chars: Int): Int =
        if (chars <= 0) DEFAULT_READ_CHARS else chars.coerceIn(200, MAX_READ_CHARS)

    /** Why a new job may not start, or null when it may. */
    fun startRefusal(runningInSession: Int, runningTotal: Int): String? = when {
        runningInSession >= MAX_RUNNING_PER_SESSION ->
            "Error: this conversation already has $runningInSession background jobs running (the limit is " +
                "$MAX_RUNNING_PER_SESSION). Stop one with action \"kill\" or wait for one to finish; nothing was started."
        runningTotal >= MAX_RUNNING_TOTAL ->
            "Error: $runningTotal background jobs are running across all conversations (the limit is " +
                "$MAX_RUNNING_TOTAL; Android limits the processes an app may hold). Nothing was started."
        else -> null
    }

    /**
     * The script the sandbox runs: the job's own session id for the CLIs that
     * read it, the directory, then the command in a subshell with all output
     * sent to the log file (so nothing accumulates in app memory).
     */
    fun wrap(command: String, dir: String, logGuestPath: String, sessionId: String): String = buildString {
        append("export MINIS_CHAT_SESSION_ID=").append(SessionProject.shellQuote(sessionId)).append('\n')
        append("cd ").append(SessionProject.shellQuote(dir)).append(" || exit ").append(SessionProject.CD_FAILED_EXIT).append('\n')
        append("(\n").append(command).append("\n) > ").append(SessionProject.shellQuote(logGuestPath)).append(" 2>&1")
    }

    data class Slice(val text: String, val from: Long, val next: Long, val size: Long, val skipped: Long)

    /**
     * Up to [maxChars] of the log starting at byte [offset] (clamped into the
     * file). When more than that is new, the NEWEST part is returned and
     * [Slice.skipped] says how many bytes before it were left out.
     */
    fun readSlice(file: File, offset: Long, maxChars: Int): Slice {
        val size = if (file.isFile) file.length() else 0L
        val from = offset.coerceIn(0L, size)
        if (size == from) return Slice("", from, from, size, 0L)
        // A character is at most 4 bytes in UTF-8; read at most that many bytes.
        val maxBytes = maxChars.toLong() * 4L
        val start = if (size - from > maxBytes) size - maxBytes else from
        val bytes = ByteArray((size - start).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(bytes)
        }
        var text = String(bytes, Charsets.UTF_8)
        var skipped = start - from
        if (text.length > maxChars) {
            val cut = text.length - maxChars
            skipped += text.substring(0, cut).toByteArray(Charsets.UTF_8).size.toLong()
            text = text.substring(cut)
        }
        if (skipped > 0) {
            // Start on a line boundary when one is near, so the first line is whole.
            val nl = text.indexOf('\n')
            if (nl in 0 until 400 && nl + 1 < text.length) {
                skipped += text.substring(0, nl + 1).toByteArray(Charsets.UTF_8).size.toLong()
                text = text.substring(nl + 1)
            }
        }
        return Slice(text, from, size, size, skipped)
    }

    fun statusText(status: Status, exitCode: Int?, reason: String?): String = when (status) {
        Status.RUNNING -> "running"
        Status.EXITED -> "exited with code " + (exitCode ?: 0)
        Status.KILLED -> "stopped" + (if (reason.isNullOrEmpty()) "" else " ($reason)")
        Status.TIMED_OUT -> "stopped at its time limit"
    }

    fun age(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }

    fun oneLine(command: String, max: Int): String {
        val flat = command.replace('\n', ' ').trim()
        return if (flat.length > max) flat.substring(0, max) + "…" else flat
    }
}

/**
 * [T-coding-m14-jobs] Long-running commands that keep going while the agent
 * continues: a dev server, a watcher, a long build.
 *
 * How a job runs: the same [ExecutionCoordinator.execute] every `shell_execute`
 * call uses (one PRoot process per command, its own process group, the
 * coordinator's timeout and whole-tree kill), started from a process-wide
 * coroutine scope instead of from the tool call. Each job gets its own
 * dispatch id (`<session>~job-N`), so the chat's Stop button, which stops the
 * commands of the conversation's own id, does not take the jobs with it; a job
 * ends by itself, at its time limit, by "kill", when its log passes
 * [ShellJobRules.MAX_LOG_BYTES], or when the conversation is closed
 * ([killSession]). Output goes to a file in the conversation's offloads
 * directory, never through app memory.
 *
 * What does NOT survive: the registry is in memory and the processes are
 * children of the app. When Android kills the app process the jobs die with
 * it and the list is empty on the next start; the log files stay.
 */
object ShellJobs {
    const val PREFS = "shell_jobs"
    const val KEY_ENABLED = "jobs.enabled"
    private const val TAG = "ShellJobs"

    class Job internal constructor(
        val id: String,
        val sessionId: String,
        val fsSessionId: String,
        val dispatchId: String,
        val command: String,
        val title: String,
        val dir: String,
        val logFile: File,
        val logGuestPath: String,
        val timeoutSeconds: Int,
        val startedAt: Long,
    ) {
        @Volatile var status: ShellJobRules.Status = ShellJobRules.Status.RUNNING
            internal set
        @Volatile var exitCode: Int? = null
            internal set
        @Volatile var endedAt: Long = 0L
            internal set
        @Volatile var killReason: String? = null
            internal set
        @Volatile internal var killRequested: Boolean = false
        /** Byte offset up to which the model has read the log. */
        @Volatile var readCursor: Long = 0L
            internal set
        /** Set once the model has been told that the job ended. */
        @Volatile internal var endReported: Boolean = false

        val isRunning: Boolean get() = status == ShellJobRules.Status.RUNNING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, MutableList<Job>>()
    private val counters = ConcurrentHashMap<String, AtomicInteger>()

    private val _version = MutableStateFlow(0)

    /** Bumped when a job starts, ends or is removed, so the chip re-reads. */
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun bump() {
        _version.value = _version.value + 1
    }

    fun isEnabled(context: Context): Boolean = try {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    } catch (_: Exception) {
        true
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, enabled).apply()
        } catch (_: Exception) {
        }
    }

    fun list(sessionId: String): List<Job> = synchronized(jobs) { jobs[sessionId]?.toList() ?: emptyList() }

    fun find(sessionId: String, jobId: String): Job? = list(sessionId).firstOrNull { it.id == jobId.trim() }

    fun runningCount(sessionId: String): Int = list(sessionId).count { it.isRunning }

    private fun runningTotal(): Int = synchronized(jobs) { jobs.values.sumOf { l -> l.count { it.isRunning } } }

    /** Starts [command] in the background. Returns the job, or the refusal text. */
    fun start(
        context: Context,
        sessionId: String,
        fsSessionId: String,
        command: String,
        title: String,
        dir: String,
        timeoutSeconds: Int,
    ): Pair<Job?, String?> {
        val job: Job
        synchronized(jobs) {
            ShellJobRules.startRefusal(
                jobs[sessionId]?.count { it.isRunning } ?: 0,
                jobs.values.sumOf { l -> l.count { it.isRunning } },
            )?.let { return null to it }
            val n = counters.getOrPut(sessionId) { AtomicInteger(0) }.incrementAndGet()
            val id = "job-$n"
            val hostDir = File(context.applicationContext.filesDir, "minis-sessions/$fsSessionId/offloads/jobs")
            val fileName = id + "-" + System.currentTimeMillis() + ".log"
            try {
                hostDir.mkdirs()
                File(hostDir, fileName).writeText("")
            } catch (e: Exception) {
                return null to "Error: could not create the job's log file. Nothing was started."
            }
            job = Job(
                id = id,
                sessionId = sessionId,
                fsSessionId = fsSessionId,
                dispatchId = "$sessionId~$id",
                command = command,
                title = title,
                dir = dir,
                logFile = File(hostDir, fileName),
                logGuestPath = "/var/minis/offloads/jobs/$fileName",
                timeoutSeconds = ShellJobRules.clampTimeout(timeoutSeconds),
                startedAt = System.currentTimeMillis(),
            )
            val list = jobs.getOrPut(sessionId) { ArrayList() }
            list.add(job)
            // Keep the list short: drop the oldest finished ones.
            while (list.size > ShellJobRules.MAX_KEPT_PER_SESSION) {
                val oldest = list.firstOrNull { !it.isRunning } ?: break
                list.remove(oldest)
            }
        }
        bump()
        scope.launch {
            val script = ShellJobRules.wrap(job.command, job.dir, job.logGuestPath, job.sessionId)
            var code = -1
            try {
                code = ExecutionCoordinator.execute(
                    sessionId = job.dispatchId,
                    command = script,
                    timeout = job.timeoutSeconds * 1000L,
                    fsSessionId = job.fsSessionId,
                ).exitCode
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "[jobs] ${job.id} failed to run: ${t.javaClass.simpleName}")
            } finally {
                job.exitCode = code
                job.endedAt = System.currentTimeMillis()
                job.status = when {
                    job.killRequested -> ShellJobRules.Status.KILLED
                    code == 124 -> ShellJobRules.Status.TIMED_OUT
                    else -> ShellJobRules.Status.EXITED
                }
                // Drops the coordinator's per-id bookkeeping for this job.
                runCatching { ExecutionCoordinator.sessionDidTerminate(job.dispatchId) }
                AppLogger.info(TAG, "[jobs] ${job.id} ended status=${job.status} exit=$code ms=${job.endedAt - job.startedAt}")
                bump()
            }
        }
        scope.launch {
            while (job.isRunning) {
                delay(3_000)
                if (job.isRunning && job.logFile.length() > ShellJobRules.MAX_LOG_BYTES) {
                    kill(job, "its log passed ${ShellJobRules.MAX_LOG_BYTES / (1024 * 1024)} MB")
                    break
                }
            }
        }
        AppLogger.info(TAG, "[jobs] ${job.id} started timeout=${job.timeoutSeconds}s")
        return job to null
    }

    fun kill(job: Job, reason: String?) {
        if (!job.isRunning) return
        job.killRequested = true
        job.killReason = reason
        runCatching { ExecutionCoordinator.stopCurrentCommand(job.dispatchId) }
    }

    /** Stops every job of [sessionId]: the conversation was closed. */
    fun killSession(sessionId: String) {
        if (sessionId.isEmpty()) return
        val all = list(sessionId)
        if (all.isEmpty()) return
        all.forEach { kill(it, "the conversation was closed") }
        synchronized(jobs) { jobs.remove(sessionId) }
        bump()
    }

    /** Removes a finished job from the list (its log file stays). */
    fun dismiss(sessionId: String, jobId: String) {
        synchronized(jobs) { jobs[sessionId]?.removeAll { it.id == jobId && !it.isRunning } }
        bump()
    }

    /**
     * One line per job that ended since the model was last told, to append to
     * whatever tool result goes out next. Empty in the normal case.
     */
    fun takeEndNotes(sessionId: String): String {
        val ended = list(sessionId).filter { !it.isRunning && !it.endReported }
        if (ended.isEmpty()) return ""
        val sb = StringBuilder()
        for (job in ended) {
            job.endReported = true
            sb.append("\n[Background ").append(job.id).append(" (").append(ShellJobRules.oneLine(job.title.ifEmpty { job.command }, 60))
                .append(") ").append(ShellJobRules.statusText(job.status, job.exitCode, job.killReason))
                .append(". Read its output with shell_job action \"output\".]")
        }
        return sb.toString()
    }
}
