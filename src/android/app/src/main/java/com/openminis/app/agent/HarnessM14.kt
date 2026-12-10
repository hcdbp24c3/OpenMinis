package com.openminis.app.agent

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.tools.ToolExecutionResult
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * [T-coding-m14-harness] The four places where the agent loop calls into the
 * M14 harness, so ChatViewModel gains one short line per place:
 *
 *  - [onLoopStart]   a run of the loop begins (a user message, a resume, a queued prompt)
 *  - [preTool]       a tool call is about to run (after the app's own refusals)
 *  - [afterTool]     a tool call returned
 *  - [turnEndReminder] the model answered without a tool call and the turn would end
 *
 * Behind them: user hooks ([HookEngine]), the verification reminder
 * ([VerificationReminder]) and the "a background job ended" note ([ShellJobs]).
 *
 * Prompt cache: none of this edits the system prompt or anything already in
 * the history. Text for the model is either part of a NEW tool result or a new
 * user-role row appended at the end, so the request prefix that was sent
 * before is sent again byte for byte.
 *
 * Every entry point swallows its own failures (cancellation aside): a broken
 * hook file or a full disk must never break a turn.
 */
object HarnessM14 {
    private const val TAG = "HarnessM14"
    private const val MAX_PAYLOAD_TEXT = 8_000

    /** Tool-call ids that passed [preTool]; only those get post_tool hooks and are tracked. */
    private val started: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val lastPromptKey = ConcurrentHashMap<String, String>()
    private val turnEndHooksRan: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun basePayload(event: String, sessionId: String, fsSessionId: String, context: Context): JSONObject {
        val payload = JSONObject()
        payload.put("event", event)
        payload.put("session_id", sessionId)
        payload.put("project_dir", SessionProject.get(context, fsSessionId) ?: SessionProject.DEFAULT_DIR)
        return payload
    }

    private fun argsObject(argsJson: String): Any = try {
        JSONObject(argsJson)
    } catch (_: Exception) {
        argsJson.take(MAX_PAYLOAD_TEXT)
    }

    /**
     * A run of the agent loop starts. Resets the per-turn state and, when
     * [promptText] is a message the user just sent (not seen before under
     * [promptKey]), runs the user_prompt hooks. Returns a reminder row to
     * append after the user's message, or null.
     */
    suspend fun onLoopStart(
        context: Context,
        sessionId: String,
        fsSessionId: String,
        isSubAgent: Boolean,
        promptText: String?,
        promptKey: String,
    ): String? {
        if (isSubAgent) return null
        return try {
            VerificationReminder.onLoopStart(sessionId)
            turnEndHooksRan.remove(sessionId)
            if (started.size > 500) started.clear()
            if (promptText.isNullOrBlank() || promptText.trimStart().startsWith("<system-reminder>")) return null
            if (lastPromptKey.size > 64) lastPromptKey.clear()
            if (lastPromptKey.put(sessionId, promptKey) == promptKey) return null
            val specs = HookEngine.matching(context, fsSessionId, false, HookConfig.USER_PROMPT, null)
            if (specs.isEmpty()) return null
            val payload = basePayload(HookConfig.USER_PROMPT, sessionId, fsSessionId, context)
            payload.put("prompt", promptText.take(MAX_PAYLOAD_TEXT))
            val outcomes = HookEngine.run(context, sessionId, fsSessionId, specs, null, payload, stopAtFirstFailure = false)
            HookMessages.promptNote(outcomes.map { it.spec to it.output })
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "[harness] onLoopStart failed: ${t.javaClass.simpleName}")
            null
        }
    }

    /** The tool-result text when a pre_tool hook blocks this call; null when the call may run. */
    suspend fun preTool(
        context: Context,
        sessionId: String,
        fsSessionId: String,
        toolId: String,
        toolName: String,
        argsJson: String,
        isSubAgent: Boolean,
    ): String? {
        try {
            val specs = HookEngine.matching(context, fsSessionId, isSubAgent, HookConfig.PRE_TOOL, toolName)
            if (specs.isNotEmpty()) {
                val payload = basePayload(HookConfig.PRE_TOOL, sessionId, fsSessionId, context)
                payload.put("tool", toolName)
                payload.put("args", argsObject(argsJson))
                val outcomes = HookEngine.run(context, sessionId, fsSessionId, specs, toolName, payload, stopAtFirstFailure = true)
                val failed = outcomes.firstOrNull { it.exitCode != 0 && !it.timedOut }
                if (failed != null) return HookMessages.blocked(failed.spec, toolName, failed.exitCode, failed.output)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "[harness] preTool failed: ${t.javaClass.simpleName}")
        }
        started.add(toolId)
        return null
    }

    /** [result] with the notes of post_tool hooks and ended background jobs appended (usually unchanged). */
    suspend fun afterTool(
        context: Context,
        sessionId: String,
        fsSessionId: String,
        toolId: String,
        toolName: String,
        argsJson: String,
        result: ToolExecutionResult,
        isSubAgent: Boolean,
    ): ToolExecutionResult {
        // A call the app refused before it ran (plan mode, allowlist, a blocking hook).
        if (!started.remove(toolId)) return result
        if (isSubAgent) return result
        return try {
            VerificationReminder.onTool(sessionId, toolName, argsJson, result.success, result.output)
            val notes = StringBuilder()
            val specs = HookEngine.matching(context, fsSessionId, false, HookConfig.POST_TOOL, toolName)
            if (specs.isNotEmpty()) {
                val payload = basePayload(HookConfig.POST_TOOL, sessionId, fsSessionId, context)
                payload.put("tool", toolName)
                payload.put("args", argsObject(argsJson))
                payload.put("success", result.success)
                payload.put("output", result.output.take(MAX_PAYLOAD_TEXT))
                val outcomes = HookEngine.run(context, sessionId, fsSessionId, specs, toolName, payload, stopAtFirstFailure = false)
                for (o in outcomes) {
                    HookMessages.postNote(o.spec, o.exitCode, o.timedOut, o.output)?.let { notes.append("\n\n").append(it) }
                }
            }
            if (toolName != com.openminis.app.tools.ShellJobTool.NAME) {
                val ended = ShellJobs.takeEndNotes(sessionId)
                if (ended.isNotEmpty()) notes.append('\n').append(ended)
            }
            if (notes.isEmpty()) result else result.copy(output = result.output + notes.toString())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "[harness] afterTool failed: ${t.javaClass.simpleName}")
            result
        }
    }

    /**
     * The model answered with no tool call and the turn would end. Returns a
     * hidden reminder to send instead (the loop then runs one more round), or
     * null to let the turn end. Bounded per run of the loop: the turn_end
     * hooks run once, the verification reminder is sent once.
     */
    suspend fun turnEndReminder(context: Context, sessionId: String, fsSessionId: String, isSubAgent: Boolean): String? {
        if (isSubAgent) return null
        return try {
            if (turnEndHooksRan.add(sessionId)) {
                val specs = HookEngine.matching(context, fsSessionId, false, HookConfig.TURN_END, null)
                if (specs.isNotEmpty()) {
                    val payload = basePayload(HookConfig.TURN_END, sessionId, fsSessionId, context)
                    val outcomes = HookEngine.run(context, sessionId, fsSessionId, specs, null, payload, stopAtFirstFailure = false)
                    if (outcomes.isNotEmpty()) {
                        // The user's own end-of-turn check ran: that is the verification.
                        VerificationReminder.markChecked(sessionId)
                        val failures = outcomes.filter { it.exitCode != 0 && !it.timedOut }
                            .map { Triple(it.spec, it.exitCode, it.output) }
                        return HookMessages.turnEndNote(failures)
                    }
                }
            }
            if (PlanMode.isOn(context, fsSessionId)) return null
            VerificationReminder.take(context, sessionId, false)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "[harness] turnEndReminder failed: ${t.javaClass.simpleName}")
            null
        }
    }
}
