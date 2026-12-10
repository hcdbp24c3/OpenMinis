package com.openminis.app.agent

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.SubAgentDefinition
import com.openminis.app.data.model.SubAgentLimits
import com.openminis.app.data.model.SubAgentRoster
import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-coding-m13-subagent-define] Sub agents the main agent defined for itself
 * with the `subagent_define` tool.
 *
 * The definition itself is an ordinary custom row of the Sub Agents roster
 * (name, description, instructions, model group), so it shows up, is edited and
 * is deleted in Settings > Sub Agents like one the user typed, and
 * `subagent_task` launches it by name with no new launch path.
 *
 * What the roster row cannot carry lives here, keyed by the row's id, in this
 * feature's own SharedPreferences file (no Room change, and the roster's wire
 * format shared with iOS and with backups is untouched):
 *  - that the row was created by the agent (the "Agent-made" mark), and
 *  - its tool allowlist, which the app enforces for runs of that sub agent:
 *    tools outside it are removed from the schema and refused at dispatch.
 *
 * Everything that decides something is a pure function on plain values so it is
 * unit-tested without Android; the Context functions at the bottom only read
 * and write the preferences.
 */
object AgentMadeSubAgents {

    const val PREFS = "agent_made_sub_agents"
    const val KEY_ENABLED = "agent_made.enabled"
    const val KEY_ENTRIES = "agent_made.entries.v1"

    /**
     * On by default. The owner asked for the agent to create sub agents by
     * itself, and what a definition can do is bounded in code: it can only
     * NARROW the tool set a sub agent already has, it is capped in number and
     * size, it is listed and deletable in Settings, and a sub agent still
     * cannot ask for approval of a risky command. The switch is for the user
     * who does not want the roster to change without them.
     */
    const val DEFAULT_ENABLED = true

    /** How many agent-made definitions may exist at once (inside the roster's custom allowance). */
    const val MAX_DEFINITIONS = 4

    const val NAME_MIN_LENGTH = 3
    const val DESCRIPTION_MIN_LENGTH = 20

    /** A brief shorter than this is a title, not a brief. */
    const val BRIEF_MIN_LENGTH = 80

    /**
     * Below [SubAgentLimits.INSTRUCTIONS_MAX_LENGTH] on purpose: the stored
     * instructions are the brief plus the tool note and the environment note
     * (see [composeInstructions]), and the whole must fit the roster's clamp.
     */
    const val BRIEF_MAX_LENGTH = 2800

    /** ASCII letter first, then letters, digits, spaces, `_` and `-`. It is a tool-schema enum value. */
    private val NAME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9 _-]*$")
    private val WHITESPACE = Regex("\\s+")

    // ------------------------------------------------------------------ entries

    /** The sidecar record of one agent-made definition. */
    data class Entry(
        /** The roster row's id. */
        val id: String,
        /** The name the row had when the agent last saved it (see [entryFor]). */
        val name: String,
        /** null = every tool a sub agent normally gets. Otherwise the exact tool names allowed. */
        val tools: List<String>?,
        val createdAt: Long,
    )

    fun encode(entries: List<Entry>): String {
        val arr = JSONArray()
        for (e in entries) {
            val o = JSONObject()
            o.put("id", e.id)
            o.put("name", e.name)
            val tools = e.tools
            if (tools != null) o.put("tools", JSONArray(tools))
            o.put("createdAt", e.createdAt)
            arr.put(o)
        }
        return arr.toString()
    }

    /** Tolerant: a broken document or a broken element is dropped, never thrown. */
    fun decode(raw: String?): List<Entry> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<Entry>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            if (id.isEmpty() || !seen.add(id)) continue
            var tools: List<String>? = null
            val toolsArr = o.optJSONArray("tools")
            if (toolsArr != null) {
                val list = ArrayList<String>()
                for (j in 0 until toolsArr.length()) {
                    val t = toolsArr.optString(j, "")
                    if (t.isNotEmpty() && t !in list) list.add(t)
                }
                tools = list
            }
            out.add(Entry(id = id, name = o.optString("name", ""), tools = tools, createdAt = o.optLong("createdAt", 0L)))
        }
        return out
    }

    /** Entries whose roster row still exists and is a custom row. A row deleted in Settings takes its entry with it. */
    fun live(entries: List<Entry>, roster: List<SubAgentDefinition>): List<Entry> {
        val ids = HashSet<String>()
        for (d in roster) if (!d.isBuiltIn) ids.add(d.id)
        return entries.filter { it.id in ids }
    }

    /**
     * The entry governing a run under the sub agent called [agentName], or null
     * when that sub agent is not agent-made.
     *
     * A running child only knows its NAME. The row that has that name now
     * decides; when no row has it any more (renamed or deleted in Settings
     * while the child runs) the name the agent saved the entry under still
     * matches, so a rename cannot lift the allowlist off a run in flight.
     */
    fun entryFor(agentName: String?, roster: List<SubAgentDefinition>, entries: List<Entry>): Entry? {
        if (agentName.isNullOrBlank() || entries.isEmpty()) return null
        val key = SubAgentRoster.nameKey(agentName)
        val row = roster.firstOrNull { SubAgentRoster.nameKey(it.name) == key }
        if (row != null) {
            if (row.isBuiltIn) return null
            return entries.firstOrNull { it.id == row.id }
        }
        return entries.firstOrNull { it.name.isNotEmpty() && SubAgentRoster.nameKey(it.name) == key }
    }

    // --------------------------------------------------------------- validation

    fun normalizeName(raw: String): String = raw.trim().replace(WHITESPACE, " ")

    /** Why [name] (already normalized) cannot be used, or null. Uniqueness is checked by [plan]. */
    fun nameError(name: String): String? {
        if (name.length < NAME_MIN_LENGTH) return "`name` must be at least $NAME_MIN_LENGTH characters."
        if (name.length > SubAgentLimits.NAME_MAX_LENGTH) {
            return "`name` must be at most ${SubAgentLimits.NAME_MAX_LENGTH} characters."
        }
        if (!NAME_PATTERN.matches(name)) {
            return "`name` must start with a letter and use only ASCII letters, digits, spaces, '-' and '_' " +
                "(it is the value you pass as subagent_task.agent)."
        }
        return null
    }

    fun normalizeDescription(raw: String): String = raw.trim().replace(WHITESPACE, " ")

    fun descriptionError(description: String): String? {
        if (description.length < DESCRIPTION_MIN_LENGTH) {
            return "`description` must say when to pick this sub agent, in at least $DESCRIPTION_MIN_LENGTH characters."
        }
        if (description.length > SubAgentLimits.DESCRIPTION_MAX_LENGTH) {
            return "`description` must be at most ${SubAgentLimits.DESCRIPTION_MAX_LENGTH} characters " +
                "(it is sent with every turn of the main conversation); it is ${description.length}."
        }
        return null
    }

    fun briefError(brief: String): String? {
        if (brief.length < BRIEF_MIN_LENGTH) {
            return "`brief` is too short (${brief.length} characters, minimum $BRIEF_MIN_LENGTH). " +
                "Write the role, the method, the rules and what the report must contain."
        }
        if (brief.length > BRIEF_MAX_LENGTH) {
            return "`brief` is too long (${brief.length} characters, maximum $BRIEF_MAX_LENGTH). " +
                "Keep the standing role here and put task-specific detail in subagent_task.task."
        }
        return null
    }

    /**
     * The `tools` argument as a list of names. Accepts a JSON array, or one
     * string with names separated by commas and/or whitespace. null = not given.
     */
    fun parseTools(raw: Any?): List<String>? {
        if (raw == null || raw == JSONObject.NULL) return null
        val out = ArrayList<String>()
        if (raw is JSONArray) {
            for (i in 0 until raw.length()) {
                val t = raw.optString(i, "").trim()
                if (t.isNotEmpty() && t !in out) out.add(t)
            }
            return out
        }
        val text = raw.toString().trim()
        if (text.isEmpty()) return null
        // A model may send the array as a JSON-encoded string.
        if (text.startsWith("[")) {
            val arr = try {
                JSONArray(text)
            } catch (_: Exception) {
                null
            }
            if (arr != null) return parseTools(arr)
        }
        for (part in text.split(',', ' ', '\n', '\t', ';')) {
            val t = part.trim().trim('"', '\'', '`')
            if (t.isNotEmpty() && t !in out) out.add(t)
        }
        return out
    }

    /** Why this allowlist cannot be saved, or null. [grantable] = the tools a sub agent can have at all. */
    fun toolsError(tools: List<String>, grantable: Collection<String>): String? {
        if (tools.isEmpty()) return "`tools` must name at least one tool, or be omitted to allow every sub agent tool."
        val unknown = tools.filter { it !in grantable }
        if (unknown.isNotEmpty()) {
            return "Not available to a sub agent: ${unknown.joinToString(", ")}. " +
                "`tools` may only contain: ${grantable.joinToString(", ")}."
        }
        return null
    }

    /**
     * What is stored as the roster row's instructions: the brief, then one line
     * stating the allowlist (so the child plans around it instead of finding out
     * by refusal), then the same environment note the built-in briefs end with.
     */
    fun composeInstructions(brief: String, tools: List<String>?, environmentNote: String): String {
        val sb = StringBuilder(brief.trim())
        if (tools != null) {
            sb.append("\n\nTool access (enforced by the app): you can call only ")
            sb.append(tools.joinToString(", "))
            sb.append(". Any other tool call is refused, so plan the work around these and say in your report what you could not do without the rest.")
        }
        sb.append(environmentNote)
        return sb.toString()
    }

    // ------------------------------------------------------------------- plan

    /** A model group as the tool sees it. */
    data class Group(val id: String, val name: String)

    /** What one `subagent_define` call should do. Deciding is pure; the tool applies it. */
    sealed class Plan {
        data class Reject(val reason: String, val detail: String) : Plan()
        data class Save(val definition: SubAgentDefinition, val entry: Entry, val created: Boolean) : Plan()
        data class Remove(val id: String, val name: String) : Plan()
        object Show : Plan()
    }

    const val ACTION_DEFINE = "define"
    const val ACTION_LIST = "list"
    const val ACTION_DELETE = "delete"
    val ACTIONS: List<String> = listOf(ACTION_DEFINE, ACTION_LIST, ACTION_DELETE)

    fun plan(
        args: JSONObject,
        roster: List<SubAgentDefinition>,
        entries: List<Entry>,
        groups: List<Group>,
        grantable: Collection<String>,
        enabled: Boolean,
        isSubAgent: Boolean,
        environmentNote: String,
        now: Long,
    ): Plan {
        // Depth 1: a sub agent neither defines nor launches sub agents.
        if (isSubAgent) {
            return Plan.Reject("depth_limit", "A sub agent cannot define sub agents. Do the work yourself and report.")
        }
        if (!enabled) {
            return Plan.Reject(
                "disabled",
                "Creating sub agents is turned off in Settings > Sub Agents. Use one of the existing sub agents, " +
                    "or tell the user the switch is off if the task needs a custom one.",
            )
        }
        val action = args.optString("action", "").trim().lowercase().ifEmpty { ACTION_DEFINE }
        val mine = live(entries, roster)
        return when (action) {
            ACTION_LIST -> Plan.Show
            ACTION_DELETE -> planDelete(args, roster, mine)
            ACTION_DEFINE -> planDefine(args, roster, mine, groups, grantable, environmentNote, now)
            else -> Plan.Reject("bad_action", "Unknown action '$action'. Use one of: ${ACTIONS.joinToString(", ")}.")
        }
    }

    private fun planDelete(args: JSONObject, roster: List<SubAgentDefinition>, mine: List<Entry>): Plan {
        val name = normalizeName(args.optString("name", ""))
        if (name.isEmpty()) return Plan.Reject("bad_name", "`name` is required for action=delete.")
        val key = SubAgentRoster.nameKey(name)
        val row = roster.firstOrNull { SubAgentRoster.nameKey(it.name) == key }
            ?: return Plan.Reject("unknown_agent", "No sub agent named \"$name\".")
        if (row.isBuiltIn || mine.none { it.id == row.id }) {
            return Plan.Reject(
                "not_agent_made",
                "\"${row.name}\" was not created with this tool, so only the user can remove it (Settings > Sub Agents).",
            )
        }
        return Plan.Remove(row.id, row.name)
    }

    private fun planDefine(
        args: JSONObject,
        roster: List<SubAgentDefinition>,
        mine: List<Entry>,
        groups: List<Group>,
        grantable: Collection<String>,
        environmentNote: String,
        now: Long,
    ): Plan {
        val name = normalizeName(args.optString("name", ""))
        nameError(name)?.let { return Plan.Reject("bad_name", it) }
        val description = normalizeDescription(args.optString("description", ""))
        descriptionError(description)?.let { return Plan.Reject("bad_description", it) }
        val brief = args.optString("brief", "").trim()
        briefError(brief)?.let { return Plan.Reject("bad_brief", it) }
        val tools = parseTools(args.opt("tools"))
        if (tools != null) toolsError(tools, grantable)?.let { return Plan.Reject("bad_tools", it) }

        // Model: omitted / "auto" = Auto (the delegating model picks with model_choice).
        val wantedGroup = args.optString("model_group", "").trim()
        var groupId: String? = null
        if (wantedGroup.isNotEmpty() && !wantedGroup.equals("auto", ignoreCase = true)) {
            val g = groups.firstOrNull { it.id == wantedGroup }
                ?: groups.firstOrNull { it.name.trim().equals(wantedGroup, ignoreCase = true) }
                ?: return Plan.Reject(
                    "unknown_model_group",
                    "No model group called \"$wantedGroup\". Omit `model_group` for Auto" +
                        if (groups.isEmpty()) "." else ", or use one of: ${groups.joinToString(", ") { it.name }}.",
                )
            groupId = g.id
        }

        val key = SubAgentRoster.nameKey(name)
        val existing = roster.firstOrNull { SubAgentRoster.nameKey(it.name) == key }
        val instructions = composeInstructions(brief, tools, environmentNote)
        if (existing != null) {
            val entry = mine.firstOrNull { it.id == existing.id }
            if (existing.isBuiltIn || entry == null) {
                return Plan.Reject(
                    "name_taken",
                    "A sub agent called \"${existing.name}\" already exists and was not created with this tool. " +
                        "Pick another name, or just delegate to it with subagent_task.",
                )
            }
            // Same name, agent-made: this call replaces its definition.
            val updated = existing.copy(
                name = name,
                description = description,
                instructions = instructions,
                modelGroupId = groupId,
            )
            return Plan.Save(updated, entry.copy(name = name, tools = tools), created = false)
        }

        if (mine.size >= MAX_DEFINITIONS) {
            return Plan.Reject(
                "limit_reached",
                "There are already $MAX_DEFINITIONS agent-made sub agents (${mine.joinToString(", ") { it.name }}). " +
                    "Reuse or redefine one of them, or delete one you no longer need (action=delete).",
            )
        }
        if (roster.count { !it.isBuiltIn } >= SubAgentLimits.MAX_CUSTOM) {
            return Plan.Reject(
                "roster_full",
                "The Sub Agents list already holds its maximum of ${SubAgentLimits.MAX_CUSTOM} custom entries. " +
                    "Use an existing sub agent, or ask the user to remove one.",
            )
        }
        val created = SubAgentDefinition(
            name = name,
            description = description,
            instructions = instructions,
            modelGroupId = groupId,
            isBuiltIn = false,
            // Past every existing row; normalize() renumbers densely.
            sortOrder = Int.MAX_VALUE,
        )
        return Plan.Save(created, Entry(id = created.id, name = name, tools = tools, createdAt = now), created = true)
    }

    // ------------------------------------------------------- runtime decisions

    /** The roster the main model is offered: agent-made rows disappear while the switch is off. */
    fun offered(roster: List<SubAgentDefinition>, entries: List<Entry>, enabled: Boolean): List<SubAgentDefinition> {
        if (enabled || entries.isEmpty()) return roster
        val ids = HashSet<String>()
        for (e in entries) ids.add(e.id)
        return roster.filterNot { !it.isBuiltIn && it.id in ids }
    }

    /** Why a delegation to [def] must not start, or null. */
    fun launchRefusal(def: SubAgentDefinition, entries: List<Entry>, enabled: Boolean): String? {
        if (enabled || def.isBuiltIn) return null
        if (entries.none { it.id == def.id }) return null
        return "\"${def.name}\" is an agent-made sub agent and those are turned off in Settings > Sub Agents. " +
            "Use another sub agent, or omit `agent` for the general one."
    }

    /** The tools a run governed by [entry] keeps. No entry, or no allowlist = unchanged. */
    fun filterByAllowlist(tools: List<AgentToolDefinition>, entry: Entry?): List<AgentToolDefinition> {
        val allow = entry?.tools ?: return tools
        return tools.filter { it.name in allow }
    }

    /** The refusal text for a call to [toolName] under [entry], or null when the call may run. */
    fun allowlistRefusal(toolName: String, entry: Entry?): String? {
        val allow = entry?.tools ?: return null
        if (toolName in allow) return null
        return "Refused: $toolName is not in this sub agent's tool allowlist (${allow.joinToString(", ")}). " +
            "Carry on with the tools you have, and say in your final report what you could not do without it."
    }

    // ----------------------------------------------------------- Android side

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile private var cachedRaw: String? = null
    @Volatile private var cachedEntries: List<Entry> = emptyList()

    fun isEnabled(context: Context): Boolean = try {
        prefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
    } catch (_: Exception) {
        DEFAULT_ENABLED
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Every stored entry (parsed once per stored value; read on every schema build). */
    fun entries(context: Context): List<Entry> {
        val raw = try {
            prefs(context).getString(KEY_ENTRIES, null)
        } catch (_: Exception) {
            null
        }
        if (raw == null) return emptyList()
        if (raw == cachedRaw) return cachedEntries
        val parsed = decode(raw)
        cachedEntries = parsed
        cachedRaw = raw
        return parsed
    }

    fun saveEntries(context: Context, entries: List<Entry>) {
        // commit(): the next schema build may come from another thread right away.
        prefs(context).edit().putString(KEY_ENTRIES, encode(entries)).commit()
    }

    fun isAgentMade(context: Context, id: String): Boolean = entries(context).any { it.id == id }

    /** Settings: change (or lift, with null) the allowlist of an agent-made row. */
    fun setTools(context: Context, id: String, tools: List<String>?) {
        val all = entries(context)
        if (all.none { it.id == id }) return
        saveEntries(context, all.map { if (it.id == id) it.copy(tools = tools) else it })
    }

    /** Settings: forget the entry of a row the user deleted. */
    fun forget(context: Context, id: String) {
        val all = entries(context)
        if (all.none { it.id == id }) return
        saveEntries(context, all.filter { it.id != id })
    }

    /** Hook for the roster offered to the main model (enum of `subagent_task.agent` and the prompt roster). */
    fun offeredRoster(context: Context, roster: List<SubAgentDefinition>): List<SubAgentDefinition> {
        val all = entries(context)
        if (all.isEmpty()) return roster
        return offered(roster, all, isEnabled(context))
    }

    /** Hook for the delegation dispatcher. */
    fun launchRefusal(context: Context, def: SubAgentDefinition): String? {
        if (def.isBuiltIn) return null
        val all = entries(context)
        if (all.isEmpty()) return null
        return launchRefusal(def, all, isEnabled(context))
    }

    /**
     * Hook for the tool schema of one run. [agentName] is the sub agent a child
     * runs as (null for the main conversation, which is never narrowed);
     * [roster] is only asked for when there is something to look up.
     */
    fun toolsForRun(
        context: Context,
        agentName: String?,
        roster: () -> List<SubAgentDefinition>,
        tools: List<AgentToolDefinition>,
    ): List<AgentToolDefinition> {
        if (agentName.isNullOrBlank()) return tools
        val all = entries(context)
        if (all.isEmpty()) return tools
        return filterByAllowlist(tools, entryFor(agentName, roster(), all))
    }

    /** Hook for the tool dispatcher: the refusal for a call outside the allowlist, or null. */
    fun callRefusal(
        context: Context,
        agentName: String?,
        roster: () -> List<SubAgentDefinition>,
        toolName: String,
    ): String? {
        if (agentName.isNullOrBlank()) return null
        val all = entries(context)
        if (all.isEmpty()) return null
        return allowlistRefusal(toolName, entryFor(agentName, roster(), all))
    }
}
