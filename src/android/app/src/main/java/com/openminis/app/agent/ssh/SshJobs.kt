package com.openminis.app.agent.ssh

import android.content.Context
import com.openminis.app.agent.SecretRedactor
import org.json.JSONArray
import org.json.JSONObject

/**
 * Detached jobs on an SSH host, ported from dsh-ssh (`ssh_job_*`) and
 * hardened after the 49171 audit (S-C2, S-C6, S-C7, S-C8, S-T3, S-N2..N4).
 *
 * A job lives on the remote in `~/.minis-ssh/jobs/<id>/` (`cmd.sh`, `run.sh`,
 * `log`, `pid`, `exit`, `marker`, `heartbeat`), mode 0700/0600 under
 * `umask 077`, and is started detached in its own session when the host has
 * `setsid` (else perl/python `setsid`, else plain `nohup` with a
 * process-tree kill), so it survives the SSH connection, the conversation
 * and the app being killed. The command runs under bash when the host has
 * it, else sh. The log is rotated by the runner's heartbeat loop
 * (copy-truncate past [LOG_MAX_BYTES], keeping the tail; the writer's file
 * offset can leave a sparse hole, so disk use stays bounded even though
 * the apparent size may not shrink).
 *
 * Identity, not just a pid: the runner writes `marker` (pid, start epoch,
 * job id) and touches `heartbeat` every few seconds. Probe/kill verify the
 * pid still belongs to this job's `run.sh` via `/proc/<pid>/cmdline` or
 * `ps -o args=`; without either, a fresh heartbeat is the proof. A pid
 * that cannot be verified is never killed and never reported running —
 * a recycled pid must not be signalled (S-C8). Kill waits and verifies
 * the leader (and its group/tree) is actually dead before reporting
 * `killed`; a job that survives the signal is reported still running
 * (S-C7).
 *
 * The phone keeps only the record ([Job]) in prefs `ssh_jobs`, written
 * BEFORE the launch (status PENDING) so a timeout/cancel/app-kill after
 * the remote started the job still leaves a record with the job id
 * (S-T3). Records carry the owning conversation id; listing defaults to
 * the current conversation (S-C2).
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

    /** Log rotation threshold/kept tail on the remote (see class note). */
    const val LOG_MAX_BYTES = 16_777_216
    const val LOG_KEEP_BYTES = 4_194_304

    // No literal braces: Android's ICU regex engine rejects a bare `}`.
    private val ID_REGEX = Regex("^job-[a-z0-9]+$")
    private val IPV4 = Regex("\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}\\b")
    private val USER_AT_HOST = Regex("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+(?::[0-9]{1,5})?\\b")
    private val URL_HOST = Regex("://[^/\\s:@]+(?::[0-9]{1,5})?")

    fun isJobId(id: String): Boolean = id.length in 12..24 && ID_REGEX.matches(id)

    fun newJobId(random: String): String =
        "job-" + random.lowercase().filter { it.isLetterOrDigit() }.take(12).padEnd(8, '0')

    enum class Status { PENDING, RUNNING, FINISHED, KILLED, DEAD, MISSING, UNKNOWN }

    /** Statuses that may still have a live process behind them. */
    fun isLive(status: Status): Boolean =
        status == Status.PENDING || status == Status.RUNNING || status == Status.UNKNOWN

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
        /** Conversation that started the job; empty for legacy records. */
        val sessionId: String = "",
    )

    // ------------------------------------------------------------------ pure

    /** What a probe of the remote job directory said. */
    data class Probe(val state: Status, val exitCode: Int? = null, val pid: Int = 0)

    private fun dirOf(id: String): String = "\"\$HOME/$REMOTE_DIR/$id\""

    /**
     * Shared shell identity check. Expects `$D` and `$ID` set.
     * `minis_identity PID`: 0 = verified this job's runner, 1 = dead or a
     * different process (recycled pid), 2 = alive but cannot verify.
     */
    private const val IDENTITY_FN: String =
        "minis_identity() {\n" +
            "  _p=\"\$1\"\n" +
            "  case \"\$_p\" in ''|*[!0-9]*) return 1;; esac\n" +
            "  kill -0 \"\$_p\" 2>/dev/null || return 1\n" +
            "  if [ -r \"/proc/\$_p/cmdline\" ]; then\n" +
            "    if tr '\\0' ' ' < \"/proc/\$_p/cmdline\" | grep -q \"\$ID/run.sh\"; then return 0; else return 1; fi\n" +
            "  fi\n" +
            "  if command -v ps >/dev/null 2>&1; then\n" +
            "    _a=\$(ps -p \"\$_p\" -o args= 2>/dev/null)\n" +
            "    case \"\$_a\" in *\"\$ID/run.sh\"*) return 0;; '') ;; *) return 1;; esac\n" +
            "  fi\n" +
            "  if [ -f \"\$D/heartbeat\" ]; then\n" +
            "    _now=\$(date +%s 2>/dev/null)\n" +
            "    _mt=\$(stat -c %Y \"\$D/heartbeat\" 2>/dev/null || stat -f %m \"\$D/heartbeat\" 2>/dev/null)\n" +
            "    case \"\$_now\$_mt\" in ''|*[!0-9]*) return 2;; esac\n" +
            "    _age=\$((_now - _mt))\n" +
            "    if [ \"\$_age\" -ge -5 ] && [ \"\$_age\" -le 20 ]; then return 0; else return 1; fi\n" +
            "  fi\n" +
            "  return 2\n" +
            "}\n"

    /** Descendant pids of $1 from a `ps` snapshot (for hosts without setsid). */
    private const val TREE_FN: String =
        "minis_tree() {\n" +
            "  ps -axo pid=,ppid= 2>/dev/null | awk -v root=\"\$1\" '\n" +
            "    { pp[\$1]=\$2; all[++n]=\$1 }\n" +
            "    END { frontier=root; seen[root]=1;\n" +
            "      for (depth=0; depth<32; depth++) { nextf=\"\";\n" +
            "        for (i=1; i<=n; i++) { p=all[i];\n" +
            "          if (!(p in seen) && index(\" \" frontier \" \", \" \" pp[p] \" \") > 0) {\n" +
            "            seen[p]=1; print p; nextf=nextf \" \" p } }\n" +
            "        if (nextf == \"\") break; frontier=substr(nextf, 2) } }'\n" +
            "}\n"

    /**
     * Any process whose command line names this job's directory — the
     * runner, the command, or a child that outlived the leader (a command
     * that traps TERM while run.sh dies). The bracket trick keeps the
     * grep process itself from matching its own pattern.
     */
    private const val JOBPROC_FN: String =
        "minis_job_pids() {\n" +
            "  _f=\$(printf '%.1s' \"\$ID\"); _r=\${ID#?}\n" +
            "  ps -axo pid=,args= 2>/dev/null | grep \"[\$_f]\$_r/\" | awk '{print \$1}'\n" +
            "}\n" +
            "minis_job_alive() { [ -n \"\$(minis_job_pids)\" ]; }\n"

    /**
     * The remote script that writes and detaches a job, then prints
     * `state=started pid=N` (exit 0) or `state=start-failed` (exit 1).
     * [command] and the runner travel base64-encoded inside the script, so
     * nothing the model wrote is parsed by any shell on the way in. [cwd]
     * is an already-validated absolute or `~/…` path, or empty.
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
            "umask 077\n" +
            "D=${dirOf(id)}\n" +
            "echo \$\$ > \"\$D/pid\"\n" +
            "printf '%s %s %s\\n' \"\$\$\" \"\$(date +%s 2>/dev/null)\" \"$id\" > \"\$D/marker\"\n" +
            "touch \"\$D/heartbeat\"\n" +
            "chmod 600 \"\$D/pid\" \"\$D/marker\" \"\$D/heartbeat\" 2>/dev/null\n" +
            "( _r=0; while :; do sleep 5; touch \"\$D/heartbeat\" 2>/dev/null || exit 0; " +
            "_r=\$((_r + 1)); if [ \$((_r % 6)) -eq 0 ]; then " +
            "_s=\$(wc -c < \"\$D/log\" 2>/dev/null | tr -d ' '); " +
            "case \"\$_s\" in ''|*[!0-9]*) _s=0;; esac; " +
            "if [ \"\$_s\" -gt $LOG_MAX_BYTES ]; then " +
            "tail -c $LOG_KEEP_BYTES \"\$D/log\" > \"\$D/log.tmp\" 2>/dev/null && cat \"\$D/log.tmp\" > \"\$D/log\"; " +
            "rm -f \"\$D/log.tmp\"; chmod 600 \"\$D/log\" 2>/dev/null; fi; fi; done ) &\n" +
            "_hb=\$!\n" +
            "if command -v bash >/dev/null 2>&1; then bash \"\$D/cmd.sh\" > \"\$D/log\" 2>&1; " +
            "else sh \"\$D/cmd.sh\" > \"\$D/log\" 2>&1; fi\n" +
            "_code=\$?\n" +
            "kill \"\$_hb\" 2>/dev/null\n" +
            "chmod 600 \"\$D/log\" 2>/dev/null\n" +
            "echo \"\$_code\" > \"\$D/exit\"\n" +
            "chmod 600 \"\$D/exit\" 2>/dev/null\n" +
            "exit \"\$_code\"\n"
        return "umask 077\n" +
            "D=${dirOf(id)}\n" +
            "ID=$id\n" +
            IDENTITY_FN +
            "mkdir -p \"\$HOME/.minis-ssh/jobs\" || exit 1\n" +
            "chmod 700 \"\$HOME/.minis-ssh\" \"\$HOME/.minis-ssh/jobs\" 2>/dev/null\n" +
            "mkdir -p \"\$D\" || exit 1\n" +
            "chmod 700 \"\$D\" || exit 1\n" +
            "printf %s " + SshCommand.q(SshCommand.b64(cmdScript)) + " | base64 -d > \"\$D/cmd.sh\" || exit 1\n" +
            "printf %s " + SshCommand.q(SshCommand.b64(runScript)) + " | base64 -d > \"\$D/run.sh\" || exit 1\n" +
            ": > \"\$D/log\"\n" +
            "rm -f \"\$D/pid\" \"\$D/exit\" \"\$D/marker\" \"\$D/heartbeat\"\n" +
            "chmod 600 \"\$D/cmd.sh\" \"\$D/run.sh\" \"\$D/log\" || exit 1\n" +
            "if command -v setsid >/dev/null 2>&1; then\n" +
            "  setsid nohup sh \"\$D/run.sh\" >/dev/null 2>&1 </dev/null &\n" +
            "elif command -v perl >/dev/null 2>&1; then\n" +
            "  nohup perl -MPOSIX -e 'POSIX::setsid(); exec \"sh\", \$ARGV[0] or exit 127' \"\$D/run.sh\" >/dev/null 2>&1 </dev/null &\n" +
            "elif command -v python3 >/dev/null 2>&1; then\n" +
            "  nohup python3 -c 'import os,sys; os.setsid(); os.execvp(\"sh\", [\"sh\", sys.argv[1]])' \"\$D/run.sh\" >/dev/null 2>&1 </dev/null &\n" +
            "elif command -v python >/dev/null 2>&1; then\n" +
            "  nohup python -c 'import os,sys; os.setsid(); os.execvp(\"sh\", [\"sh\", sys.argv[1]])' \"\$D/run.sh\" >/dev/null 2>&1 </dev/null &\n" +
            "else\n" +
            "  nohup sh \"\$D/run.sh\" >/dev/null 2>&1 </dev/null &\n" +
            "fi\n" +
            "_i=0; while [ \$_i -lt 25 ]; do [ -s \"\$D/pid\" ] && break; _i=\$((_i + 1)); sleep 0.2 2>/dev/null || sleep 1; done\n" +
            "PID=\$(cat \"\$D/pid\" 2>/dev/null)\n" +
            "case \"\$PID\" in ''|*[!0-9]*) echo \"state=start-failed pid=0\"; exit 1;; esac\n" +
            "if minis_identity \"\$PID\"; then echo \"state=started pid=\$PID\"; exit 0; fi\n" +
            "if [ -f \"\$D/exit\" ]; then echo \"state=started pid=\$PID\"; exit 0; fi\n" +
            "echo \"state=start-failed pid=\$PID\"; exit 1\n"
    }

    /** The `state=…` line a job script printed last, or "" (banner-proof). */
    fun stateLine(output: String): String =
        output.lines().map { it.trim() }.lastOrNull { it.startsWith("state=") }.orEmpty()

    /** The pid from a `state=started pid=N` line, or 0. */
    fun parsePid(output: String): Int {
        for (token in stateLine(output).split(Regex("\\s+"))) {
            if (token.startsWith("pid=")) {
                return token.substring(4).toIntOrNull()?.takeIf { it > 0 } ?: 0
            }
        }
        return 0
    }

    fun probeScript(id: String): String {
        require(isJobId(id)) { "bad job id" }
        return "D=${dirOf(id)}\n" +
            "ID=$id\n" +
            IDENTITY_FN +
            JOBPROC_FN +
            "if [ -f \"\$D/exit\" ]; then\n" +
            "  _c=\$(cat \"\$D/exit\" 2>/dev/null); case \"\$_c\" in ''|*[!0-9-]*) _c=;; esac\n" +
            "  echo \"state=finished exit=\$_c\"\n" +
            "elif [ -f \"\$D/pid\" ]; then\n" +
            "  PID=\$(cat \"\$D/pid\" 2>/dev/null)\n" +
            "  minis_identity \"\$PID\"; _rc=\$?\n" +
            "  if [ \$_rc -eq 0 ]; then echo \"state=running pid=\$PID\"\n" +
            "  elif minis_job_alive; then echo \"state=running pid=\$PID\"\n" +
            "  elif [ \$_rc -eq 2 ]; then echo \"state=unknown pid=\$PID\"\n" +
            "  else echo \"state=dead pid=\$PID\"; fi\n" +
            "elif [ -d \"\$D\" ]; then echo \"state=dead\"\n" +
            "else echo \"state=missing\"; fi\n"
    }

    fun parseProbe(output: String): Probe {
        var state = Status.UNKNOWN
        var exit: Int? = null
        var pid = 0
        for (token in stateLine(output).split(Regex("\\s+"))) {
            when {
                token == "state=finished" -> state = Status.FINISHED
                token == "state=running" -> state = Status.RUNNING
                token == "state=dead" -> state = Status.DEAD
                token == "state=missing" -> state = Status.MISSING
                token == "state=unknown" -> state = Status.UNKNOWN
                token.startsWith("exit=") -> exit = token.substring(5).toIntOrNull()
                token.startsWith("pid=") -> pid = token.substring(4).toIntOrNull() ?: 0
            }
        }
        return Probe(state, exit, pid)
    }

    fun logsScript(id: String, lines: Int): String {
        require(isJobId(id)) { "bad job id" }
        val n = lines.coerceIn(1, 2000)
        // Byte cap after the line cap: one huge line must not flood the
        // connection before the app-side output cap applies (S-T12).
        return "D=${dirOf(id)}\n" +
            "tail -n $n \"\$D/log\" 2>/dev/null | tail -c 262144 || echo \"(no log yet)\"\n"
    }

    /**
     * Kill the job's whole process group (or its process tree when the
     * runner is not a group leader), after the identity check, then WAIT
     * and verify death. Prints `state=killed` only when verified dead;
     * `state=still-running` when the signal did not stop it,
     * `state=marker-mismatch` for a recycled pid, `state=unverified` when
     * identity cannot be proven (nothing is signalled then).
     */
    fun killScript(id: String, signal: String): String {
        require(isJobId(id)) { "bad job id" }
        val sig = if (signal.uppercase() in listOf("TERM", "KILL", "INT")) signal.uppercase() else "TERM"
        return "D=${dirOf(id)}\n" +
            "ID=$id\n" +
            IDENTITY_FN +
            TREE_FN +
            JOBPROC_FN +
            "[ -f \"\$D/exit\" ] && { echo \"state=finished\"; exit 0; }\n" +
            "PID=\$(cat \"\$D/pid\" 2>/dev/null)\n" +
            "case \"\$PID\" in ''|*[!0-9]*) echo \"state=no-pid\"; exit 0;; esac\n" +
            "minis_identity \"\$PID\"; _rc=\$?\n" +
            "if [ \$_rc -ne 0 ] && minis_job_alive; then\n" +
            "  # Leader gone (or pid recycled) but the job's own processes\n" +
            "  # remain: their command lines name this job, so signalling\n" +
            "  # exactly those pids is identity-checked.\n" +
            "  for _p in \$(minis_job_pids); do kill -$sig \"\$_p\" 2>/dev/null; done\n" +
            "  _i=0; while [ \$_i -lt 25 ] && minis_job_alive; do _i=\$((_i + 1)); sleep 0.2 2>/dev/null || sleep 1; done\n" +
            "  if minis_job_alive; then echo \"state=still-running pid=\$PID signal=$sig\"\n" +
            "  else echo \"state=killed pid=\$PID signal=$sig\"; fi\n" +
            "  exit 0\n" +
            "fi\n" +
            "if [ \$_rc -eq 2 ]; then echo \"state=unverified pid=\$PID\"; exit 0; fi\n" +
            "if [ \$_rc -ne 0 ]; then\n" +
            "  if kill -0 \"\$PID\" 2>/dev/null; then echo \"state=marker-mismatch pid=\$PID\"\n" +
            "  else echo \"state=not-running pid=\$PID\"; fi\n" +
            "  exit 0\n" +
            "fi\n" +
            "TREE=\$(minis_tree \"\$PID\")\n" +
            "PGID=\$(ps -o pgid= -p \"\$PID\" 2>/dev/null | tr -d ' ')\n" +
            "if [ \"\$PGID\" = \"\$PID\" ]; then\n" +
            "  kill -$sig -\"\$PID\" 2>/dev/null\n" +
            "else\n" +
            "  for _p in \$TREE; do kill -$sig \"\$_p\" 2>/dev/null; done\n" +
            "  kill -$sig \"\$PID\" 2>/dev/null\n" +
            "fi\n" +
            "_i=0; while [ \$_i -lt 25 ]; do\n" +
            "  _alive=0\n" +
            "  kill -0 \"\$PID\" 2>/dev/null && _alive=1\n" +
            "  if [ \"\$PGID\" = \"\$PID\" ]; then kill -0 -\"\$PID\" 2>/dev/null && _alive=1; fi\n" +
            "  for _p in \$TREE; do kill -0 \"\$_p\" 2>/dev/null && _alive=1; done\n" +
            "  minis_job_alive && _alive=1\n" +
            "  [ \$_alive -eq 0 ] && break\n" +
            "  _i=\$((_i + 1)); sleep 0.2 2>/dev/null || sleep 1\n" +
            "done\n" +
            "if [ \"\$_alive\" -eq 0 ]; then echo \"state=killed pid=\$PID signal=$sig\"\n" +
            "else echo \"state=still-running pid=\$PID signal=$sig\"; fi\n"
    }

    /** The `state=…` word of a kill/remove script's output, or "unknown". */
    fun parseKillState(output: String): String {
        for (token in stateLine(output).split(Regex("\\s+"))) {
            if (token.startsWith("state=")) return token.substring(6)
        }
        return "unknown"
    }

    /**
     * Remove a finished job's remote directory. Refuses (exit 3/4, nothing
     * removed) while the job is verified running or its pid cannot be
     * verified, unless [force]. Guarded to the jobs tree.
     */
    fun removeScript(id: String, force: Boolean = false): String {
        require(isJobId(id)) { "bad job id" }
        val guard = if (force) {
            ""
        } else {
            "if [ ! -f \"\$D/exit\" ] && [ -f \"\$D/pid\" ]; then\n" +
                "  PID=\$(cat \"\$D/pid\" 2>/dev/null)\n" +
                "  minis_identity \"\$PID\"; _rc=\$?\n" +
                "  if [ \$_rc -eq 0 ] || minis_job_alive; then echo \"state=still-running pid=\$PID\"; exit 3; fi\n" +
                "  if [ \$_rc -eq 2 ]; then echo \"state=unverified pid=\$PID\"; exit 4; fi\n" +
                "fi\n"
        }
        return "D=${dirOf(id)}\n" +
            "ID=$id\n" +
            IDENTITY_FN +
            JOBPROC_FN +
            guard +
            "case \"\$D\" in */$REMOTE_DIR/job-*) rm -rf -- \"\$D\" ;; *) exit 1 ;; esac\n" +
            "if [ -d \"\$D\" ]; then echo \"state=remove-failed\"; exit 1; fi\n" +
            "echo \"state=removed\"\n"
    }

    /**
     * Which records `ssh_job_clear` should attempt: terminal jobs and
     * orphans whose host was deleted. A record that may still be running
     * on a known host is kept; the caller tells the model to check its
     * status first. Attempting is not dropping: the caller only removes a
     * record once its remote directory is gone, or with explicit force.
     */
    fun clearable(jobs: List<Job>, existingHostIds: Set<String>): Pair<List<Job>, List<Job>> =
        jobs.partition { job ->
            job.hostId !in existingHostIds || !isLive(job.status)
        }

    fun statusText(job: Job): String = when (job.status) {
        Status.PENDING -> "starting (launch not confirmed yet — check ssh_job_status)"
        Status.RUNNING -> "running" + if (job.pid > 0) " (pid ${job.pid})" else ""
        Status.FINISHED -> "finished" + (job.exitCode?.let { " (exit $it)" } ?: "")
        Status.KILLED -> "killed"
        Status.DEAD -> "dead (no exit file, process gone — the host may have rebooted)"
        Status.MISSING -> "missing (job directory gone on the host)"
        Status.UNKNOWN -> "unknown (could not verify the process — check ssh_job_status)"
    }

    /** Label as stored/shown: one line, no control/bidi spoofing (S-N7). */
    fun sanitizeLabel(label: String): String =
        SshProfileRules.cleanDisplayText(label).take(LABEL_MAX)

    /**
     * Command as stored in the record: head AND tail within [COMMAND_MAX],
     * so the record does not hide what ran at the end (S-T9).
     */
    fun storedCommand(command: String): String {
        val trimmed = command.trim()
        if (trimmed.length <= COMMAND_MAX) return trimmed
        val head = COMMAND_MAX * 3 / 5
        val tail = COMMAND_MAX - head - 40
        return trimmed.take(head) +
            "\n… (${trimmed.length - head - tail} more characters) …\n" +
            trimmed.takeLast(tail)
    }

    /**
     * [text] safe to show the model in a job listing: secret-shaped spans
     * masked, addresses replaced, control/bidi characters removed (S-C2).
     */
    fun redactForDescribe(text: String): String {
        var out = SecretRedactor.redact(text).text
        out = URL_HOST.replace(out, "://[address]")
        out = USER_AT_HOST.replace(out, "[address]")
        out = IPV4.replace(out, "[address]")
        return SshProfileRules.cleanDisplayText(out)
    }

    fun describe(job: Job, orphan: Boolean): String = buildString {
        append(job.id).append("  ").append(statusText(job))
        append("  on \"").append(redactForDescribe(job.hostName)).append('"')
        if (orphan) append(" (host deleted)")
        val label = sanitizeLabel(job.label)
        if (label.isNotEmpty()) append("  ").append(redactForDescribe(label))
        if (job.cwd.isNotEmpty()) append("\n    cwd ").append(redactForDescribe(job.cwd))
        val command = redactForDescribe(job.command.replace('\n', ' '))
        val snippet = if (command.length <= 160) {
            command
        } else {
            command.take(100) + " … " + command.takeLast(50)
        }
        if (snippet.isNotEmpty()) append("\n    ").append(snippet)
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
        .put("sessionId", job.sessionId)

    fun fromJson(o: JSONObject): Job? {
        // A legacy/corrupt id is dropped, never spliced into a script and
        // never a crash (S-N8).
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
            hostName = SshProfileRules.cleanDisplayText(o.optString("hostName", "")),
            label = sanitizeLabel(o.optString("label", "")),
            command = o.optString("command", "").take(COMMAND_MAX),
            cwd = o.optString("cwd", ""),
            pid = o.optInt("pid", 0),
            status = status,
            exitCode = if (o.isNull("exitCode")) null else o.optInt("exitCode"),
            startedAt = o.optLong("startedAt", 0L),
            finishedAt = o.optLong("finishedAt", 0L),
            sessionId = o.optString("sessionId", ""),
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

    /**
     * Keep at most [MAX_RECORDS] by dropping the oldest TERMINAL records.
     * A record that may still be running is never dropped to fit the cap —
     * if live records alone exceed it, the cap is exceeded instead, so a
     * running job always stays reachable for status/kill (S-N4).
     */
    fun capped(jobs: List<Job>): List<Job> {
        if (jobs.size <= MAX_RECORDS) return jobs
        val sorted = jobs.sortedBy { it.startedAt }
        var excess = jobs.size - MAX_RECORDS
        val drop = HashSet<String>()
        for (j in sorted) {
            if (excess <= 0) break
            if (!isLive(j.status)) {
                drop.add(j.id)
                excess--
            }
        }
        return sorted.filter { it.id !in drop }
    }

    // ----------------------------------------------------------------- store

    private const val PREFS = "ssh_jobs"
    private const val KEY_JOBS = "jobs"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun list(context: Context): List<Job> =
        decode(prefs(context).getString(KEY_JOBS, null)).sortedByDescending { it.startedAt }

    /**
     * The job named by [id]: exact, or a unique prefix of at least
     * [minPrefixLength] characters. Kill/clear pass the full id length so
     * only an exact id matches (S-N3).
     */
    fun findIn(jobs: List<Job>, id: String, minPrefixLength: Int = 10): Job? {
        val wanted = id.trim()
        if (wanted.isEmpty()) return null
        jobs.firstOrNull { it.id == wanted }?.let { return it }
        if (wanted.length < minPrefixLength) return null
        return jobs.filter { it.id.startsWith(wanted) }.singleOrNull()
    }

    @Synchronized
    fun find(context: Context, id: String, exactOnly: Boolean = false): Job? =
        findIn(list(context), id, if (exactOnly) Int.MAX_VALUE else 10)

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

    /** Jobs recorded for one host (cascade/delete reporting). */
    @Synchronized
    fun forHost(context: Context, hostId: String): List<Job> =
        list(context).filter { it.hostId == hostId }

    /** Cascade of a host delete: its job records go with it. */
    @Synchronized
    fun removeForHost(context: Context, hostId: String): Int {
        val jobs = list(context)
        val kept = jobs.filter { it.hostId != hostId }
        write(context, kept)
        return jobs.size - kept.size
    }
}
