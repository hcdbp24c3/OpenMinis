package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.AgentMadeSubAgents
import com.openminis.app.agent.SubAgentCreatorSkill
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.model.SubAgentDefinition
import com.openminis.app.data.model.SubAgentLimits
import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-coding-m13-subagent-define] `subagent_define`: the main agent writes a
 * purpose-built sub agent (name, description, brief, tool allowlist, optional
 * model group) into the Sub Agents roster, then launches it with the existing
 * `subagent_task` by name.
 *
 * The rules (caps, validation, depth, the switch) are in [AgentMadeSubAgents];
 * this file is the schema, the JSON answers and the thin glue to the roster.
 */
object SubAgentDefineTool {
    const val NAME = "subagent_define"

    /** What the tool needs from the roster store; ProviderRepository in the app, a fake in tests. */
    interface Roster {
        fun subAgents(): List<SubAgentDefinition>
        fun upsert(def: SubAgentDefinition)
        fun delete(id: String)
        fun groups(): List<AgentMadeSubAgents.Group>
    }

    /** Where the sidecar entries live; SharedPreferences in the app, a list in tests. */
    interface EntryStore {
        fun load(): List<AgentMadeSubAgents.Entry>
        fun save(entries: List<AgentMadeSubAgents.Entry>)
    }

    data class Outcome(val text: String, val success: Boolean)

    /** Every tool a sub agent can have at all, i.e. the values `tools` accepts. */
    fun grantableTools(): List<String> = AgentTools.makeAgentTools(isHelper = true).map { it.name }

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Create, replace, list or delete a purpose-built sub agent of your own. A definition is a standing role: " +
            "a name, a one-line description, a brief (the sub agent's instructions) and optionally a tool allowlist and a model group. " +
            "It is saved in the user's Sub Agents list, marked as agent-made, where the user can edit or delete it, and it stays available in later conversations. " +
            "After action=define succeeds, launch it in your NEXT step with ${SubAgentDefinition.TOOL_NAME} (agent = the name). " +
            "Define one only when the same specialised role will be used several times or in parallel and no existing sub agent fits; " +
            "for a one-off job delegate to an existing sub agent and put the specifics in `task`. " +
            "At most ${AgentMadeSubAgents.MAX_DEFINITIONS} agent-made definitions exist at once; defining an existing agent-made name replaces it. " +
            "Read the skill at ${SubAgentCreatorSkill.SKILL_PATH} before the first definition in a conversation.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 3-8 word summary shown to the user (e.g. 'Define a changelog writer agent'). Use the same language as the user."),
            "action" to AgentToolParam(
                "string",
                "\"define\" (default): create the sub agent, or replace the agent-made one with the same name. " +
                    "\"list\": show the agent-made sub agents, the free slots, the tool names and the model groups. " +
                    "\"delete\": remove the agent-made sub agent called `name`.",
                enumValues = AgentMadeSubAgents.ACTIONS,
            ),
            "name" to AgentToolParam("string", "define/delete. ${AgentMadeSubAgents.NAME_MIN_LENGTH}-${SubAgentLimits.NAME_MAX_LENGTH} characters, ASCII letters, digits, spaces, '-' or '_', starting with a letter, unique in the list. Name the role, not the task (e.g. 'Changelog Writer')."),
            "description" to AgentToolParam("string", "define. One sentence, ${AgentMadeSubAgents.DESCRIPTION_MIN_LENGTH}-${SubAgentLimits.DESCRIPTION_MAX_LENGTH} characters: when to pick this sub agent and what it returns. It is added to your own system prompt on every turn, so keep it tight."),
            "brief" to AgentToolParam("string", "define. The sub agent's standing instructions, ${AgentMadeSubAgents.BRIEF_MIN_LENGTH}-${AgentMadeSubAgents.BRIEF_MAX_LENGTH} characters: role, method, rules, and the exact shape of the report. No task-specific detail: that goes in ${SubAgentDefinition.TOOL_NAME}.task each time."),
            "tools" to AgentToolParam("string", "define, optional. Comma-separated tool names this sub agent may call; every other tool is removed from it and refused. Omit to allow every sub agent tool. Grant the least that does the job (a read-only role needs no file_write, file_edit or shell_execute). Use action=list to see the valid names."),
            "model_group" to AgentToolParam("string", "define, optional. The exact name of one of the user's model groups to pin this sub agent to. Omit (or \"auto\") so each launch chooses with ${SubAgentDefinition.TOOL_NAME}.model_choice, which is nearly always right."),
        ),
        required = listOf("tool_title"),
        propertyOrdering = listOf("tool_title", "action", "name", "description", "brief", "tools", "model_group"),
    )

    /**
     * Schema hook for one run (see ChatViewModel.agentTools):
     *  - a sub agent keeps only the tools its allowlist names, and never gets
     *    this tool (depth 1);
     *  - the main conversation gets this tool right after `subagent_task`, when
     *    that one is offered and the switch is on.
     */
    fun adjustTools(
        context: Context,
        isSubAgent: Boolean,
        agentName: String?,
        roster: () -> List<SubAgentDefinition>,
        tools: List<AgentToolDefinition>,
    ): List<AgentToolDefinition> {
        if (isSubAgent) return AgentMadeSubAgents.toolsForRun(context, agentName, roster, tools)
        return withDefineTool(tools, AgentMadeSubAgents.isEnabled(context))
    }

    /** Pure half of [adjustTools] for the main conversation. */
    fun withDefineTool(tools: List<AgentToolDefinition>, enabled: Boolean): List<AgentToolDefinition> {
        if (!enabled) return tools
        val at = tools.indexOfFirst { it.name == SubAgentDefinition.TOOL_NAME }
        if (at < 0) return tools
        if (tools.any { it.name == NAME }) return tools
        val out = ArrayList<AgentToolDefinition>(tools.size + 1)
        out.addAll(tools.subList(0, at + 1))
        out.add(definition())
        out.addAll(tools.subList(at + 1, tools.size))
        return out
    }

    // ---------------------------------------------------------------- execute

    /** Pure: decide with [AgentMadeSubAgents.plan], apply to [roster] / [store], answer in JSON. */
    fun run(
        argsJson: String,
        roster: Roster,
        store: EntryStore,
        enabled: Boolean,
        isSubAgent: Boolean,
        environmentNote: String,
        now: Long,
    ): Outcome {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            return reject("bad_arguments", "The arguments are not a JSON object.")
        }
        val grantable = grantableTools()
        val before = roster.subAgents()
        val entries = store.load()
        val plan = AgentMadeSubAgents.plan(
            args = args,
            roster = before,
            entries = entries,
            groups = roster.groups(),
            grantable = grantable,
            enabled = enabled,
            isSubAgent = isSubAgent,
            environmentNote = environmentNote,
            now = now,
        )
        return when (plan) {
            is AgentMadeSubAgents.Plan.Reject -> reject(plan.reason, plan.detail)
            is AgentMadeSubAgents.Plan.Show -> {
                // Drop entries whose row the user deleted, so the list and the cap stay honest.
                val mine = AgentMadeSubAgents.live(entries, before)
                if (mine.size != entries.size) store.save(mine)
                Outcome(listJson(before, mine, roster.groups(), grantable).toString(), true)
            }
            is AgentMadeSubAgents.Plan.Remove -> {
                roster.delete(plan.id)
                val after = roster.subAgents()
                if (after.any { it.id == plan.id }) {
                    return reject("not_deleted", "The sub agent could not be removed.")
                }
                store.save(AgentMadeSubAgents.live(entries, after))
                Outcome(
                    JSONObject().put("ok", true).put("status", "deleted").put("name", plan.name)
                        .put("slots_left", AgentMadeSubAgents.MAX_DEFINITIONS - AgentMadeSubAgents.live(entries, after).size)
                        .toString(),
                    true,
                )
            }
            is AgentMadeSubAgents.Plan.Save -> {
                roster.upsert(plan.definition)
                val after = roster.subAgents()
                val saved = after.firstOrNull { it.id == plan.definition.id }
                    ?: return reject(
                        "not_saved",
                        "The Sub Agents list did not keep the definition (the list is full or the name collides). Nothing was changed.",
                    )
                val kept = AgentMadeSubAgents.live(entries, after).filter { it.id != saved.id }
                val entry = plan.entry.copy(name = saved.name)
                store.save(kept + entry)
                val o = JSONObject()
                    .put("ok", true)
                    .put("status", if (plan.created) "created" else "updated")
                    .put("name", saved.name)
                    .put("tools", if (entry.tools == null) "all sub agent tools" else entry.tools.joinToString(", "))
                    .put("model", if (saved.modelGroupId == null) "auto" else "pinned")
                    .put("slots_left", AgentMadeSubAgents.MAX_DEFINITIONS - (kept.size + 1))
                    .put(
                        "next",
                        "In your next step call ${SubAgentDefinition.TOOL_NAME} with agent=\"${saved.name}\" and a complete `task`. " +
                            "The definition is saved for later conversations; the user can edit or delete it in Settings > Sub Agents.",
                    )
                Outcome(o.toString(), true)
            }
        }
    }

    private fun reject(reason: String, detail: String): Outcome = Outcome(
        JSONObject().put("ok", false).put("status", "rejected").put("reason", reason).put("detail", detail).toString(),
        false,
    )

    private fun listJson(
        roster: List<SubAgentDefinition>,
        mine: List<AgentMadeSubAgents.Entry>,
        groups: List<AgentMadeSubAgents.Group>,
        grantable: List<String>,
    ): JSONObject {
        val arr = JSONArray()
        for (e in mine) {
            val row = roster.firstOrNull { it.id == e.id } ?: continue
            val o = JSONObject()
            o.put("name", row.name)
            o.put("description", row.description)
            o.put("tools", if (e.tools == null) "all sub agent tools" else e.tools.joinToString(", "))
            val pinned = row.modelGroupId
            o.put("model_group", if (pinned == null) "auto" else (groups.firstOrNull { it.id == pinned }?.name ?: "pinned"))
            arr.put(o)
        }
        return JSONObject()
            .put("ok", true)
            .put("agent_made", arr)
            .put("slots_left", AgentMadeSubAgents.MAX_DEFINITIONS - mine.size)
            .put("other_sub_agents", JSONArray(roster.filter { r -> mine.none { it.id == r.id } }.map { it.name }))
            .put("tool_names", JSONArray(grantable))
            .put("model_groups", JSONArray(groups.map { it.name }))
    }

    /** The app's entry point (ChatViewModel.executeTool). */
    fun execute(
        argsJson: String,
        context: Context,
        repo: com.openminis.app.data.repository.ProviderRepository,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val title = try {
            JSONObject(argsJson).optString("tool_title", "")
        } catch (_: Exception) {
            ""
        }.ifEmpty { "sub agent definition" }
        val outcome = try {
            run(
                argsJson = argsJson,
                roster = object : Roster {
                    override fun subAgents(): List<SubAgentDefinition> = repo.subAgents
                    override fun upsert(def: SubAgentDefinition) = repo.upsertSubAgent(def)
                    override fun delete(id: String) = repo.deleteSubAgent(id)
                    override fun groups(): List<AgentMadeSubAgents.Group> =
                        repo.config.value.modelGroups.map { AgentMadeSubAgents.Group(it.id, it.name) }
                },
                store = object : EntryStore {
                    override fun load(): List<AgentMadeSubAgents.Entry> = AgentMadeSubAgents.entries(context)
                    override fun save(entries: List<AgentMadeSubAgents.Entry>) =
                        AgentMadeSubAgents.saveEntries(context, entries)
                },
                enabled = AgentMadeSubAgents.isEnabled(context) && AgentToolSwitch.AGENTS.isEnabled(context),
                isSubAgent = isSubAgent,
                environmentNote = com.openminis.app.agent.CodingPrompt.SUB_AGENT_ENVIRONMENT,
                now = System.currentTimeMillis(),
            )
        } catch (e: Exception) {
            reject("failed", "The definition could not be saved: ${e.javaClass.simpleName}.")
        }
        return ToolExecutionResult(outcome.text, outcome.success, toolTitle = title)
    }
}
