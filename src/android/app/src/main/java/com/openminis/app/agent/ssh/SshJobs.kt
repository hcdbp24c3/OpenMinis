package com.openminis.app.agent.ssh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Detached jobs on an SSH host, ported from dsh-ssh (`ssh_job_*`).
 *
 * A job lives on the remote in `~/.minis-ssh/jobs/<id>/` (`cmd.sh`, `run.sh`,
 * `log`, `pid`, `exit`) and is started with `setsid nohup`, so it survives
 * the SSH connection, the conversation and the app being killed — the whole
 * point of offloading a build to a server from a phone. The phone keeps only
 * the record ([Job]) in prefs `ssh_jobs`, so status/logs/kill keep working
 * after an app restart. `run.sh` is the setsid session leader, so its pid is
 * the process-group id and kill takes the whole group, after a
 * `/proc/<pid>/cmdline` marker check so a recycled pid is never killed.
 *
 * The scripts and their parsing are pure and unit-tested; the store is the
 * only Android-bound part. Job ids are generated here and re-validated
 * before being spliced into any script.
 */
object SshJobs {

    /** Remote directory (under $HOME) holding every job. */
    const val REMOTE_DIR = ".minis-ssh/jobs"

    const val MAX_RECORDS = 100
    const val COMMAND_MAX = 2000
    const val LABEL_MAX = 120

    // No literal braces: Android's ICU regex engine rejects a bare `}`.
    private val ID_REGEX = Regex("^job-[a-z0-9]+$")

    fun isJobId(id: String): Boolean = id.length in 12..24 && ID_REGEX.matches(id)

    fun newJobId(random: String): String =
        "job-" + random.lowercase().filter { it.isLetterOrDigit() }.take(12).padEnd(8, '0')

    enum class Status { RUNNING, FINISHED, KILLED, DEAD, MISSING, UNKNOWN }

    data class Job(
        val id: String,
        val hostId: String,
        /** Name snapshot, so an orphan record still says where it ran. */
        val hostName: String,
        val label: String = "",
        val command: String = "",
        val cwd: String = "",
        val pid: Int = 0,
        val status: Status = Status.RUNNING,
        val exitCode: Int? = null,
        val startedAt: Long = 0L,
        val finishedAt: Long = 0L,
    )

    // ------------------------------------------------------------------ pure

    /** What a probe of the remote job directory said. */
    data class Probe(val state: Status, val exitCode: Int? = null, val pid: Int = 0)

    private fun dirOf(id: String): String = "\"\$HOME/$REMOTE_DIR/$id\""

    /**
     * The remote script that writes and detaches a job, then prints its pid.
     * [command] and the runner travel base64-encoded inside the script, so
     * nothing the model wrote is parsed by any shell on the way in. [cwd] is
     * an already-validated absolute or `~/…` path, or empty for the home
     * directory / the profile default (the caller resolves it).
     */
    fun startScript(id: String, command: String, cwd: String): String {
        require(isJobId(id)) { "bad job id" }
        val cd = when {
            cwd.isEmpty() -> ""
            cwd == "~" -> "cd -- \"\$HOME\" || exit 127\n"
            cwd.startsWith("~/") -> "cd -- \"\$HOME\"/" + SshCommand.q(cwd.substring(2)) + " || exit 127\n"
            else -> "cd -- " + SshCommand.q(cwd) + " || exit 127\n"
        }
        val cmdScript = cd + command + "\n"
        val runScript = "#!/bin/sh\n" +
            "D=${dirOf(id)}\n" +
            "echo \$\$ > \"\$D/pid\"\n" +
            "sh \"\$D/cmd.sh\" > \"\$D/log\" 2>&1\n" +
            "echo \$? > \"\$D/exit\"\n"
        return "D=${dirOf(id)}\n" +
            "mkdir -p \"\$D\" || exit 1\n" +
            "printf %s " + SshCommand.q(SshCommand.b64(cmdScript)) + " | base64 -d > \"\$D/cmd.sh\" || exit 1\n" +
            "printf %s " + SshCommand.q(SshCommand.b64(runScript)) + " | base64 -d > \"\$D/run.sh\" || exit 1\n" +
            "if command -v setsid >/dev/null 2>&1; then setsid nohup sh \"\$D/run.sh\" >/dev/null 2>&1 </dev/null & " +
            "else nohup sh \"\$D/run.sh\" >/dev/null 2>&1 </dev/null & fi\n" +
            "for i in 1 2 3 4 5 6 7 8 9 10; do [ -s \"\$D/pid\" ] && break; sleep 0.2 2>/dev/null || sleep 1; done\n" +
            "cat \"\$D/pid\" 2>/dev/null || echo unknown\n"
    }

    /** The pid printed by [startScript], or 0 when it could not be read. */
    fun parsePid(output: String): Int =
        output.trim().split(Regex("\\s+")).lastOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: 0

    fun probeScript(id: String): String {
        require(isJobId(id)) { "bad job id" }
        return "D=${dirOf(id)}\n" +
            "if [ -f \"\$D/exit\" ]; then echo \"state=finished exit=\$(cat \"\$D/exit\")\"; " +
            "elif [ -f \"\$D/pid\" ] && kill -0 \"\$(cat \"\$D/pid\")\" 2>/dev/null; then echo \"state=running pid=\$(cat \"\$D/pid\")\"; " +
            "elif [ -d \"\$D\" ]; then echo \"state=dead\"; " +
            "else echo \"state=missing\"; fi\n"
    }

    fun parseProbe(output: String): Probe {
        var state = Status.UNKNOWN
        var exit: Int? = null
        var pid = 0
        for (token in output.trim().split(Regex("\\s+"))) {
            when {
                token == "state=finished" -> state = Status.FINISHED
                token == "state=running" -> state = Status.RUNNING
                token == "state=dead" -> state = Status.DEAD
                token == "state=missing" -> state = Status.MISSING
                token.startsWith("exit=") -> exit = token.substring(5).toIntOrNull()
                token.startsWith("pid=") -> pid = token.substring(4).toIntOrNull() ?: 0
            }
        }
        return Probe(state, exit, pid)
    }

    fun logsScript(id: String, lines: Int): String {
        require(isJobId(id)) { "bad job id" }
        val n = lines.coerceIn(1, 2000)
        return "D=${dirOf(id)}\n" +
            "tail -n $n \"\$D/log\" 2>/dev/null || echo \"(no log yet)\"\n"
    }

    /**
     * Kill the job's whole process group. The marker check reads
     * `/proc/<pid>/cmdline` for this job's own `run.sh`; on a remote without
     * /proc (macOS) the pid from the job's own pid file is trusted, as in
     * dsh-ssh. Prints `state=…`.
     */
    fun killScript(id: String, signal: String): String {
        require(isJobId(id)) { "bad job id" }
        val sig = if (signal.uppercase() in listOf("TERM", "KILL", "INT")) signal.uppercase() else "TERM"
        return "D=${dirOf(id)}\n" +
            "[ -f \"\$D/exit\" ] && { echo \"state=finished\"; exit 0; }\n" +
            "PID=\$(cat \"\$D/pid\" 2>/dev/null)\n" +
            "[ -n \"\$PID\" ] || { echo \"state=no-pid\"; exit 0; }\n" +
            "if [ -r \"/proc/\$PID/cmdline\" ]; then\n" +
            "  tr '\\0' ' ' < \"/proc/\$PID/cmdline\" | grep -q \"$id/run.sh\" || { echo \"state=marker-mismatch pid=\$PID\"; exit 0; }\n" +
            "fi\n" +
            "kill -$sig -\"\$PID\" 2>/dev/null || kill -$sig \"\$PID\" 2>/dev/null || { echo \"state=not-running pid=\$PID\"; exit 0; }\n" +
            "echo \"state=killed pid=\$PID signal=$sig\"\n"
    }

    /** The `state=…` word of a kill script's output, or "unknown". */
    fun parseKillState(output: String): String {
        for (token in output.trim().split(Regex("\\s+"))) {
            if (token.startsWith("state=")) return token.substring(6)
        }
        return "unknown"
    }

    /** Remove a finished job's remote directory. Guarded to the jobs tree. */
    fun removeScript(id: String): String {
        require(isJobId(id)) { "bad job id" }
        return "D=${dirOf(id)}\n" +
            "case \"\$D\" in */$REMOTE_DIR/job-*) rm -rf -- \"\$D\" ;; *) exit 1 ;; esac\n" +
            "echo removed\n"
    }

    /**
     * Which records `ssh_job_clear` may drop without probing: finished,
     * killed, dead and missing jobs, and orphans whose host was deleted
     * (records only — a process still running on a deleted host is not
     * killed). A record still believed running is kept; the caller tells the
     * model to check its status first.
     */
    fun clearable(jobs: List<Job>, existingHostIds: Set<String>): Pair<List<Job>, List<Job>> =
        jobs.partition { job ->
            job.hostId !in existingHostIds ||
                job.status == Status.FINISHED || job.status == Status.KILLED ||
                job.status == Status.DEAD || job.status == Status.MISSING
        }

    fun statusText(job: Job): String = when (job.status) {
        Status.RUNNING -> "running" + if (job.pid > 0) " (pid ${job.pid})" else ""
        Status.FINISHED -> "finished" + (job.exitCode?.let { " (exit $it)" } ?: "")
        Status.KILLED -> "killed"
        Status.DEAD -> "dead (no exit file, process gone — the host may have rebooted)"
        Status.MISSING -> "missing (job directory gone on the host)"
        Status.UNKNOWN -> "unknown (not checked yet)"
    }

    fun describe(job: Job, orphan: Boolean): String = buildString {
        append(job.id).append("  ").append(statusText(job))
        append("  on \"").append(job.hostName).append('"')
        if (orphan) append(" (host deleted)")
        if (job.label.isNotEmpty()) append("  ").append(job.label)
        if (job.cwd.isNotEmpty()) append("\n    cwd ").append(job.cwd)
        append("\n    ").append(job.command.replace('\n', ' ').take(160))
        append("\n    log ~/$REMOTE_DIR/").append(job.id).append("/log")
    }

    // ------------------------------------------------------------------ json

    fun toJson(job: Job): JSONObject = JSONObject()
        .put("id", job.id)
        .put("hostId", job.hostId)
        .put("hostName", job.hostName)
        .put("label", job.label)
        .put("command", job.command)
        .put("cwd", job.cwd)
        .put("pid", job.pid)
        .put("status", job.status.name)
        .put("exitCode", job.exitCode ?: JSONObject.NULL)
        .put("startedAt", job.startedAt)
        .put("finishedAt", job.finishedAt)

    fun fromJson(o: JSONObject): Job? {
        val id = o.optString("id", "")
        if (!isJobId(id)) return null
        val status = try {
            Status.valueOf(o.optString("status", "UNKNOWN"))
        } catch (_: Exception) {
            Status.UNKNOWN
        }
        return Job(
            id = id,
            hostId = o.optString("hostId", ""),
            hostName = o.optString("hostName", ""),
            label = o.optString("label", "").take(LABEL_MAX),
            command = o.optString("command", "").take(COMMAND_MAX),
            cwd = o.optString("cwd", ""),
            pid = o.optInt("pid", 0),
            status = status,
            exitCode = if (o.isNull("exitCode")) null else o.optInt("exitCode"),
            startedAt = o.optLong("startedAt", 0L),
            finishedAt = o.optLong("finishedAt", 0L),
        )
    }

    fun encode(jobs: List<Job>): String {
        val arr = JSONArray()
        for (j in jobs) arr.put(toJson(j))
        return arr.toString()
    }

    fun decode(raw: String?): List<Job> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<Job>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val j = fromJson(o) ?: continue
                if (out.none { it.id == j.id }) out.add(j)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Keep at most [MAX_RECORDS], dropping the oldest finished records first. */
    fun capped(jobs: List<Job>): List<Job> {
        if (jobs.size <= MAX_RECORDS) return jobs
        val sorted = jobs.sortedBy { it.startedAt }
        val droppable = sorted.filter { it.status != Status.RUNNING }
        var excess = jobs.size - MAX_RECORDS
        val drop = HashSet<String>()
        for (j in droppable) {
            if (excess <= 0) break
            drop.add(j.id)
            excess--
        }
        var kept = sorted.filter { it.id !in drop }
        if (kept.size > MAX_RECORDS) kept = kept.takeLast(MAX_RECORDS)
        return kept
    }

    // ----------------------------------------------------------------- store

    private const val PREFS = "ssh_jobs"
    private const val KEY_JOBS = "jobs"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun list(context: Context): List<Job> =
        decode(prefs(context).getString(KEY_JOBS, null)).sortedByDescending { it.startedAt }

    @Synchronized
    fun find(context: Context, id: String): Job? {
        val wanted = id.trim()
        val jobs = list(context)
        return jobs.firstOrNull { it.id == wanted }
            ?: jobs.filter { it.id.startsWith(wanted) }.singleOrNull()
    }

    @Synchronized
    private fun write(context: Context, jobs: List<Job>) {
        prefs(context).edit().putString(KEY_JOBS, encode(capped(jobs))).apply()
    }

    @Synchronized
    fun add(context: Context, job: Job) {
        write(context, list(context).filter { it.id != job.id } + job)
    }

    @Synchronized
    fun update(context: Context, job: Job) {
        write(context, list(context).map { if (it.id == job.id) job else it })
    }

    @Synchronized
    fun remove(context: Context, ids: Set<String>) {
        if (ids.isEmpty()) return
        write(context, list(context).filter { it.id !in ids })
    }

    /** Cascade of a host delete: its job records go with it (remote files stay). */
    @Synchronized
    fun removeForHost(context: Context, hostId: String): Int {
        val jobs = list(context)
        val kept = jobs.filter { it.hostId != hostId }
        write(context, kept)
        return jobs.size - kept.size
    }
}
