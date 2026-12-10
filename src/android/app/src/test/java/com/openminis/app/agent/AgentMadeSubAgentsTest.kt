package com.openminis.app.agent

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.SubAgentDefinition
import com.openminis.app.data.model.SubAgentLimits
import com.openminis.app.tools.AgentTools
import com.openminis.app.tools.SubAgentDefineTool
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-subagent-define] Validation, caps, serialization and enforcement of agent-made sub agents. */
class AgentMadeSubAgentsTest {

    private val grantable: List<String> = listOf("shell_execute", "file_read", "file_write", "grep", "glob", "web_fetch")
    private val groups: List<AgentMadeSubAgents.Group> = listOf(AgentMadeSubAgents.Group("g-1", "Fast Group"))
    private val goodBrief: String =
        "You write release notes from a git history. Read the log, group the changes by area, " +
            "and report the notes in full as Markdown with one section per area."
    private val goodDescription: String = "Turns a git range into grouped release notes."

    private fun builtIn(): SubAgentDefinition = SubAgentDefinition(
        id = SubAgentDefinition.BUILT_IN_ID,
        name = SubAgentDefinition.BUILT_IN_NAME,
        description = "general",
        isBuiltIn = true,
    )

    private fun custom(id: String, name: String): SubAgentDefinition =
        SubAgentDefinition(id = id, name = name, description = "custom row", isBuiltIn = false)

    private fun entry(id: String, name: String, tools: List<String>?): AgentMadeSubAgents.Entry =
        AgentMadeSubAgents.Entry(id = id, name = name, tools = tools, createdAt = 1L)

    private fun defineArgs(name: String): JSONObject = JSONObject()
        .put("action", "define")
        .put("name", name)
        .put("description", goodDescription)
        .put("brief", goodBrief)

    private fun plan(
        args: JSONObject,
        roster: List<SubAgentDefinition>,
        entries: List<AgentMadeSubAgents.Entry>,
        enabled: Boolean = true,
        isSubAgent: Boolean = false,
    ): AgentMadeSubAgents.Plan = AgentMadeSubAgents.plan(
        args = args,
        roster = roster,
        entries = entries,
        groups = groups,
        grantable = grantable,
        enabled = enabled,
        isSubAgent = isSubAgent,
        environmentNote = "\n\nENV",
        now = 42L,
    )

    private fun rejectReason(p: AgentMadeSubAgents.Plan): String? =
        if (p is AgentMadeSubAgents.Plan.Reject) p.reason else null

    // ------------------------------------------------------------ validation

    @Test
    fun `names are ascii identifiers within the roster limit`() {
        assertNull(AgentMadeSubAgents.nameError("Changelog Writer"))
        assertNull(AgentMadeSubAgents.nameError("kotlin-migration_2"))
        assertNotNull(AgentMadeSubAgents.nameError("ab"))
        assertNotNull(AgentMadeSubAgents.nameError("1st agent"))
        assertNotNull(AgentMadeSubAgents.nameError("Trợ lý"))
        assertNotNull(AgentMadeSubAgents.nameError("bad/name"))
        assertNotNull(AgentMadeSubAgents.nameError("x".repeat(SubAgentLimits.NAME_MAX_LENGTH + 1)))
        assertEquals("Changelog Writer", AgentMadeSubAgents.normalizeName("  Changelog \n  Writer "))
    }

    @Test
    fun `description and brief are bounded on both sides`() {
        assertNull(AgentMadeSubAgents.descriptionError(goodDescription))
        assertNotNull(AgentMadeSubAgents.descriptionError("too short"))
        assertNotNull(AgentMadeSubAgents.descriptionError("d".repeat(SubAgentLimits.DESCRIPTION_MAX_LENGTH + 1)))
        assertNull(AgentMadeSubAgents.briefError(goodBrief))
        assertNotNull(AgentMadeSubAgents.briefError("Do the thing."))
        assertNull(AgentMadeSubAgents.briefError("b".repeat(AgentMadeSubAgents.BRIEF_MAX_LENGTH)))
        assertNotNull(AgentMadeSubAgents.briefError("b".repeat(AgentMadeSubAgents.BRIEF_MAX_LENGTH + 1)))
    }

    @Test
    fun `the longest brief still fits the roster's instruction limit once composed`() {
        val composed = AgentMadeSubAgents.composeInstructions(
            "b".repeat(AgentMadeSubAgents.BRIEF_MAX_LENGTH),
            AgentTools.makeAgentTools(isHelper = true).map { it.name },
            CodingPrompt.SUB_AGENT_ENVIRONMENT,
        )
        assertTrue(
            "composed length ${composed.length} must fit ${SubAgentLimits.INSTRUCTIONS_MAX_LENGTH}",
            composed.length <= SubAgentLimits.INSTRUCTIONS_MAX_LENGTH,
        )
    }

    @Test
    fun `tools parse from a list, a comma string or an encoded array`() {
        assertNull(AgentMadeSubAgents.parseTools(null))
        assertNull(AgentMadeSubAgents.parseTools("  "))
        assertEquals(listOf("file_read", "grep"), AgentMadeSubAgents.parseTools("file_read, grep, file_read"))
        assertEquals(listOf("file_read", "grep"), AgentMadeSubAgents.parseTools("[\"file_read\",\"grep\"]"))
        assertEquals(listOf("file_read", "grep"), AgentMadeSubAgents.parseTools(org.json.JSONArray(listOf("file_read", "grep"))))
        assertNull(AgentMadeSubAgents.toolsError(listOf("file_read"), grantable))
        assertNotNull(AgentMadeSubAgents.toolsError(emptyList(), grantable))
        val err = AgentMadeSubAgents.toolsError(listOf("file_read", "subagent_task"), grantable)
        assertNotNull(err)
        assertTrue(err!!.contains("subagent_task"))
    }

    @Test
    fun `nothing a sub agent is denied can be granted through the allowlist`() {
        val names = SubAgentDefineTool.grantableTools()
        assertTrue(names.contains("file_read"))
        for (denied in listOf("subagent_task", SubAgentDefineTool.NAME, "memory_write", "show_panel", "user_ask")) {
            assertFalse("$denied must not be grantable", names.contains(denied))
        }
    }

    // ------------------------------------------------------------------ plan

    @Test
    fun `a valid definition is saved as an ordinary custom row plus an entry`() {
        val args = defineArgs("Changelog Writer").put("tools", "file_read, grep").put("model_group", "fast group")
        val p = plan(args, listOf(builtIn()), emptyList())
        assertTrue(p is AgentMadeSubAgents.Plan.Save)
        val save = p as AgentMadeSubAgents.Plan.Save
        assertTrue(save.created)
        assertEquals("Changelog Writer", save.definition.name)
        assertFalse(save.definition.isBuiltIn)
        assertEquals("g-1", save.definition.modelGroupId)
        assertTrue(save.definition.instructions.startsWith(goodBrief))
        assertTrue(save.definition.instructions.contains("you can call only file_read, grep"))
        assertTrue(save.definition.instructions.endsWith("ENV"))
        assertEquals(save.definition.id, save.entry.id)
        assertEquals(listOf("file_read", "grep"), save.entry.tools)
        assertEquals(42L, save.entry.createdAt)
    }

    @Test
    fun `omitting tools and model leaves the sub agent unrestricted and on auto`() {
        val p = plan(defineArgs("Changelog Writer"), listOf(builtIn()), emptyList())
        val save = p as AgentMadeSubAgents.Plan.Save
        assertNull(save.entry.tools)
        assertNull(save.definition.modelGroupId)
        assertFalse(save.definition.instructions.contains("Tool access"))
    }

    @Test
    fun `bad input is rejected with the field's reason`() {
        val roster = listOf(builtIn())
        assertEquals("bad_name", rejectReason(plan(defineArgs("x"), roster, emptyList())))
        assertEquals("bad_description", rejectReason(plan(defineArgs("Valid Name").put("description", "short"), roster, emptyList())))
        assertEquals("bad_brief", rejectReason(plan(defineArgs("Valid Name").put("brief", "short"), roster, emptyList())))
        assertEquals("bad_tools", rejectReason(plan(defineArgs("Valid Name").put("tools", "file_read, rm_rf"), roster, emptyList())))
        assertEquals(
            "unknown_model_group",
            rejectReason(plan(defineArgs("Valid Name").put("model_group", "Nope"), roster, emptyList())),
        )
        assertEquals("bad_action", rejectReason(plan(JSONObject().put("action", "launch"), roster, emptyList())))
    }

    @Test
    fun `a sub agent cannot define and the switch turns the tool off`() {
        val roster = listOf(builtIn())
        assertEquals("depth_limit", rejectReason(plan(defineArgs("Valid Name"), roster, emptyList(), isSubAgent = true)))
        assertEquals("disabled", rejectReason(plan(defineArgs("Valid Name"), roster, emptyList(), enabled = false)))
        assertEquals("disabled", rejectReason(plan(JSONObject().put("action", "list"), roster, emptyList(), enabled = false)))
    }

    @Test
    fun `built-in and user-made names cannot be taken over`() {
        val roster = listOf(builtIn(), custom("u-1", "My Translator"))
        assertEquals("name_taken", rejectReason(plan(defineArgs("my translator"), roster, emptyList())))
        assertEquals("name_taken", rejectReason(plan(defineArgs(SubAgentDefinition.BUILT_IN_NAME), roster, emptyList())))
    }

    @Test
    fun `redefining an agent-made name updates the same row`() {
        val roster = listOf(builtIn(), custom("a-1", "Changelog Writer"))
        val entries = listOf(entry("a-1", "Changelog Writer", null))
        val p = plan(defineArgs("changelog writer").put("tools", "grep"), roster, entries)
        val save = p as AgentMadeSubAgents.Plan.Save
        assertFalse(save.created)
        assertEquals("a-1", save.definition.id)
        assertEquals("a-1", save.entry.id)
        assertEquals(listOf("grep"), save.entry.tools)
        assertEquals(1L, save.entry.createdAt)
    }

    @Test
    fun `the number of agent-made definitions is capped`() {
        val roster = ArrayList<SubAgentDefinition>()
        roster.add(builtIn())
        val entries = ArrayList<AgentMadeSubAgents.Entry>()
        for (i in 1..AgentMadeSubAgents.MAX_DEFINITIONS) {
            roster.add(custom("a-$i", "Agent Made $i"))
            entries.add(entry("a-$i", "Agent Made $i", null))
        }
        assertEquals("limit_reached", rejectReason(plan(defineArgs("One Too Many"), roster, entries)))
        // Updating one of them is still allowed at the cap.
        assertTrue(plan(defineArgs("Agent Made 1"), roster, entries) is AgentMadeSubAgents.Plan.Save)
        // An entry whose row the user deleted no longer counts.
        val withoutFirst = roster.filter { it.id != "a-1" }
        assertTrue(plan(defineArgs("One Too Many"), withoutFirst, entries) is AgentMadeSubAgents.Plan.Save)
    }

    @Test
    fun `a full custom roster refuses a new definition`() {
        val roster = ArrayList<SubAgentDefinition>()
        roster.add(builtIn())
        for (i in 1..SubAgentLimits.MAX_CUSTOM) roster.add(custom("u-$i", "User Agent $i"))
        assertEquals("roster_full", rejectReason(plan(defineArgs("One Too Many"), roster, emptyList())))
    }

    @Test
    fun `only agent-made rows can be deleted by the tool`() {
        val roster = listOf(builtIn(), custom("u-1", "My Translator"), custom("a-1", "Changelog Writer"))
        val entries = listOf(entry("a-1", "Changelog Writer", null))
        fun del(name: String): AgentMadeSubAgents.Plan =
            plan(JSONObject().put("action", "delete").put("name", name), roster, entries)
        assertEquals("not_agent_made", rejectReason(del("My Translator")))
        assertEquals("not_agent_made", rejectReason(del(SubAgentDefinition.BUILT_IN_NAME)))
        assertEquals("unknown_agent", rejectReason(del("Nobody Here")))
        val ok = del("changelog writer")
        assertTrue(ok is AgentMadeSubAgents.Plan.Remove)
        assertEquals("a-1", (ok as AgentMadeSubAgents.Plan.Remove).id)
    }

    // --------------------------------------------------------- serialization

    @Test
    fun `entries survive a round trip and broken input is dropped`() {
        val entries = listOf(entry("a-1", "Changelog Writer", listOf("file_read", "grep")), entry("a-2", "Open One", null))
        assertEquals(entries, AgentMadeSubAgents.decode(AgentMadeSubAgents.encode(entries)))
        assertEquals(emptyList<AgentMadeSubAgents.Entry>(), AgentMadeSubAgents.decode(null))
        assertEquals(emptyList<AgentMadeSubAgents.Entry>(), AgentMadeSubAgents.decode("not json"))
        val messy = "[{\"id\":\"a-1\",\"name\":\"A\"},{\"name\":\"no id\"},7,{\"id\":\"a-1\",\"name\":\"dup\"}]"
        val decoded = AgentMadeSubAgents.decode(messy)
        assertEquals(1, decoded.size)
        assertEquals("a-1", decoded[0].id)
        assertNull(decoded[0].tools)
    }

    @Test
    fun `an empty allowlist is not the same as no allowlist`() {
        val decoded = AgentMadeSubAgents.decode(AgentMadeSubAgents.encode(listOf(entry("a-1", "A", emptyList()))))
        assertNotNull(decoded[0].tools)
        assertEquals(0, decoded[0].tools!!.size)
    }

    // ----------------------------------------------------------- enforcement

    @Test
    fun `the allowlist follows the row by id and survives a rename mid-run`() {
        val entries = listOf(entry("a-1", "Changelog Writer", listOf("grep")))
        val roster = listOf(builtIn(), custom("a-1", "Changelog Writer"), custom("u-1", "My Translator"))
        assertEquals("a-1", AgentMadeSubAgents.entryFor("changelog writer", roster, entries)?.id)
        assertNull(AgentMadeSubAgents.entryFor("My Translator", roster, entries))
        assertNull(AgentMadeSubAgents.entryFor(null, roster, entries))
        assertNull(AgentMadeSubAgents.entryFor(SubAgentDefinition.BUILT_IN_NAME, roster, entries))
        // The user renamed the row: a new run (new name) and a run in flight (old name) are both governed.
        val renamed = listOf(builtIn(), custom("a-1", "Notes Writer"))
        assertEquals("a-1", AgentMadeSubAgents.entryFor("Notes Writer", renamed, entries)?.id)
        assertEquals("a-1", AgentMadeSubAgents.entryFor("Changelog Writer", renamed, entries)?.id)
        // The old name now belongs to a row the user wrote: that row is not narrowed.
        val reused = listOf(builtIn(), custom("a-1", "Notes Writer"), custom("u-2", "Changelog Writer"))
        assertNull(AgentMadeSubAgents.entryFor("Changelog Writer", reused, entries))
    }

    @Test
    fun `an allowlist removes tools from the schema and refuses them at dispatch`() {
        val all: List<AgentToolDefinition> = AgentTools.makeAgentTools(isHelper = true)
        val limited = entry("a-1", "A", listOf("file_read", "grep"))
        val kept = AgentMadeSubAgents.filterByAllowlist(all, limited).map { it.name }
        assertEquals(listOf("file_read", "grep"), kept)
        assertEquals(all, AgentMadeSubAgents.filterByAllowlist(all, entry("a-2", "B", null)))
        assertEquals(all, AgentMadeSubAgents.filterByAllowlist(all, null))
        assertNull(AgentMadeSubAgents.allowlistRefusal("grep", limited))
        val refusal = AgentMadeSubAgents.allowlistRefusal("shell_execute", limited)
        assertNotNull(refusal)
        assertTrue(refusal!!.startsWith("Refused:"))
        assertNull(AgentMadeSubAgents.allowlistRefusal("shell_execute", null))
    }

    @Test
    fun `switching the feature off hides and blocks agent-made rows only`() {
        val made = custom("a-1", "Changelog Writer")
        val mine = custom("u-1", "My Translator")
        val roster = listOf(builtIn(), made, mine)
        val entries = listOf(entry("a-1", "Changelog Writer", null))
        assertEquals(roster, AgentMadeSubAgents.offered(roster, entries, true))
        assertEquals(listOf(builtIn().id, "u-1"), AgentMadeSubAgents.offered(roster, entries, false).map { it.id })
        assertNull(AgentMadeSubAgents.launchRefusal(made, entries, true))
        assertNotNull(AgentMadeSubAgents.launchRefusal(made, entries, false))
        assertNull(AgentMadeSubAgents.launchRefusal(mine, entries, false))
        assertNull(AgentMadeSubAgents.launchRefusal(builtIn(), entries, false))
    }

    // ------------------------------------------------------------------ tool

    private class FakeRoster(start: List<SubAgentDefinition>) : SubAgentDefineTool.Roster {
        val rows: ArrayList<SubAgentDefinition> = ArrayList(start)
        override fun subAgents(): List<SubAgentDefinition> = ArrayList(rows)
        override fun upsert(def: SubAgentDefinition) {
            val at = rows.indexOfFirst { it.id == def.id }
            if (at >= 0) rows[at] = def else rows.add(def)
        }
        override fun delete(id: String) {
            rows.removeAll { it.id == id }
        }
        override fun groups(): List<AgentMadeSubAgents.Group> = emptyList()
    }

    private class FakeStore : SubAgentDefineTool.EntryStore {
        var saved: List<AgentMadeSubAgents.Entry> = emptyList()
        override fun load(): List<AgentMadeSubAgents.Entry> = saved
        override fun save(entries: List<AgentMadeSubAgents.Entry>) {
            saved = entries
        }
    }

    private fun runTool(args: JSONObject, roster: FakeRoster, store: FakeStore, isSubAgent: Boolean = false): SubAgentDefineTool.Outcome =
        SubAgentDefineTool.run(
            argsJson = args.toString(),
            roster = roster,
            store = store,
            enabled = true,
            isSubAgent = isSubAgent,
            environmentNote = "",
            now = 7L,
        )

    @Test
    fun `define then list then delete through the tool`() {
        val roster = FakeRoster(listOf(builtIn()))
        val store = FakeStore()
        val created = runTool(defineArgs("Changelog Writer").put("tools", "file_read"), roster, store)
        assertTrue(created.text, created.success)
        val createdJson = JSONObject(created.text)
        assertEquals("created", createdJson.getString("status"))
        assertEquals(AgentMadeSubAgents.MAX_DEFINITIONS - 1, createdJson.getInt("slots_left"))
        assertTrue(createdJson.getString("next").contains("subagent_task"))
        assertEquals(2, roster.rows.size)
        assertEquals(1, store.saved.size)
        assertEquals(listOf("file_read"), store.saved[0].tools)

        val updated = runTool(defineArgs("Changelog Writer"), roster, store)
        assertEquals("updated", JSONObject(updated.text).getString("status"))
        assertEquals(2, roster.rows.size)
        assertEquals(1, store.saved.size)
        assertNull(store.saved[0].tools)

        val listed = JSONObject(runTool(JSONObject().put("action", "list"), roster, store).text)
        assertEquals(1, listed.getJSONArray("agent_made").length())
        assertEquals("Changelog Writer", listed.getJSONArray("agent_made").getJSONObject(0).getString("name"))
        assertTrue(listed.getJSONArray("tool_names").length() > 0)

        val deleted = runTool(JSONObject().put("action", "delete").put("name", "Changelog Writer"), roster, store)
        assertTrue(deleted.text, deleted.success)
        assertEquals(1, roster.rows.size)
        assertEquals(0, store.saved.size)
    }

    @Test
    fun `the tool rejects a sub agent and broken arguments without touching the roster`() {
        val roster = FakeRoster(listOf(builtIn()))
        val store = FakeStore()
        val fromChild = runTool(defineArgs("Changelog Writer"), roster, store, isSubAgent = true)
        assertFalse(fromChild.success)
        assertEquals("depth_limit", JSONObject(fromChild.text).getString("reason"))
        val broken = SubAgentDefineTool.run("not json", roster, store, true, false, "", 1L)
        assertFalse(broken.success)
        assertEquals(1, roster.rows.size)
        assertEquals(0, store.saved.size)
    }

    // ----------------------------------------------------------------- schema

    @Test
    fun `the define tool sits right after subagent_task and never reaches a sub agent`() {
        val main = AgentTools.makeAgentTools()
        val withTool = SubAgentDefineTool.withDefineTool(main, true).map { it.name }
        assertEquals(main.size + 1, withTool.size)
        assertEquals(withTool.indexOf("subagent_task") + 1, withTool.indexOf(SubAgentDefineTool.NAME))
        assertEquals(main, SubAgentDefineTool.withDefineTool(main, false))
        // No subagent_task (a sub agent, or the Sub Agents switch off) means no define tool either.
        val helper = AgentTools.makeAgentTools(isHelper = true)
        assertEquals(helper, SubAgentDefineTool.withDefineTool(helper, true))
        val noAgents = AgentTools.makeAgentTools(delegateEnabled = false)
        assertEquals(noAgents, SubAgentDefineTool.withDefineTool(noAgents, true))
        val def = SubAgentDefineTool.definition()
        assertEquals(def.parameters.keys, def.propertyOrdering!!.toSet())
        assertTrue(def.parameters.keys.containsAll(def.required))
    }

    @Test
    fun `the bundled skill parses and its id matches its path`() {
        val content = SubAgentCreatorSkill.CONTENT
        assertTrue(content.startsWith("---\nname: " + SubAgentCreatorSkill.ID + "\n"))
        assertTrue(content.contains("\nversion: " + SubAgentCreatorSkill.VERSION + "\n"))
        assertEquals("/var/minis/skills/subagent-creator/SKILL.md", SubAgentCreatorSkill.SKILL_PATH)
        assertTrue(content.contains("subagent_define"))
        assertTrue(content.contains("subagent_task"))
    }

    @Test
    fun `the hooks are wired into the chat view model`() {
        val vm = com.openminis.app.ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("SubAgentDefineTool.adjustTools(context, isHelper, helperConfig?.agentName"))
        val refusal = vm.indexOf("AgentMadeSubAgents.callRefusal(context, helperConfig?.agentName")
        val dispatch = vm.indexOf("FileReadTool.NAME -> {")
        assertTrue("the allowlist must be checked before any tool is dispatched", refusal in 1 until dispatch)
        assertTrue(vm.contains("SubAgentDefineTool.execute(argsJson, context, providerRepository, isSubAgent = helperConfig != null)"))
        assertTrue(vm.contains("AgentMadeSubAgents.launchRefusal(context, subAgent)"))
        val skills = com.openminis.app.ProductionSources.read("data/repository/SkillRepository.kt")
        assertTrue(skills.contains("com.openminis.app.agent.SubAgentCreatorSkill.CONTENT"))
    }
}
