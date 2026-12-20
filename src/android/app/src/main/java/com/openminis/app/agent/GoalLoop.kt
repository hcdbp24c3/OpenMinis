package com.openminis.app.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * [batch2-goal] `/goal` loop: keep sending continuation turns until the
 * objective is met or a limit stops the loop.
 *
 * The user starts it explicitly (`/goal <objective> [--turns N] [--tokens N]
 * [--minutes N] [--check <command>]`). After each turn the loop stops when:
 *  - the check command (run in the project directory) exits 0, or
 *  - without a check command, the assistant's reply carries the [DONE_MARKER]
 *    line the continuation prompt asks for, or
 *  - the turn / token / time limit is hit, or the user cancels (chip tap or
 *    `/goal stop`).
 * The stop reason is always reported in the chat. Nothing here runs on its
 * own: every continuation is an ordinary turn through the same tools, plan
 * mode and shell approval as a typed message, and the check command is the
 * user's own text (a [CommandRisk] DANGEROUS check is refused up front).
 *
 * State is one JSON row per conversation in SharedPreferences (no Room
 * migration), mirrored into [states] so the chip and the watcher agree.
 */
object GoalLoop {
    const val PREFS = "goal_loop"
    const val ID = "goal"
    const val TITLE = "Goal"
    const val DONE_MARKER = "GOAL_DONE"

    const val DEFAULT_MAX_TURNS = 10
    const val MAX_TURNS_CAP = 50
    const val MAX_MINUTES_CAP = 240
    const val OBJECTIVE_MAX_CHARS = 2_000
    const val CHECK_TIMEOUT_MS = 300_000L

    data class Spec(
        val objective: String,
        val maxTurns: Int = DEFAULT_MAX_TURNS,
        val maxTokens: Long? = null,
        val maxMinutes: Int? = null,
        val checkCommand: String? = null,
    )

    enum class StopReason {
        CHECK_PASSED, OBJECTIVE_MET, TURN_LIMIT, TOKEN_LIMIT, TIME_LIMIT, CANCELLED,
    }

    enum class Status { ACTIVE, STOPPED }

    data class State(
        val spec: Spec,
        val turnsUsed: Int = 0,
        /** Session input+output tokens when the goal started; usage is the delta. */
        val tokensBaseline: Long = 0L,
        val tokensUsed: Long = 0L,
        val startedAtMs: Long = 0L,
        val status: Status = Status.ACTIVE,
        val stopReason: StopReason? = null,
        val lastCheckExit: Int? = null,
        /** The stop summary has been shown in the chat. */
        val reported: Boolean = false,
    ) {
        val isActive: Boolean get() = status == Status.ACTIVE
    }

    sealed interface Parsed {
        data class Start(val spec: Spec) : Parsed
        data object Stop : Parsed
        data object StatusQuery : Parsed
        data class Invalid(val message: String) : Parsed
    }

    const val USAGE =
        "Usage: /goal <objective> [--turns N] [--tokens N] [--minutes N] [--check <command>]\n" +
            "Example: /goal make the tests pass --turns 8 --check ./gradlew test\n" +
            "/goal stop cancels the running goal; /goal status shows it. " +
            "Defaults: $DEFAULT_MAX_TURNS turns, no token/time limit. " +
            "Without --check the loop stops when the assistant replies $DONE_MARKER."

    // ------------------------------------------------------------------ pure

    /**
     * Parse the text after `/goal`. `--check` takes the rest of the line (a
     * command may contain spaces and its own flags), so it must come last.
     */
    fun parse(raw: String): Parsed {
        var text = raw.trim()
        if (text.isEmpty()) return Parsed.Invalid(USAGE)
        when (text.lowercase()) {
            "stop", "cancel" -> return Parsed.Stop
            "status" -> return Parsed.StatusQuery
            "help" -> return Parsed.Invalid(USAGE)
        }
        var check: String? = null
        if (text.endsWith(" --check") || text == "--check") {
            return Parsed.Invalid("--check needs a command.\n$USAGE")
        }
        val checkAt = Regex("""\s--check\s+""").find(text)
        if (checkAt != null) {
            check = text.substring(checkAt.range.last + 1).trim().ifEmpty { null }
                ?: return Parsed.Invalid("--check needs a command.\n$USAGE")
            text = text.substring(0, checkAt.range.first).trim()
        }
        var maxTurns = DEFAULT_MAX_TURNS
        var maxTokens: Long? = null
        var maxMinutes: Int? = null
        val flag = Regex("""--(turns|tokens|minutes)\s+(\S+)""")
        for (m in flag.findAll(text)) {
            val value = m.groupValues[2].replace("_", "").replace(",", "")
            when (m.groupValues[1]) {
                "turns" -> maxTurns = value.toIntOrNull()
                    ?: return Parsed.Invalid("--turns needs a whole number, got '${m.groupValues[2]}'.")
                "tokens" -> maxTokens = parseTokenCount(value)
                    ?: return Parsed.Invalid("--tokens needs a number like 200000 or 200k, got '${m.groupValues[2]}'.")
                "minutes" -> maxMinutes = value.toIntOrNull()
                    ?: return Parsed.Invalid("--minutes needs a whole number, got '${m.groupValues[2]}'.")
            }
        }
        val objective = flag.replace(text, " ").replace(Regex("""\s+"""), " ").trim()
        if (objective.isEmpty()) return Parsed.Invalid("The goal needs an objective.\n$USAGE")
        if (objective.length > OBJECTIVE_MAX_CHARS) {
            return Parsed.Invalid("The objective is too long (${objective.length} chars, maximum $OBJECTIVE_MAX_CHARS).")
        }
        if (maxTurns !in 1..MAX_TURNS_CAP) {
            return Parsed.Invalid("--turns must be between 1 and $MAX_TURNS_CAP.")
        }
        if (maxTokens != null && maxTokens <= 0) return Parsed.Invalid("--tokens must be positive.")
        if (maxMinutes != null && maxMinutes !in 1..MAX_MINUTES_CAP) {
            return Parsed.Invalid("--minutes must be between 1 and $MAX_MINUTES_CAP.")
        }
        if (check != null && CommandRisk.classify(check).level == CommandRisk.Level.DANGEROUS) {
            return Parsed.Invalid(
                "The check command looks dangerous (${CommandRisk.classify(check).reason ?: "risky"}), " +
                    "so the goal was not started. Pick a read-only or test command as the check.",
            )
        }
        return Parsed.Start(Spec(objective, maxTurns, maxTokens, maxMinutes, check))
    }

    /** `200k` / `1.5m` / plain digits → a token count; null when unreadable. */
    internal fun parseTokenCount(raw: String): Long? {
        val t = raw.trim().lowercase()
        val (number, mult) = when {
            t.endsWith("k") -> t.dropLast(1) to 1_000.0
            t.endsWith("m") -> t.dropLast(1) to 1_000_000.0
            else -> t to 1.0
        }
        val n = number.toDoubleOrNull() ?: return null
        if (n <= 0) return null
        return (n * mult).toLong().takeIf { it > 0 }
    }

    /** True when [text] carries the done marker on its own line. */
    fun containsDoneMarker(text: String): Boolean =
        text.lineSequence().any { it.trim().trim('*', '`', ' ') == DONE_MARKER }

    /**
     * The decision after a finished turn. A passing check (or the done
     * marker) wins over a limit hit on the same turn: the goal was met.
     * Returns null to continue.
     */
    fun stopReasonAfterTurn(
        state: State,
        nowMs: Long,
        checkExit: Int?,
        lastAssistantText: String,
        cancelled: Boolean,
    ): StopReason? {
        if (cancelled) return StopReason.CANCELLED
        if (state.spec.checkCommand != null) {
            if (checkExit == 0) return StopReason.CHECK_PASSED
        } else if (containsDoneMarker(lastAssistantText)) {
            return StopReason.OBJECTIVE_MET
        }
        if (state.turnsUsed >= state.spec.maxTurns) return StopReason.TURN_LIMIT
        val maxTokens = state.spec.maxTokens
        if (maxTokens != null && state.tokensUsed >= maxTokens) return StopReason.TOKEN_LIMIT
        val maxMinutes = state.spec.maxMinutes
        if (maxMinutes != null && nowMs - state.startedAtMs >= maxMinutes * 60_000L) {
            return StopReason.TIME_LIMIT
        }
        return null
    }

    /** The first turn's prompt. */
    fun firstPrompt(spec: Spec): String =
        "Goal: ${spec.objective}\n\n" +
            "Work toward this goal. You have up to ${spec.maxTurns} turns" +
            (spec.maxTokens?.let { ", about $it tokens" } ?: "") +
            (spec.maxMinutes?.let { ", $it minutes" } ?: "") + ". " +
            if (spec.checkCommand != null) {
                "After each turn the app runs `${spec.checkCommand}`; the loop stops when it passes. " +
                    "Do not claim success while it still fails."
            } else {
                "When the goal is fully met, end your reply with a line containing only $DONE_MARKER. " +
                    "Do not write that line before it is met."
            }

    /** The prompt for turn [nextTurn] (2-based) after a turn that did not finish. */
    fun continuationPrompt(state: State, checkOutputTail: String?): String {
        val spec = state.spec
        val head = "Continue toward the goal: ${spec.objective}\n" +
            "Turn ${state.turnsUsed + 1} of ${spec.maxTurns}."
        val check = if (spec.checkCommand != null) {
            "\nThe check `${spec.checkCommand}` still fails" +
                (state.lastCheckExit?.let { " (exit $it)" } ?: "") + "." +
                (checkOutputTail?.takeIf { it.isNotBlank() }?.let { "\nLast output:\n$it" } ?: "") +
                "\nFix the cause; the loop stops when the check passes."
        } else {
            "\nIf the goal is now fully met, end your reply with a line containing only $DONE_MARKER."
        }
        return head + check
    }

    fun stopSummary(state: State): String {
        val reason = when (state.stopReason) {
            StopReason.CHECK_PASSED -> "check passed (`${state.spec.checkCommand}`)"
            StopReason.OBJECTIVE_MET -> "assistant reported the goal met"
            StopReason.TURN_LIMIT -> "turn limit reached (${state.spec.maxTurns})"
            StopReason.TOKEN_LIMIT -> "token limit reached (${state.spec.maxTokens})"
            StopReason.TIME_LIMIT -> "time limit reached (${state.spec.maxMinutes} min)"
            StopReason.CANCELLED -> "cancelled"
            null -> "stopped"
        }
        return "Goal stopped: $reason. " +
            "${state.turnsUsed} turn(s), ${state.tokensUsed} tokens. Objective: ${state.spec.objective}"
    }

    fun statusLine(state: State): String =
        "Goal ${if (state.isActive) "running" else "stopped"}: ${state.spec.objective} · " +
            "turn ${state.turnsUsed}/${state.spec.maxTurns} · ${state.tokensUsed} tokens" +
            (state.spec.maxTokens?.let { "/$it" } ?: "") +
            (state.spec.checkCommand?.let { " · check: $it" } ?: "") +
            (state.stopReason?.let { " · ${it.name.lowercase().replace('_', ' ')}" } ?: "")

    // --------------------------------------------------------------- storage

    private val _states = MutableStateFlow<Map<String, State>>(emptyMap())
    val states: StateFlow<Map<String, State>> = _states.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun encode(state: State): String = JSONObject().apply {
        put("objective", state.spec.objective)
        put("maxTurns", state.spec.maxTurns)
        state.spec.maxTokens?.let { put("maxTokens", it) }
        state.spec.maxMinutes?.let { put("maxMinutes", it) }
        state.spec.checkCommand?.let { put("checkCommand", it) }
        put("turnsUsed", state.turnsUsed)
        put("tokensBaseline", state.tokensBaseline)
        put("tokensUsed", state.tokensUsed)
        put("startedAtMs", state.startedAtMs)
        put("status", state.status.name)
        state.stopReason?.let { put("stopReason", it.name) }
        state.lastCheckExit?.let { put("lastCheckExit", it) }
        put("reported", state.reported)
    }.toString()

    internal fun decode(raw: String?): State? {
        if (raw.isNullOrBlank()) return null
        return try {
            val o = JSONObject(raw)
            val objective = o.optString("objective", "").trim()
            if (objective.isEmpty()) return null
            State(
                spec = Spec(
                    objective = objective,
                    maxTurns = o.optInt("maxTurns", DEFAULT_MAX_TURNS).coerceIn(1, MAX_TURNS_CAP),
                    maxTokens = if (o.has("maxTokens")) o.optLong("maxTokens").takeIf { it > 0 } else null,
                    maxMinutes = if (o.has("maxMinutes")) o.optInt("maxMinutes").takeIf { it > 0 } else null,
                    checkCommand = o.optString("checkCommand", "").trim().ifEmpty { null },
                ),
                turnsUsed = o.optInt("turnsUsed", 0).coerceAtLeast(0),
                tokensBaseline = o.optLong("tokensBaseline", 0L),
                tokensUsed = o.optLong("tokensUsed", 0L).coerceAtLeast(0),
                startedAtMs = o.optLong("startedAtMs", 0L),
                status = runCatching { Status.valueOf(o.optString("status", "STOPPED")) }
                    .getOrDefault(Status.STOPPED),
                stopReason = runCatching { StopReason.valueOf(o.optString("stopReason", "")) }.getOrNull(),
                lastCheckExit = if (o.has("lastCheckExit")) o.optInt("lastCheckExit") else null,
                reported = o.optBoolean("reported", false),
            )
        } catch (_: Exception) {
            null
        }
    }

    /** The state for [sessionId], loading it from prefs on first sight. */
    fun get(context: Context, sessionId: String): State? {
        if (sessionId.isEmpty()) return null
        _states.value[sessionId]?.let { return it }
        val loaded = try {
            decode(prefs(context).getString(sessionId, null))
        } catch (_: Exception) {
            null
        }
        if (loaded != null) _states.value = _states.value + (sessionId to loaded)
        return loaded
    }

    fun put(context: Context, sessionId: String, state: State) {
        if (sessionId.isEmpty()) return
        _states.value = _states.value + (sessionId to state)
        try {
            prefs(context).edit().putString(sessionId, encode(state)).apply()
        } catch (_: Exception) {
        }
    }

    /** Mark the active goal cancelled; the watcher reports it after the turn. */
    fun requestCancel(context: Context, sessionId: String): Boolean {
        val state = get(context, sessionId) ?: return false
        if (!state.isActive) return false
        put(context, sessionId, state.copy(status = Status.STOPPED, stopReason = StopReason.CANCELLED))
        return true
    }

    fun forget(context: Context, sessionId: String) {
        _states.value = _states.value - sessionId
        try {
            prefs(context).edit().remove(sessionId).apply()
        } catch (_: Exception) {
        }
    }
}
