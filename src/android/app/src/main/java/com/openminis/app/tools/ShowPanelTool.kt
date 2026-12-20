package com.openminis.app.tools

import com.openminis.app.agent.CodingPanels
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONObject

/**
 * [T-coding-m10-panels] Lets any model open one of the coding panels for the
 * user: the turn's "Review changes" sheet, the Git sheet, or the todo card.
 *
 * Before this tool the panels opened only from chips the user had to tap, so a
 * request like "show me the changes" could at best be answered with a diff
 * pasted into the chat. The tool only posts a request to [CodingPanels]; the UI
 * that owns the panel opens it. Nothing is read or written, which is why the
 * tool stays available in plan mode.
 */
object ShowPanelTool {
    const val NAME = "show_panel"

    /** The outcome of one call, without Android types so it is unit-testable. */
    data class Outcome(val text: String, val success: Boolean, val panel: String?)

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Open a panel of this app on the user's screen. " +
            "panel=\"changes\": the Review changes panel with the diff of what this turn changed " +
            "(use when the user asks to show, open or review the changes or the diff). " +
            "panel=\"git\": the Git panel with status, staging, commit and branches " +
            "(use when the user asks to open git, source control or the commit screen). " +
            "panel=\"todo\": the todo list card (use when the user asks to see the task list). " +
            "panel=\"build\": the Build & Test dashboard (use when the user asks to see build/test status). " +
            "panel=\"prompts\": message navigation, the user's prompts in this chat (use when the user asks to jump to an earlier prompt/message). " +
            "It only opens the panel and returns no content: call turn_changes or run git when you " +
            "need to read the changes yourself. Do not call it unless the user asked to see a panel.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 3-8 word summary of what this tool call does, shown to the user (e.g. 'Open the Git panel')."),
            "panel" to AgentToolParam(
                "string",
                "Which panel to open: \"changes\", \"git\", \"todo\", \"build\" or \"prompts\".",
                enumValues = CodingPanels.ALL,
            ),
        ),
        required = listOf("tool_title", "panel"),
        propertyOrdering = listOf("tool_title", "panel"),
    )

    /** The `panel` argument of a call, or null when it is absent or the JSON is broken. */
    fun panelArg(argsJson: String): String? = try {
        val args = JSONObject(argsJson)
        if (args.has("panel") && !args.isNull("panel")) args.optString("panel", "") else null
    } catch (_: Exception) {
        null
    }

    /**
     * What a call answers, and which panel it should open ([Outcome.panel] is
     * null when nothing may open). Pure: the caller does the opening.
     */
    fun outcomeFor(rawPanel: String?, isSubAgent: Boolean, sessionId: String): Outcome {
        if (isSubAgent) {
            return Outcome(
                "Refused: a sub agent cannot open panels on the user's screen. " +
                    "Report what you found; the main conversation can open the panel.",
                false,
                null,
            )
        }
        val panel = CodingPanels.normalize(rawPanel)
            ?: return Outcome(
                "Error: unknown panel '" + (rawPanel ?: "") + "'. Valid values for `panel`: " +
                    CodingPanels.ALL.joinToString(", ") + ".",
                false,
                null,
            )
        if (sessionId.isBlank()) {
            return Outcome("Error: this conversation has no screen to open a panel on.", false, null)
        }
        return Outcome(successText(panel), true, panel)
    }

    fun successText(panel: String): String = when (panel) {
        CodingPanels.CHANGES ->
            "Opened the Review changes panel for the user. It shows the files this turn changed and their diff; " +
                "if nothing has changed yet it says so."
        CodingPanels.GIT ->
            "Opened the Git panel for the user. It works on the conversation's project directory; " +
                "if no project is set yet the panel says so."
        CodingPanels.TODO -> "Opened the todo list for the user."
        CodingPanels.BUILD -> "Opened the Build & Test dashboard for the user."
        else -> "Opened the " + CodingPanels.label(panel) + " panel for the user."
    }

    /**
     * Runs one call. [sessionId] must be the id the chat screen compares
     * against (`ChatViewModel.currentSessionId`, which is `activeSessionId`).
     */
    fun execute(argsJson: String, sessionId: String, isSubAgent: Boolean): ToolExecutionResult {
        val toolTitle = try {
            JSONObject(argsJson).optString("tool_title", NAME)
        } catch (_: Exception) {
            NAME
        }
        val outcome = outcomeFor(panelArg(argsJson), isSubAgent, sessionId)
        val panel = outcome.panel
        if (panel != null && !CodingPanels.open(sessionId, panel)) {
            return ToolExecutionResult("Error: the panel could not be opened.", false, toolTitle = toolTitle)
        }
        return ToolExecutionResult(outcome.text, outcome.success, toolTitle = toolTitle)
    }
}
