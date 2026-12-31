package com.openminis.app.agent

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * [T-coding-m14-verify] "You changed files and ran no check" - asked once, at
 * the moment the model is about to end its turn.
 *
 * The static coding prompt already says "prove it before you say it is done",
 * and a small model still ends a turn with "done" after two edits and no run.
 * A sentence in a long prompt is easy to skip; a reminder that arrives exactly
 * when the turn would end, naming the files, is not.
 *
 * Three parts:
 *  - [VerificationRules]: pure classification of one finished tool call as a
 *    change, a check, or neither.
 *  - [VerificationTracker]: pure per-turn state (what changed since the last
 *    check, and whether the reminder was already used this turn).
 *  - [VerificationReminder]: the per-conversation trackers, the on/off
 *    preference and the reminder text.
 *
 * Prompt cache: nothing here touches the system prompt or an earlier message.
 * The reminder is one new user-role row appended at the END of the history,
 * so the cached prefix of the request stays byte-identical.
 */
object VerificationRules {

    enum class Effect { NONE, CHANGE, CHECK }

    /** Marker used for a change made by a shell command (no single path to re-read). */
    const val SHELL_CHANGE = "(shell command)"

    private val CHECK_PROGRAMS: Set<String> = setOf(
        "pytest", "jest", "vitest", "mocha", "tox", "nox", "ctest", "phpunit", "rspec",
        "eslint", "ruff", "flake8", "pylint", "mypy", "pyright", "tsc", "shellcheck", "ktlint", "detekt",
        "gradle", "gradlew", "mvn", "mvnw", "make", "cmake", "ninja", "cargo", "javac", "kotlinc",
        "gcc", "g++", "cc", "clang", "rustc", "node", "deno", "bun", "python", "python3", "ruby", "php",
        "lua", "java", "dotnet", "swift", "npx",
    )

    /** `<program> <sub-command>` pairs that count as a check. */
    private val CHECK_SUBCOMMANDS: Map<String, Set<String>> = mapOf(
        "npm" to setOf("test", "run", "start", "exec", "t"),
        "yarn" to setOf("test", "run", "build", "lint", "start"),
        "pnpm" to setOf("test", "run", "build", "lint", "start", "exec"),
        "go" to setOf("test", "build", "vet", "run"),
        "git" to setOf("diff", "status", "show"),
        "sh" to emptySet(),
        "bash" to emptySet(),
        "ash" to emptySet(),
    )

    private val SED_IN_PLACE = Regex("(^|[\\s;&|(])sed\\s+(-[A-Za-z]*i|--in-place)")
    private val PERL_IN_PLACE = Regex("(^|[\\s;&|(])perl\\s+-[A-Za-z]*i")
    private val PATCH = Regex("(^|[\\s;&|(])(patch\\s|git\\s+apply(\\s|$))")
    private val REDIRECT = Regex("(?:^|(?<=\\s))>{1,2}\\s*([^\\s&|;<>]+)")
    private val TEE = Regex("(^|[\\s;&|(])tee\\s+(-a\\s+)?([^\\s&|;<>]+)")
    private val LOCAL_HTTP = Regex("(^|[\\s;&|(])(curl|wget)\\s[^\\n]*(localhost|127\\.0\\.0\\.1)")

    private fun words(command: String): List<List<String>> {
        // Split on the shell's command separators, then on whitespace. Quoting is
        // ignored on purpose: this only has to recognise a program name.
        val segments = command.split(Regex("[;&|\\n()]+"))
        val out = ArrayList<List<String>>()
        for (segment in segments) {
            val parts = segment.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.isNotEmpty()) out.add(parts)
        }
        return out
    }

    private fun programName(word: String): String = word.substringAfterLast('/').lowercase()

    /** True when [command] runs a test, a build, a lint, a script or the program itself. */
    fun looksLikeCheck(command: String): Boolean {
        if (command.isBlank()) return false
        if (LOCAL_HTTP.containsMatchIn(command)) return true
        for (segment in words(command)) {
            // Skip leading VAR=value words, wrappers such as `timeout 30`, and their flags.
            var i = 0
            while (i < segment.size && isSkippable(segment[i])) i++
            if (i >= segment.size) continue
            val first = segment[i]
            val program = programName(first)
            // ./script, ./gradlew, path/to/tool
            if (first.startsWith("./") && first.length > 2) return true
            if (program in CHECK_PROGRAMS) return true
            val subs = CHECK_SUBCOMMANDS[program]
            if (subs != null) {
                val next = segment.drop(i + 1).firstOrNull { !it.startsWith("-") }
                if (subs.isEmpty()) {
                    // sh / bash / ash followed by a script file (not `sh -c ...` alone).
                    if (next != null) return true
                } else if (next != null && next.lowercase() in subs) {
                    return true
                }
            }
        }
        return false
    }

    private val WRAPPERS: Set<String> = setOf("time", "env", "nice", "timeout", "sudo", "exec", "command", "nohup", "setsid")

    private fun isSkippable(word: String): Boolean {
        if (word.startsWith("-")) return true
        if (word.all { it.isDigit() }) return true
        if (programName(word) in WRAPPERS) return true
        val eq = word.indexOf('=')
        return eq > 0 && !word.startsWith("/") && !word.startsWith("./")
    }

    private fun isScratchTarget(target: String): Boolean {
        val t = target.trim('"', '\'')
        return t.startsWith("/dev/") || t.startsWith("/tmp/") || t.startsWith("&") || t.isEmpty()
    }

    /** True when [command] rewrites a file in a way an edit tool would have (conservative on purpose). */
    fun looksLikeFileChange(command: String): Boolean {
        if (command.isBlank()) return false
        if (SED_IN_PLACE.containsMatchIn(command) || PERL_IN_PLACE.containsMatchIn(command) || PATCH.containsMatchIn(command)) {
            return true
        }
        for (m in REDIRECT.findAll(command)) {
            if (!isScratchTarget(m.groupValues[1])) return true
        }
        for (m in TEE.findAll(command)) {
            if (!isScratchTarget(m.groupValues[3])) return true
        }
        return false
    }

    /** True when the tool result says the command never ran (refused, declined, cancelled, blocked). */
    fun wasNotRun(output: String): Boolean {
        val head = output.trimStart()
        return head.startsWith("Refused:") || head.startsWith("Error: the user declined") ||
            head.startsWith("Error: this command") || head.startsWith("[Cancelled]") ||
            head.startsWith("Not run:") || head.startsWith("Blocked by")
    }

    private fun stringArg(argsJson: String, key: String): String = try {
        JSONObject(argsJson).optString(key, "")
    } catch (_: Exception) {
        ""
    }

    /** The `path` argument of a file tool call, or "" when absent. */
    fun pathArg(argsJson: String): String = stringArg(argsJson, "path")

    /**
     * What one finished call means for the tracker. [pending] is what is
     * waiting for a check right now (used to recognise a re-read).
     */
    fun classify(toolName: String, argsJson: String, success: Boolean, output: String, pending: Set<String>): Effect {
        when (toolName) {
            "file_write", "file_edit", "apply_patch" -> return if (success) Effect.CHANGE else Effect.NONE
            "turn_changes" -> return if (success) Effect.CHECK else Effect.NONE
            // A page was loaded, a sub agent was asked, a background job was
            // started or read: the model is exercising something. Unknown
            // quality, but it is not "nothing was checked".
            "browser_use", "subagent_task", "shell_job",
            "ssh_exec", "ssh_job_start", "ssh_job_status", "ssh_job_logs" -> return Effect.CHECK
            "shell_execute" -> {
                if (wasNotRun(output)) return Effect.NONE
                val command = stringArg(argsJson, "command")
                if (looksLikeCheck(command)) return Effect.CHECK
                if (looksLikeFileChange(command)) return Effect.CHANGE
                // cat / head / rg on a file that was just changed: a re-read.
                if (pending.isNotEmpty() && CommandRisk.classify(command).level == CommandRisk.Level.READ_ONLY) {
                    for (path in pending) {
                        val name = path.substringAfterLast('/')
                        if (name.length >= 3 && name != SHELL_CHANGE && command.contains(name)) return Effect.CHECK
                    }
                }
                return Effect.NONE
            }
            else -> return Effect.NONE
        }
    }
}

/** Per-turn state. Pure; guarded by its own lock because tools can run in parallel. */
class VerificationTracker {
    private val pending = LinkedHashSet<String>()
    private var changes = 0
    private var reminded = false

    @Synchronized
    fun reset() {
        pending.clear()
        changes = 0
        reminded = false
    }

    @Synchronized
    fun pendingPaths(): List<String> = pending.toList()

    @Synchronized
    fun changesSinceCheck(): Int = changes

    @Synchronized
    fun onTool(toolName: String, argsJson: String, success: Boolean, output: String) {
        // Re-reading a changed file with file_read clears that file only.
        if (toolName == "file_read" && success) {
            val path = VerificationRules.pathArg(argsJson)
            if (path.isNotEmpty() && pending.remove(path) && pending.isEmpty()) changes = 0
            return
        }
        when (VerificationRules.classify(toolName, argsJson, success, output, pending)) {
            VerificationRules.Effect.CHANGE -> {
                changes++
                val path = if (toolName == "shell_execute") VerificationRules.SHELL_CHANGE else VerificationRules.pathArg(argsJson)
                if (path.isNotEmpty() && pending.size < MAX_PATHS) pending.add(path)
            }
            VerificationRules.Effect.CHECK -> {
                changes = 0
                pending.clear()
            }
            VerificationRules.Effect.NONE -> Unit
        }
    }

    /** Something outside the tool calls checked the work (a turn_end hook ran). */
    @Synchronized
    fun markChecked() {
        changes = 0
        pending.clear()
    }

    /** True when a reminder is due; calling it uses the turn's one reminder. */
    @Synchronized
    fun takeReminder(): Boolean {
        if (reminded || changes <= 0) return false
        reminded = true
        return true
    }

    companion object {
        const val MAX_PATHS = 6
    }
}

object VerificationReminder {
    const val PREFS = "verification_reminder"
    const val KEY_ENABLED = "verify.enabled"

    private val trackers = ConcurrentHashMap<String, VerificationTracker>()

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

    private fun tracker(sessionId: String): VerificationTracker =
        trackers.getOrPut(sessionId) { VerificationTracker() }

    /** A new run of the agent loop for [sessionId]: nothing is pending, the reminder is available again. */
    fun onLoopStart(sessionId: String) {
        if (sessionId.isEmpty()) return
        if (trackers.size > MAX_TRACKERS) trackers.clear()
        tracker(sessionId).reset()
    }

    fun onTool(sessionId: String, toolName: String, argsJson: String, success: Boolean, output: String) {
        if (sessionId.isEmpty()) return
        tracker(sessionId).onTool(toolName, argsJson, success, output)
    }

    fun markChecked(sessionId: String) {
        trackers[sessionId]?.markChecked()
    }

    /** The text of the reminder for [paths]. Pure. */
    fun text(paths: List<String>): String {
        val files = paths.filter { it != VerificationRules.SHELL_CHANGE }
        val what = when {
            files.isEmpty() -> "files with a shell command"
            else -> files.joinToString(", ") + (if (paths.size > files.size) " and more with a shell command" else "")
        }
        return "<system-reminder>You changed $what in this turn and ran no check after the last change. " +
            "If a check can run here, run the narrowest one now (one test, a build, a lint, or the script itself) " +
            "and report the command and its result. If nothing can be run, say in one sentence that the change is " +
            "unverified and why. Do not repeat your previous answer.</system-reminder>"
    }

    /**
     * The reminder to send now, or null. At most one per loop run; never for a
     * sub agent, never when the switch is off. Calling it consumes the turn's
     * reminder, so call it only when the text will really be sent.
     */
    fun take(context: Context, sessionId: String, isSubAgent: Boolean): String? {
        if (isSubAgent || sessionId.isEmpty()) return null
        if (!isEnabled(context)) return null
        val t = trackers[sessionId] ?: return null
        val paths = t.pendingPaths()
        if (!t.takeReminder()) return null
        return text(paths)
    }

    private const val MAX_TRACKERS = 64
}
