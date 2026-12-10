package com.openminis.app.agent

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * [T-coding-m13-learn] Self-learning: the agent keeps what it worked out as
 * skills (procedures) and memory (facts), and repairs a skill when it finds it
 * wrong. This object is the Android side: the two settings, where the files
 * live, the static prompt section, and the per-conversation reminder.
 *
 * The parts that decide anything are pure and tested elsewhere:
 * [LearnedSkillRules], [LearnedSkillStore], [SkillNudge] and
 * [com.openminis.app.tools.SkillManageTool].
 *
 * Settings live in their own preferences file. Default ON for both, see
 * NOTES.md of this change for the reasoning: every save is a visible tool call,
 * is reversible, never replaces a skill the user wrote without their consent,
 * and the feature was asked for; the reminder costs nothing in a conversation
 * that never gets tool-heavy.
 */
object SelfLearning {

    const val PREFS = "self_learning"
    const val KEY_ENABLED = "enabled"
    const val KEY_NUDGE = "nudge"
    const val DEFAULT_ENABLED = true
    const val DEFAULT_NUDGE = true

    private const val NUDGE_PREFS = "self_learning_nudged"

    /** Marked conversations remembered across restarts; the oldest are dropped beyond this. */
    const val NUDGED_SESSIONS_MAX = 300

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun nudgePrefs(context: Context) =
        context.applicationContext.getSharedPreferences(NUDGE_PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = try {
        prefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
    } catch (_: Exception) {
        DEFAULT_ENABLED
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isNudgeEnabled(context: Context): Boolean = try {
        prefs(context).getBoolean(KEY_NUDGE, DEFAULT_NUDGE)
    } catch (_: Exception) {
        DEFAULT_NUDGE
    }

    fun setNudgeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NUDGE, enabled).apply()
    }

    // ------------------------------------------------------------------ files

    /** `minis-global/skills`, the directory the sandbox sees as /var/minis/skills. */
    fun skillsDir(filesDir: File): File = File(filesDir, "minis-global/skills")

    /** `minis-global/learned-skills`: records and earlier versions. Deliberately not a sandbox mount. */
    fun metaRoot(filesDir: File): File = File(filesDir, "minis-global/learned-skills")

    fun store(context: Context): LearnedSkillStore {
        val filesDir = context.applicationContext.filesDir
        return LearnedSkillStore(skillsDir(filesDir), metaRoot(filesDir))
    }

    /** Counts a read of `/var/minis/skills/<id>/SKILL.md` for a skill this feature tracks. */
    fun recordUse(context: Context, skillId: String) {
        try {
            store(context).recordUse(skillId)
        } catch (_: Exception) {
        }
    }

    // ----------------------------------------------------------------- prompt

    /**
     * Static text for the base system prompt. Session-independent: it is the
     * same bytes for every conversation, so it sits in the cached head.
     */
    const val BASE_SECTION: String =
        "Learning from your work (skills and memory):\n" +
            "- After a task that took real effort (many tool calls, a dead end you recovered from, a correction from the user, or a workflow the user will want again), consider saving what you learned with skill_manage action \"create\": when to use it, the procedure with the exact commands, the pitfalls, and how to verify the result. Skip it for trivial or one-off work; a task ending is not by itself a reason to save.\n" +
            "- Skill or memory: a skill is HOW to do a kind of task, a procedure that would help in another conversation. Memory (memory_write, when available) is a FACT about the user, their setup or a project: preferences, names, decisions. Keep user facts out of skills and procedures out of memory.\n" +
            "- Before creating, look at the skills listed to you: if one already covers the topic, patch it instead of adding a near-duplicate.\n" +
            "- When you follow a skill and a step is wrong, outdated or missing, fix it right away with skill_manage action \"patch\" and say in one line what you changed.\n" +
            "- Skills you created are yours to patch. A skill the user wrote or installed, and any existing skill that \"create\" would replace, is changed only after the user agreed in this conversation; only then pass user_approved_overwrite=true.\n" +
            "- Never put secrets, tokens, passwords or personal data in a skill. Do not ask permission to save a new skill; mention a saved or patched skill in one line of your answer.\n" +
            // [T-coding-m13-study] What a hand-typed /study <source> means.
            StudyCommand.PROMPT_LINE

    /**
     * The block for the base prompt, with its leading blank line, or "" when
     * the feature is off or this is a sub agent (which has no skill_manage). An
     * empty result leaves the prompt byte-identical to what it was before.
     */
    fun basePromptSection(enabled: Boolean, isSubAgent: Boolean): String =
        if (enabled && !isSubAgent) "\n\n" + BASE_SECTION else ""

    fun basePromptSection(context: Context, isSubAgent: Boolean): String =
        basePromptSection(isEnabled(context), isSubAgent)

    // ------------------------------------------------------------------ nudge

    private val states = ConcurrentHashMap<String, SkillNudge.State>()

    private fun state(context: Context, sessionId: String): SkillNudge.State {
        val known = states[sessionId]
        if (known != null) return known
        val marked = try {
            nudgePrefs(context).contains(sessionId)
        } catch (_: Exception) {
            false
        }
        return SkillNudge.State(triggered = marked)
    }

    /** A user message starts a turn. Call before the turn's system prompt is built. */
    fun onUserTurn(context: Context, sessionId: String) {
        if (sessionId.isEmpty()) return
        try {
            val before = state(context, sessionId)
            val after = SkillNudge.onUserTurn(before)
            states[sessionId] = after
            if (after.triggered && !before.triggered) persistMark(context, sessionId)
        } catch (_: Exception) {
        }
    }

    /** One dispatched tool call of the conversation's own agent (never a sub agent's). */
    fun onToolCall(context: Context, sessionId: String, toolName: String, isSubAgent: Boolean) {
        if (isSubAgent || sessionId.isEmpty()) return
        try {
            states[sessionId] = SkillNudge.onToolCall(state(context, sessionId), toolName)
        } catch (_: Exception) {
        }
    }

    /** skill_manage wrote a skill in this conversation. */
    fun onSkillSaved(context: Context, sessionId: String) {
        if (sessionId.isEmpty()) return
        try {
            states[sessionId] = SkillNudge.onSkillSaved(state(context, sessionId))
        } catch (_: Exception) {
        }
    }

    private fun persistMark(context: Context, sessionId: String) {
        val p = nudgePrefs(context)
        val editor = p.edit().putLong(sessionId, System.currentTimeMillis())
        val all = p.all
        if (all.size >= NUDGED_SESSIONS_MAX) {
            for (key in keysToDrop(all, NUDGED_SESSIONS_MAX - 1)) editor.remove(key)
        }
        editor.apply()
    }

    /** The oldest keys of [all] beyond [keep] entries. Pure. */
    fun keysToDrop(all: Map<String, *>, keep: Int): List<String> {
        if (all.size <= keep) return emptyList()
        val byAge = all.entries.sortedBy { (it.value as? Long) ?: 0L }
        return byAge.take(all.size - keep).map { it.key }
    }

    /**
     * The reminder line for the runtime suffix, or null. Null for every
     * conversation that was never marked, so their prompts are unchanged.
     */
    fun promptFragmentFor(context: Context, sessionId: String, isSubAgent: Boolean): String? {
        if (isSubAgent || sessionId.isEmpty()) return null
        return try {
            if (!isEnabled(context) || !isNudgeEnabled(context)) null
            else if (state(context, sessionId).triggered) SkillNudge.PROMPT_LINE
            else null
        } catch (_: Exception) {
            null
        }
    }
}
