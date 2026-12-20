package com.openminis.app.tools

import android.content.Context
import com.openminis.app.agent.BuildTest
import com.openminis.app.agent.PlanMode
import com.openminis.app.agent.ShellApproval
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONObject

/**
 * [batch2-build] `build_test`: the agent-readable half of the Build & Test
 * dashboard. The dashboard sheet and this tool share [BuildTest.results], so
 * a run the user tapped is the result the agent reads, and vice versa.
 *
 *  - action=detect: the commands detected for the project (no run).
 *  - action=run: run one detected command (kind=build|test|lint picks the
 *    first of that kind; command= must match a detected command exactly —
 *    arbitrary shell stays in shell_execute). Goes through the same
 *    [ShellApproval] gate as shell_execute, so categories/grants can cover
 *    it and risky prompts still apply. Refused in plan mode.
 *  - action=status: the last result for this conversation, condensed.
 */
object BuildTestTool {
    const val NAME = "build_test"

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Build & Test dashboard for this conversation's project. " +
            "action=\"detect\" lists the build/test/lint commands detected from the project files. " +
            "action=\"run\" runs one detected command (kind=\"build\"|\"test\"|\"lint\", or command= an exact " +
            "detected command) and returns pass/fail with a condensed log; it may ask the user for " +
            "approval like shell_execute. action=\"status\" returns the last dashboard result (including " +
            "runs the user started from the panel) without running anything. Prefer this over guessing " +
            "build commands in shell_execute when the user asks to build or test the project.",
        parameters = mapOf(
            "tool_title" to AgentToolParam(
                "string",
                "A concise 3-8 word summary shown to the user (e.g. 'Run project tests').",
            ),
            "action" to AgentToolParam(
                "string",
                "\"detect\", \"run\" or \"status\".",
                enumValues = listOf("detect", "run", "status"),
            ),
            "kind" to AgentToolParam(
                "string",
                "action=run: which kind to run when command is omitted.",
                enumValues = listOf("build", "test", "lint"),
            ),
            "command" to AgentToolParam(
                "string",
                "action=run: an exact command from action=detect. Arbitrary commands are refused.",
            ),
        ),
        required = listOf("tool_title", "action"),
        propertyOrdering = listOf("tool_title", "action", "kind", "command"),
    )

    /** The detected command a run asks for, or null when it matches none. Pure. */
    fun pick(detected: List<BuildTest.Detected>, kind: String?, command: String?): BuildTest.Detected? {
        if (!command.isNullOrBlank()) return detected.firstOrNull { it.command == command.trim() }
        val wanted = when (kind?.trim()?.lowercase()) {
            "build" -> BuildTest.Kind.BUILD
            "test" -> BuildTest.Kind.TEST
            "lint" -> BuildTest.Kind.LINT
            else -> null
        } ?: return null
        return detected.firstOrNull { it.kind == wanted }
    }

    fun detectText(dir: String?, detected: List<BuildTest.Detected>): String {
        if (dir == null) {
            return "No project directory is set for this conversation yet. " +
                "Run a shell command with cwd set to the project first."
        }
        if (detected.isEmpty()) {
            return "No build/test commands detected in $dir. " +
                "Look for the project's own instructions (README, AGENTS.md, CI config)."
        }
        return "Detected in $dir:\n" + detected.joinToString("\n") {
            "- [${it.kind.name.lowercase()}] ${it.command} (${it.source})"
        }
    }

    fun statusText(sessionId: String): String {
        val result = BuildTest.lastResult(sessionId)
            ?: return "No build/test run yet in this conversation. Use action=detect, then action=run."
        return BuildTest.statusLine(result) + "\n" + result.condensedLog
    }

    suspend fun execute(
        argsJson: String,
        context: Context,
        sessionId: String,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: Exception) {
            JSONObject()
        }
        val title = args.optString("tool_title", NAME).ifBlank { NAME }
        if (isSubAgent) {
            return ToolExecutionResult(
                "Refused: a sub agent cannot use the Build & Test dashboard. " +
                    "Run checks with shell_execute, or report back to the parent conversation.",
                false, toolTitle = title,
            )
        }
        // [audit-p1] Local sandbox only: in an SSH conversation this would
        // detect/run/report on the wrong project.
        if (BuildTest.isRemote(context, sessionId)) {
            return ToolExecutionResult(BuildTest.REMOTE_MESSAGE, false, toolTitle = title)
        }
        return when (args.optString("action", "").trim().lowercase()) {
            "detect" -> {
                val (dir, detected) = BuildTest.detectFor(context, sessionId)
                ToolExecutionResult(detectText(dir, detected), true, toolTitle = title)
            }
            "status" -> ToolExecutionResult(statusText(sessionId), true, toolTitle = title)
            "run" -> {
                if (PlanMode.isOn(context, sessionId)) {
                    return ToolExecutionResult(
                        "Refused: plan mode is on, and build/test commands change files. " +
                            "Put the command in your plan instead.",
                        false, toolTitle = title,
                    )
                }
                val (dir, detected) = BuildTest.detectFor(context, sessionId)
                if (dir == null) {
                    return ToolExecutionResult(detectText(null, detected), false, toolTitle = title)
                }
                val picked = pick(
                    detected,
                    args.optString("kind", "").ifBlank { null },
                    args.optString("command", "").ifBlank { null },
                ) ?: return ToolExecutionResult(
                    "Error: no detected command matches that request.\n" + detectText(dir, detected),
                    false, toolTitle = title,
                )
                // Same gate as shell_execute: categories/grants may cover it,
                // risky/network/vault rules still prompt.
                ShellApproval.check(
                    context = context,
                    command = picked.command,
                    dir = dir,
                    isSubAgent = false,
                    grantDir = dir,
                    sessionId = sessionId,
                )?.let { return ToolExecutionResult(it, false, toolTitle = title) }
                val result = BuildTest.run(sessionId, dir, picked.command, picked.kind)
                ToolExecutionResult(
                    BuildTest.statusLine(result) + "\n" + result.condensedLog,
                    result.passed,
                    toolTitle = title,
                )
            }
            else -> ToolExecutionResult(
                "Error: action must be \"detect\", \"run\" or \"status\".",
                false, toolTitle = title,
            )
        }
    }
}
