package com.openminis.app.agent

/**
 * [T-coding-m13-learn] When to remind the agent that a conversation has
 * probably produced something worth keeping as a skill.
 *
 * Pure counting. A user turn is "heavy" when the agent made at least
 * [HEAVY_TURN_TOOL_CALLS] tool calls in it, and counts double from
 * [VERY_HEAVY_TURN_TOOL_CALLS]. Once the heavy turns since the last skill save
 * add up to [SCORE_BEFORE_NUDGE] the conversation is marked, at the START of the
 * next user turn, and stays marked.
 *
 * Why the mark is permanent: the reminder is one fixed line at the end of the
 * system prompt, and the prompt cache is prefix-based. A line that came and
 * went would invalidate the cached conversation twice per reminder; a line that
 * appears once and keeps the same bytes costs one miss in the life of the
 * conversation. Its wording is therefore conditional ("if not saved yet"), so
 * it stays true after a save. A conversation that never gets heavy never
 * carries the line at all.
 */
object SkillNudge {

    const val HEAVY_TURN_TOOL_CALLS = 6
    const val VERY_HEAVY_TURN_TOOL_CALLS = 20
    const val SCORE_BEFORE_NUDGE = 2

    /** The tool whose successful write resets the count. It is not counted as work itself. */
    const val SKILL_TOOL = "skill_manage"

    data class State(
        val toolCallsThisTurn: Int = 0,
        val score: Int = 0,
        val triggered: Boolean = false,
    )

    /** One tool call in the running turn. */
    fun onToolCall(state: State, toolName: String): State =
        if (toolName == SKILL_TOOL) state else state.copy(toolCallsThisTurn = state.toolCallsThisTurn + 1)

    /** A skill was created or patched: the work so far is accounted for. */
    fun onSkillSaved(state: State): State = state.copy(toolCallsThisTurn = 0, score = 0)

    /** What the finished turn adds to the score. */
    fun turnScore(toolCalls: Int): Int = when {
        toolCalls >= VERY_HEAVY_TURN_TOOL_CALLS -> 2
        toolCalls >= HEAVY_TURN_TOOL_CALLS -> 1
        else -> 0
    }

    /** A new user turn begins: close the previous one and decide whether to mark the conversation. */
    fun onUserTurn(state: State): State {
        val score = state.score + turnScore(state.toolCallsThisTurn)
        return State(
            toolCallsThisTurn = 0,
            score = score,
            triggered = state.triggered || score >= SCORE_BEFORE_NUDGE,
        )
    }

    /** The line for the runtime suffix. Constant, so it is the same bytes on every request that carries it. */
    const val PROMPT_LINE: String =
        "- Skill check: this conversation involves substantial multi-step work. When a task in it is finished, " +
            "decide whether a reusable procedure came out of it that is not saved yet: if so, save it with skill_manage " +
            "(or patch the skill you followed); otherwise do nothing and do not mention this note."
}
