package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.LearnedSkillRules
import com.openminis.app.agent.LearnedSkillStore
import com.openminis.app.agent.PlanMode
import com.openminis.app.agent.SelfLearning
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.repository.SkillRepository
import org.json.JSONObject

/**
 * [T-coding-m13-learn] `skill_manage`: the agent's own way to write down a
 * procedure it worked out (create), to repair a skill it found wrong while
 * using it (patch), and to look at what is there (view, list). It can retire a
 * skill it wrote (disable); deleting is left to the user.
 *
 * The rules that protect the user's skills are in [LearnedSkillStore]: a name
 * is a slug, a path cannot leave the skills directory, sizes are bounded, a
 * skill the agent did not write is changed only with the approval flag, and
 * every write keeps the version it replaced. This file is the tool surface:
 * the schema, argument parsing and the wording of the answers.
 *
 * [run] has no Android types, so it is unit-tested with a temp directory.
 */
object SkillManageTool {
    const val NAME = "skill_manage"

    const val ACTION_CREATE = "create"
    const val ACTION_PATCH = "patch"
    const val ACTION_VIEW = "view"
    const val ACTION_LIST = "list"
    const val ACTION_DISABLE = "disable"
    val ACTIONS: List<String> = listOf(ACTION_CREATE, ACTION_PATCH, ACTION_VIEW, ACTION_LIST, ACTION_DISABLE)

    /** Longest skill text returned by action=view. */
    const val VIEW_MAX_CHARS = 24_000

    /** Most skills named by action=list. */
    const val LIST_MAX = 120

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Manage skills: reusable procedures stored as /var/minis/skills/<name>/SKILL.md and listed to you in later conversations. " +
            "action=\"create\": save a new skill after a task whose approach is worth reusing (name, description, content). " +
            "action=\"patch\": fix or extend a skill you found wrong, outdated or incomplete while using it " +
            "(name, plus old_string and new_string for a targeted edit, or content for a full rewrite; description is optional). " +
            "action=\"view\": read one skill. action=\"list\": list the skills with who wrote them and when they were last used. " +
            "action=\"disable\": retire a skill you created that turned out to be wrong. " +
            "Skills you created are yours to patch. A skill the user wrote or installed, and any existing skill that create would replace, " +
            "is changed only with user_approved_overwrite=true, and only after the user agreed in this conversation. " +
            "The previous version is kept on every change and the user can restore it in Settings. " +
            "Never store secrets, tokens, passwords or personal data in a skill; facts about the user belong in memory.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 3-8 word summary of what this tool call does, shown to the user (e.g. 'Save skill for APK signing'). Use the same language as the user."),
            "action" to AgentToolParam("string", "What to do: \"create\", \"patch\", \"view\", \"list\" or \"disable\".", enumValues = ACTIONS),
            "name" to AgentToolParam("string", "The skill's name. For create: a new lowercase slug of 3-48 characters, letters, digits and single hyphens (e.g. flutter-release-build). For patch, view and disable: the name of an existing skill."),
            "description" to AgentToolParam("string", "One line (20-300 characters) saying what the skill does and when to use it. This line is what you see in later conversations, so name the trigger. Required for create, optional for patch."),
            "content" to AgentToolParam("string", "The Markdown body of SKILL.md without frontmatter, at most 20000 characters. Use the sections 'When to use', 'Procedure' (numbered steps with the exact commands), 'Pitfalls' and 'Verification'; add 'Sources' with links and the date when the knowledge came from outside. Required for create; for patch it replaces the whole body."),
            "old_string" to AgentToolParam("string", "patch only: the exact text in the skill body to replace. It must occur once unless replace_all is true."),
            "new_string" to AgentToolParam("string", "patch only: the text that replaces old_string."),
            "replace_all" to AgentToolParam("boolean", "patch only: replace every occurrence of old_string (default false)."),
            "source" to AgentToolParam("string", "create only, optional: where the knowledge came from, e.g. 'task in this conversation' or the URLs studied."),
            "user_approved_overwrite" to AgentToolParam("boolean", "Set true ONLY after the user agreed in this conversation to change a skill you did not write, or to replace an existing skill with create. Default false."),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf(
            "tool_title", "action", "name", "description", "content", "old_string", "new_string",
            "replace_all", "source", "user_approved_overwrite",
        ),
    )

    /** What the app's skill registry must do around a write. Null in tests that do not need it. */
    interface Registry {
        /** A SKILL.md was written or replaced: pick the change up. */
        fun onSkillWritten(id: String)

        /** Switch a skill off for new conversations. False when the registry does not know it. */
        fun disable(id: String): Boolean

        /** Null when unknown to the registry. */
        fun isEnabled(id: String): Boolean?
    }

    /** The circumstances of one call. */
    data class Env(
        val enabled: Boolean,
        val isSubAgent: Boolean,
        val planMode: Boolean,
    )

    /** The outcome of one call, without Android types. [wrote] is true when a skill was created or changed. */
    data class Result(val text: String, val success: Boolean, val wrote: Boolean = false, val skillId: String? = null)

    private fun str(args: JSONObject, key: String): String? {
        if (!args.has(key) || args.isNull(key)) return null
        val value = args.opt(key)
        return if (value is String) value else value?.toString()
    }

    private fun flag(args: JSONObject, key: String): Boolean {
        if (!args.has(key) || args.isNull(key)) return false
        val value = args.opt(key)
        if (value is Boolean) return value
        if (value is String) return value.trim().equals("true", ignoreCase = true)
        return false
    }

    fun run(argsJson: String, store: LearnedSkillStore, env: Env, registry: Registry?): Result {
        if (env.isSubAgent) {
            return Result(
                "Refused: a sub agent cannot change skills. Report what you learned; the main conversation decides whether to save it.",
                false,
            )
        }
        if (!env.enabled) {
            return Result(
                "Refused: self-learning is switched off (Settings > Tools > Self-learning), so skill_manage is unavailable.",
                false,
            )
        }
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return Result("Error: the arguments are not valid JSON.", false)
        }
        val action = (str(args, "action") ?: "").trim().lowercase()
        val name = str(args, "name")?.trim()
        val writes = action == ACTION_CREATE || action == ACTION_PATCH || action == ACTION_DISABLE
        if (writes && env.planMode) {
            return Result(
                "Refused: plan mode is on, so nothing is written, skills included. Save the skill after the user turns plan mode off.",
                false,
            )
        }
        return when (action) {
            ACTION_CREATE -> {
                val outcome = store.create(
                    name = name,
                    description = str(args, "description"),
                    body = str(args, "content"),
                    source = str(args, "source") ?: "",
                    approvedOverwrite = flag(args, "user_approved_overwrite"),
                )
                finishWrite(outcome, registry)
            }
            ACTION_PATCH -> {
                val outcome = store.patch(
                    id = name,
                    oldString = str(args, "old_string"),
                    newString = str(args, "new_string"),
                    newBody = str(args, "content"),
                    newDescription = str(args, "description"),
                    replaceAll = flag(args, "replace_all"),
                    approvedOverwrite = flag(args, "user_approved_overwrite"),
                )
                finishWrite(outcome, registry)
            }
            ACTION_VIEW -> view(name, store)
            ACTION_LIST -> Result(listText(store, registry), true)
            ACTION_DISABLE -> disable(name, store, registry)
            "delete", "remove" -> Result(
                "Refused: skill_manage does not delete. Use action \"disable\" for a skill you created, or ask the user to delete it in Settings > Tools > Self-learning.",
                false,
            )
            else -> Result(
                "Error: unknown action '" + action + "'. Valid values for `action`: " + ACTIONS.joinToString(", ") + ".",
                false,
            )
        }
    }

    private fun finishWrite(outcome: LearnedSkillStore.Outcome, registry: Registry?): Result {
        val id = outcome.id
        if (outcome.ok && id != null) {
            try {
                registry?.onSkillWritten(id)
            } catch (_: Exception) {
            }
        }
        return Result(outcome.message, outcome.ok, wrote = outcome.ok, skillId = id)
    }

    private fun view(name: String?, store: LearnedSkillStore): Result {
        LearnedSkillRules.existingIdError(name)?.let { return Result(it, false) }
        val id = name ?: ""
        val text = store.read(id)
            ?: return Result("Error: there is no skill named '$id'. Use action \"list\" to see the names.", false)
        store.recordUse(id)
        val entry = store.entry(id)
        val who = when {
            entry == null -> "unknown origin"
            entry.learned -> "written by you"
            entry.meta != null && entry.changedElsewhere -> "changed outside skill_manage since you last wrote it (needs user approval to patch)"
            else -> "written or installed by the user (needs user approval to patch)"
        }
        val shown = if (text.length > VIEW_MAX_CHARS) {
            text.take(VIEW_MAX_CHARS) + "\n[… truncated at $VIEW_MAX_CHARS of ${text.length} characters; read the rest with file_read on /var/minis/skills/$id/SKILL.md]"
        } else {
            text
        }
        return Result("Skill '$id' ($who):\n\n$shown", true, skillId = id)
    }

    private fun disable(name: String?, store: LearnedSkillStore, registry: Registry?): Result {
        LearnedSkillRules.existingIdError(name)?.let { return Result(it, false) }
        val id = name ?: ""
        if (!store.exists(id)) return Result("Error: there is no skill named '$id'.", false)
        if (!store.isLearned(id)) {
            return Result(
                "Refused: skill '$id' was not written by you. Ask the user to switch it off in Settings > Skills.",
                false,
            )
        }
        val done = try {
            registry?.disable(id) ?: false
        } catch (_: Exception) {
            false
        }
        return if (done) {
            Result("Disabled skill '$id'. It is no longer listed in new conversations; the user can switch it back on in Settings.", true, skillId = id)
        } else {
            Result("Error: skill '$id' could not be disabled (it is not registered yet). Try again later.", false)
        }
    }

    fun listText(store: LearnedSkillStore, registry: Registry?): String {
        val all = store.list()
        if (all.isEmpty()) return "There are no skills yet."
        val sb = StringBuilder()
        val mine = all.count { it.learned }
        sb.append(all.size).append(" skill(s), ").append(mine).append(" written by you.\n")
        var shown = 0
        for (e in all) {
            if (shown >= LIST_MAX) break
            shown++
            sb.append("- ").append(e.id)
            val tags = ArrayList<String>()
            tags.add(
                when {
                    e.learned -> "yours"
                    e.meta != null && e.changedElsewhere -> "changed outside skill_manage"
                    else -> "user"
                },
            )
            val enabled: Boolean? = try {
                registry?.isEnabled(e.id)
            } catch (_: Exception) {
                null
            }
            if (enabled == false) tags.add("disabled")
            val m = e.meta
            if (m != null) {
                tags.add("updated " + LearnedSkillStore.day(m.updatedAt))
                tags.add(if (m.lastUsedAt > 0L) "used ${m.useCount}x, last " + LearnedSkillStore.day(m.lastUsedAt) else "never used")
            }
            sb.append(" [").append(tags.joinToString("; ")).append("]")
            if (e.description.isNotBlank()) sb.append(": ").append(e.description.take(160))
            sb.append('\n')
        }
        if (all.size > shown) sb.append("… and ").append(all.size - shown).append(" more under /var/minis/skills/.\n")
        return sb.toString().trimEnd()
    }

    // ------------------------------------------------------------- Android

    /** The app's registry, backed by [SkillRepository]. */
    class RepositoryRegistry(private val repository: SkillRepository) : Registry {
        override fun onSkillWritten(id: String) {
            // A skill the repository knows is re-read in place (name,
            // description, body). A new directory is found by the background
            // scan, which registers it like any skill the agent wrote to disk.
            if (repository.rescanFromDisk(id) == null) repository.reloadFromDisk()
        }

        override fun disable(id: String): Boolean {
            if (repository.skills.value.none { it.id == id }) return false
            repository.setEnabled(id, false)
            return true
        }

        override fun isEnabled(id: String): Boolean? = repository.skills.value.firstOrNull { it.id == id }?.isEnabled
    }

    /**
     * Runs one call for a conversation. [sessionId] is the conversation's own id
     * (the reminder counter is keyed by it); [planSessionId] is the id plan mode
     * is stored under.
     */
    fun execute(
        argsJson: String,
        context: Context,
        repository: SkillRepository?,
        sessionId: String,
        planSessionId: String,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val toolTitle = try {
            JSONObject(argsJson).optString("tool_title", NAME)
        } catch (_: Exception) {
            NAME
        }
        val result = try {
            run(
                argsJson,
                SelfLearning.store(context),
                Env(
                    enabled = SelfLearning.isEnabled(context),
                    isSubAgent = isSubAgent,
                    planMode = PlanMode.isOn(context, planSessionId),
                ),
                repository?.let { RepositoryRegistry(it) },
            )
        } catch (e: Exception) {
            Result("Error: skill_manage failed (${e.javaClass.simpleName}).", false)
        }
        if (result.wrote) SelfLearning.onSkillSaved(context, sessionId)
        return ToolExecutionResult(result.text, result.success, toolTitle = toolTitle)
    }
}
