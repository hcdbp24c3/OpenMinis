package com.openminis.app.tools

import com.openminis.app.ProductionSources
import com.openminis.app.agent.CodingPanels
import com.openminis.app.agent.CodingPrompt
import com.openminis.app.agent.PlanMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m10-panels] [T-coding-m10-playbook] */
class ShowPanelToolTest {

    // ------------------------------------------------------------- schema

    @Test
    fun `the schema is two required strings with the panel names as enum`() {
        val def = ShowPanelTool.definition()
        assertEquals("show_panel", def.name)
        assertEquals(listOf("tool_title", "panel"), def.required)
        assertEquals(listOf("tool_title", "panel"), def.propertyOrdering)
        assertEquals(setOf("tool_title", "panel"), def.parameters.keys)
        val panel = def.parameters["panel"]
        assertNotNull(panel)
        assertEquals("string", panel!!.type)
        assertEquals(CodingPanels.ALL, panel.enumValues)
        for (name in CodingPanels.ALL) assertTrue(name, def.description.contains("\"" + name + "\""))
        assertTrue(def.description.length < 900)
    }

    @Test
    fun `every protocol receives the same tool with both parameters`() {
        val def = ShowPanelTool.definition()

        val openai = def.toOpenAIJson().getJSONObject("function")
        assertEquals("show_panel", openai.getString("name"))
        val openaiParams = openai.getJSONObject("parameters")
        assertEquals("string", openaiParams.getJSONObject("properties").getJSONObject("panel").getString("type"))
        assertEquals(2, openaiParams.getJSONArray("required").length())
        assertEquals(CodingPanels.ALL.size, openaiParams.getJSONObject("properties").getJSONObject("panel").getJSONArray("enum").length())

        val anthropic = def.toAnthropicJson()
        assertEquals("show_panel", anthropic.getString("name"))
        assertTrue(anthropic.getJSONObject("input_schema").getJSONObject("properties").has("panel"))

        val gemini = def.toGeminiJson()
        assertEquals("show_panel", gemini.getString("name"))
        val geminiParams = gemini.getJSONObject("parameters")
        assertEquals("STRING", geminiParams.getJSONObject("properties").getJSONObject("panel").getString("type"))
        assertEquals(2, geminiParams.getJSONArray("propertyOrdering").length())

        assertEquals(openai.getString("description"), gemini.getString("description"))
        assertEquals(openai.getString("description"), anthropic.getString("description"))
    }

    // ------------------------------------------------------------ outcome

    @Test
    fun `a known panel succeeds with a text that names it`() {
        val changes = ShowPanelTool.outcomeFor("changes", false, "s1")
        assertTrue(changes.success)
        assertEquals(CodingPanels.CHANGES, changes.panel)
        assertTrue(changes.text.startsWith("Opened the Review changes panel for the user."))

        val git = ShowPanelTool.outcomeFor("Source Control", false, "s1")
        assertTrue(git.success)
        assertEquals(CodingPanels.GIT, git.panel)
        assertTrue(git.text.startsWith("Opened the Git panel for the user."))

        val todo = ShowPanelTool.outcomeFor("tasks", false, "s1")
        assertTrue(todo.success)
        assertEquals(CodingPanels.TODO, todo.panel)
        assertEquals("Opened the todo list for the user.", todo.text)
    }

    @Test
    fun `an unknown or missing panel is an error that lists the valid ones`() {
        val bad = ShowPanelTool.outcomeFor("terminal", false, "s1")
        assertFalse(bad.success)
        assertNull(bad.panel)
        assertTrue(bad.text.contains("'terminal'"))
        assertTrue(bad.text.contains("changes, git, todo, build"))

        val missing = ShowPanelTool.outcomeFor(null, false, "s1")
        assertFalse(missing.success)
        assertNull(missing.panel)
        assertTrue(missing.text.contains("changes, git, todo, build"))
    }

    @Test
    fun `a sub agent and a blank session open nothing`() {
        val helper = ShowPanelTool.outcomeFor("git", true, "s1")
        assertFalse(helper.success)
        assertNull(helper.panel)
        assertTrue(helper.text.startsWith("Refused:"))

        val blank = ShowPanelTool.outcomeFor("git", false, "")
        assertFalse(blank.success)
        assertNull(blank.panel)
    }

    @Test
    fun `the panel argument is read leniently`() {
        assertEquals("git", ShowPanelTool.panelArg(JSONObject().put("tool_title", "t").put("panel", "git").toString()))
        assertNull(ShowPanelTool.panelArg(JSONObject().put("tool_title", "t").toString()))
        assertNull(ShowPanelTool.panelArg("not json"))
        assertNull(ShowPanelTool.panelArg(""))
    }

    @Test
    fun `execute posts the request for the given session and refuses a sub agent`() {
        val sid = "show-panel-test-exec"
        try {
            val args = JSONObject().put("tool_title", "Open git").put("panel", "git").toString()
            val ok = ShowPanelTool.execute(args, sid, false)
            assertTrue(ok.success)
            assertEquals("Open git", ok.toolTitle)
            assertTrue(ok.output.startsWith("Opened the Git panel"))
            val req = CodingPanels.request.value
            assertNotNull(req)
            assertEquals(sid, req!!.sessionId)
            assertEquals(CodingPanels.GIT, req.panel)
            CodingPanels.consume(req.seq)

            val refused = ShowPanelTool.execute(args, sid, true)
            assertFalse(refused.success)
            assertNull(CodingPanels.request.value?.takeIf { it.sessionId == sid })

            val bad = ShowPanelTool.execute("{\"panel\":\"nope\"}", sid, false)
            assertFalse(bad.success)
            assertEquals("show_panel", bad.toolTitle)
            assertNull(CodingPanels.request.value?.takeIf { it.sessionId == sid })
        } finally {
            CodingPanels.forget(sid)
        }
    }

    // ------------------------------------------------------ source guards

    @Test
    fun `the tool is registered for the main agent only and survives plan mode`() {
        val tools = AgentTools.makeAgentTools()
        val names = tools.map { it.name }
        assertTrue(names.contains(ShowPanelTool.NAME))
        assertTrue("after grep and glob", names.indexOf(ShowPanelTool.NAME) > names.indexOf(SearchTools.GLOB))
        assertFalse(AgentTools.makeAgentTools(isHelper = true).any { it.name == ShowPanelTool.NAME })
        assertTrue(PlanMode.filter(tools, true).any { it.name == ShowPanelTool.NAME })
        assertNull(PlanMode.refusalFor(ShowPanelTool.NAME, "{\"panel\":\"git\"}"))
        assertNull("always on: no settings switch may remove it", AgentToolSwitch.governing(ShowPanelTool.NAME))

        val registry = ProductionSources.read("tools/AgentTools.kt")
        val glob = registry.indexOf("add(SearchTools.globDefinition())")
        val panel = registry.indexOf("add(ShowPanelTool.definition())")
        assertTrue(glob > 0)
        assertTrue(panel > glob)
    }

    @Test
    fun `the tool is dispatched with the id the chat screen compares and has a title`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(
            vm.contains("ShowPanelTool.execute(argsJson, activeSessionId, isSubAgent = helperConfig != null)"),
        )
        assertTrue(vm.contains("\"show_panel\" -> \"Open Panel\""))
        // currentSessionId is what SessionCodingBar / SessionTodoCard receive; it must stay activeSessionId.
        val accessor = vm.substringAfter("val currentSessionId: String").substringBefore("\n\n")
        assertTrue(accessor.contains("get() = activeSessionId"))
        assertTrue(ProductionSources.read("ui/chat/ChatToolFormatting.kt").contains("\"show_panel\" -> \"Open Panel\""))
    }

    @Test
    fun `the panel slash commands are listed and dispatched as actions`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val list = vm.substringAfter("internal val availableSlashCommands: List<SlashCommand> = listOf(")
            .substringBefore("// [T-android-split-chat] filteredSlashCommands")
        assertTrue(list.contains("com.openminis.app.agent.PanelCommands.ALL.map { c ->"))
        val fn = vm.substringAfter("fun executeSlashCommand(cmd: SlashCommand, currentInput: String = \"\"): String {")
            .substringBefore("/** Toggle memory writes on/off")
        assertTrue(
            fn.contains("in com.openminis.app.agent.PanelCommands.IDS -> com.openminis.app.agent.CodingPanels.open(currentSessionId, cmd.id)"),
        )
    }

    @Test
    fun `the static prompt explains every coding tool before the runtime context`() {
        val playbook = CodingPrompt.TOOL_PLAYBOOK
        for (tool in listOf("todo_write", "turn_changes", "show_panel", "grep", "glob", "file_undo", "shell_execute")) {
            assertTrue(tool, playbook.contains(tool))
        }
        for (panel in CodingPanels.ALL) assertTrue(panel, playbook.contains("panel \"" + panel + "\""))
        for (slash in listOf("/changes", "/git", "/todo", "/plan")) assertTrue(slash, playbook.contains(slash))
        assertTrue(playbook.contains("ignore this for ordinary chat"))
        assertFalse("no Kotlin interpolation in the cached text", playbook.contains("$"))
        assertTrue("short enough for a weak model to keep in mind", playbook.length < 1900)
        assertTrue(CodingPrompt.BASE_SECTION.endsWith(playbook))

        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val section = vm.indexOf("\${com.openminis.app.agent.CodingPrompt.BASE_SECTION}")
        val runtime = vm.indexOf("append(\"\\n\\nRuntime context:\\n\")")
        assertTrue(section > 0)
        assertTrue("the playbook rides in the cached head", section < runtime)
        // Nothing provider-specific may decide whether the section is sent.
        val prompt = ProductionSources.read("agent/CodingPrompt.kt")
        assertTrue(prompt.contains("const val TOOL_PLAYBOOK: String ="))
        assertTrue(prompt.contains("const val BASE_SECTION: String ="))
    }

    @Test
    fun `turn_changes points at the panel only when there is a diff`() {
        assertEquals("x", TurnChangesTool.withPanelHint("x", null))
        val src = ProductionSources.read("tools/TurnChangesTool.kt")
        assertTrue(src.contains("withPanelHint(render(changes), changes)"))
        assertTrue(TurnChangesTool.PANEL_HINT.contains("show_panel"))
        assertTrue(TurnChangesTool.PANEL_HINT.contains("\"changes\""))
    }
}
