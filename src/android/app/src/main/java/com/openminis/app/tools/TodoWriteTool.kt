package com.openminis.app.tools

import android.content.Context
import com.openminis.app.data.model.AgentSchemaNode
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONObject

/**
 * [T-coding-m2-todo] The agent's task list for multi-step work. Every call
 * carries the whole list, which keeps the tool stateless for the model and the
 * card above the composer trivially in sync.
 */
object TodoWriteTool {
    const val NAME = "todo_write"

    /**
     * [T-coding-m10-todo] Rewritten for models that follow instructions
     * literally: short sentences, one rule each, one literal example.
     */
    const val DESCRIPTION = """Write the task list for multi-step work. The user sees it as a card above the message box and can tick or remove items there.

Rules:
- Every call REPLACES the whole list. Always send ALL items with their current status, not only the changed one.
- status is one of: pending, in_progress, done.
- Exactly one item is in_progress while you are working. Set an item to done as soon as it is finished, then set the next one to in_progress.
- Use it for work with 3 or more steps, or when the user asks for several things. Do not use it for a single step or a plain question.
- Send "todos": [] to clear the list when the work is finished or abandoned.

Example: {"tool_title": "Start the fix", "todos": [{"content": "Read the code", "status": "done"}, {"content": "Write the fix", "status": "in_progress"}, {"content": "Run the tests", "status": "pending"}]}"""

    /**
     * [T-coding-m10-todo] `todos` is declared as a real array of objects, the
     * way user_ask declares `questions` ([AgentSchemaNode], rendered for every
     * provider dialect). It used to be a "string" holding JSON, which asked the
     * model to escape a JSON document inside a JSON string - the single most
     * common way weaker models broke the call. A string holding the array is
     * still accepted (AgentToolDefinition.coerceNestedJsonStrings and
     * [TodoList.parse] both decode it).
     */
    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = DESCRIPTION,
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary of what this tool call does, shown to the user (e.g. 'Mark tests as done')."),
            "todos" to AgentToolParam(
                "array",
                "The full list, every item, in order. [] clears it.",
                schema = AgentSchemaNode.Arr(
                    items = AgentSchemaNode.Obj(
                        properties = listOf(
                            "content" to AgentSchemaNode.Str("What to do, in a few words."),
                            "status" to AgentSchemaNode.Str(
                                "The item's current state.",
                                listOf(TodoList.PENDING, TodoList.IN_PROGRESS, TodoList.DONE),
                            ),
                        ),
                        required = listOf("content", "status"),
                    ),
                ),
            ),
        ),
        required = listOf("tool_title", "todos"),
        propertyOrdering = listOf("tool_title", "todos"),
    )

    fun execute(argsJson: String, sessionId: String, context: Context?, persist: Boolean): ToolExecutionResult {
        return try {
            val args = JSONObject(argsJson)
            val toolTitle = args.optString("tool_title", NAME)
            val parsed = TodoList.parse(args)
            val error = parsed.error
            if (error != null) {
                ToolExecutionResult(error, false, toolTitle = toolTitle)
            } else {
                // [T-coding-m10-todo] If the user changed the list on the card
                // since the model's last write, the result says what it was, so
                // the two do not drift apart silently. Read before the write:
                // the write resets the mark.
                val userListBefore: List<TodoItem>? =
                    if (TodoStore.metaOf(sessionId).userEdited) TodoStore.get(sessionId) else null
                TodoStore.set(context, sessionId, parsed.items, persist)
                ToolExecutionResult(
                    TodoList.renderResult(parsed.items, parsed.notes, userListBefore),
                    true,
                    toolTitle = toolTitle,
                )
            }
        } catch (e: Exception) {
            ToolExecutionResult("Error updating the todo list: ${e.message}. ${TodoList.EXPECTED_SHAPE}", false)
        }
    }
}
