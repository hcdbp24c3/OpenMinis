package com.openminis.app.tools

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** [T-coding-m2-todo] One line of the agent's task list. */
data class TodoItem(val content: String, val status: String)

/**
 * [T-coding-m10-todo] What the card needs to know about a list besides its
 * items: whether the user changed it by hand since the model last wrote it, and
 * how many user turns have passed since that write.
 */
data class TodoMeta(val userEdited: Boolean = false, val turnsSinceWrite: Int = 0)

/**
 * [T-coding-m2-todo] The rules of the task list: what a valid list is, how it
 * reads back to the model, and how it is stored. No Android types, so all of it
 * is unit-tested on the JVM.
 */
object TodoList {
    const val PENDING = "pending"
    const val IN_PROGRESS = "in_progress"
    const val DONE = "done"

    const val MAX_ITEMS = 30
    const val MAX_CONTENT_CHARS = 200

    /** [T-coding-m10-todo] User turns without a model write after which an unfinished list is shown as possibly outdated. */
    const val STALE_AFTER_TURNS = 3

    /** [T-coding-m10-todo] The shape a broken call is pointed back to. */
    const val EXPECTED_SHAPE =
        "Expected: {\"todos\": [{\"content\": \"Read the code\", \"status\": \"done\"}, " +
            "{\"content\": \"Write the fix\", \"status\": \"in_progress\"}, " +
            "{\"content\": \"Run the tests\", \"status\": \"pending\"}]}"

    /**
     * [notes] are things the parser repaired and the model should hear about
     * (a second in_progress item demoted, …); empty for a clean call.
     */
    data class Parsed(val items: List<TodoItem>, val error: String? = null, val notes: List<String> = emptyList())

    /** Maps the spellings models actually send onto the three states; null if unknown. */
    fun normalizeStatus(raw: String?): String? {
        val key = raw.orEmpty().trim().lowercase().replace('-', '_').replace(' ', '_')
        return when (key) {
            "", "pending", "todo", "to_do", "not_started", "open", "queued", "waiting", "planned", "new",
            "incomplete", "not_done", "unchecked", "false",
            -> PENDING
            "in_progress", "inprogress", "doing", "active", "started", "running", "current", "working",
            "ongoing", "wip", "in_process",
            -> IN_PROGRESS
            "done", "completed", "complete", "finished", "closed", "checked", "resolved", "x", "true",
            -> DONE
            else -> null
        }
    }

    private val LIST_KEYS = arrayOf("todos", "items", "tasks", "todo", "list")
    private val CONTENT_KEYS = arrayOf("content", "text", "task", "title", "description", "name", "step")
    private val STATUS_KEYS = arrayOf("status", "state")
    private val DONE_FLAG_KEYS = arrayOf("done", "completed", "checked")

    /** `- [ ] a`, `* [x] b`, `1. [>] c`, `[ ] d`: group 1 is the mark, group 2 the text. */
    private val CHECKBOX_LINE = Regex("""^\s*(?:[-*+•]|\d+[.)])?\s*\[([ xX>~✓✔*-]?)]\s*(.+)$""")

    /** `- a`, `* b`, `1. c`, `2) d`: group 1 is the text. */
    private val BULLET_LINE = Regex("""^\s*(?:[-*+•]|\d+[.)])\s+(.+)$""")

    /**
     * Reads `todos` from the tool arguments.
     *
     * [T-coding-m10-todo] Forgiving where the intent is unmistakable, because
     * weaker models get the envelope wrong far more often than the content:
     * the list may be a JSON array, a string holding one, an object wrapping
     * one (`{"todos": […]}`, `{"items": […]}`), or - last resort - markdown
     * checkbox / bullet lines; an item may be an object or a bare string; the
     * common field and status spellings are accepted; a second `in_progress`
     * item is demoted to pending and reported in [Parsed.notes]. An unknown
     * status, too many items, or text that is no list at all is still an
     * error, and the stored list is then left alone.
     */
    fun parse(args: JSONObject): Parsed {
        var raw: Any? = null
        for (key in LIST_KEYS) {
            if (args.has(key) && !args.isNull(key)) {
                raw = args.opt(key)
                break
            }
        }
        if (raw == null) {
            return Parsed(emptyList(), "Error: `todos` is required. Send the full list as a JSON array; send [] to clear it. $EXPECTED_SHAPE")
        }
        val array: JSONArray = when (raw) {
            is JSONArray -> raw
            is JSONObject -> unwrap(raw)
            is String -> {
                val text = stripCodeFence(raw)
                if (text.isBlank()) {
                    JSONArray()
                } else if (text.startsWith("[") && !CHECKBOX_LINE.matches(text.lineSequence().first())) {
                    try {
                        JSONArray(text)
                    } catch (e: Exception) {
                        return Parsed(emptyList(), "Error: `todos` is not a valid JSON array: ${e.message}. The list was NOT changed. $EXPECTED_SHAPE")
                    }
                } else if (text.startsWith("{")) {
                    try {
                        unwrap(JSONObject(text))
                    } catch (e: Exception) {
                        return Parsed(emptyList(), "Error: `todos` is not valid JSON: ${e.message}. The list was NOT changed. $EXPECTED_SHAPE")
                    }
                } else {
                    fromLines(text)
                        ?: return Parsed(emptyList(), "Error: `todos` must be a JSON array of {content, status} objects. The list was NOT changed. $EXPECTED_SHAPE")
                }
            }
            else -> return Parsed(emptyList(), "Error: `todos` must be a JSON array of {content, status} objects. The list was NOT changed. $EXPECTED_SHAPE")
        }

        val items = ArrayList<TodoItem>()
        for (i in 0 until array.length()) {
            val entry: Any? = array.opt(i)
            val content: String
            val statusRaw: String
            if (entry is JSONObject) {
                content = firstText(entry, *CONTENT_KEYS)
                statusRaw = statusOf(entry)
            } else if (entry is String) {
                val line = CHECKBOX_LINE.matchEntire(entry)
                if (line != null) {
                    content = line.groupValues[2]
                    statusRaw = statusOfMark(line.groupValues[1])
                } else {
                    content = entry
                    statusRaw = ""
                }
            } else {
                continue
            }
            val text = content.trim().replace('\n', ' ').replace('\r', ' ')
            if (text.isEmpty()) continue
            val status = normalizeStatus(statusRaw)
                ?: return Parsed(
                    emptyList(),
                    "Error: unknown status \"$statusRaw\" for \"${text.take(60)}\". Use pending, in_progress or done. " +
                        "The list was NOT changed. Leave an item out to drop it.",
                )
            items.add(TodoItem(if (text.length > MAX_CONTENT_CHARS) text.take(MAX_CONTENT_CHARS - 1) + "…" else text, status))
        }
        if (items.size > MAX_ITEMS) {
            return Parsed(
                emptyList(),
                "Error: ${items.size} items is too many (limit $MAX_ITEMS). The list was NOT changed. Group small steps together.",
            )
        }
        val notes = ArrayList<String>()
        val single = singleInProgress(items)
        if (single != items) {
            notes.add("Note: only one item can be in_progress; kept the first and set the others to pending.")
        }
        return Parsed(single, null, notes)
    }

    /** [T-coding-m10-todo] `{"todos": […]}` / `{"items": […]}` → that array; any other object is one item. */
    private fun unwrap(obj: JSONObject): JSONArray {
        for (key in LIST_KEYS) {
            val inner = obj.optJSONArray(key)
            if (inner != null) return inner
        }
        return JSONArray().put(obj)
    }

    /** [T-coding-m10-todo] Drops a ```json … ``` fence around the value. */
    private fun stripCodeFence(raw: String): String {
        val text = raw.trim()
        if (!text.startsWith("```")) return text
        val firstBreak = text.indexOf('\n')
        if (firstBreak < 0) return text
        val body = text.substring(firstBreak + 1)
        val end = body.lastIndexOf("```")
        return (if (end >= 0) body.substring(0, end) else body).trim()
    }

    /**
     * [T-coding-m10-todo] Markdown as a last resort: every non-blank line must
     * be a checkbox or a bullet / numbered line, else this is prose, not a
     * list, and the answer is null.
     */
    private fun fromLines(text: String): JSONArray? {
        val out = JSONArray()
        for (line in text.lines()) {
            if (line.isBlank()) continue
            val box = CHECKBOX_LINE.matchEntire(line)
            if (box != null) {
                out.put(JSONObject().put("content", box.groupValues[2]).put("status", statusOfMark(box.groupValues[1])))
                continue
            }
            val bullet = BULLET_LINE.matchEntire(line) ?: return null
            out.put(JSONObject().put("content", bullet.groupValues[1]).put("status", PENDING))
        }
        return if (out.length() == 0) null else out
    }

    private fun statusOfMark(mark: String): String = when (mark) {
        "", " " -> PENDING
        ">", "~", "-", "*" -> IN_PROGRESS
        else -> DONE
    }

    /** [T-coding-m10-todo] `status` / `state`, else a boolean `done` / `completed` / `checked`. */
    private fun statusOf(entry: JSONObject): String {
        for (key in STATUS_KEYS) {
            if (entry.has(key) && !entry.isNull(key)) return entry.opt(key)?.toString().orEmpty()
        }
        for (key in DONE_FLAG_KEYS) {
            if (entry.has(key) && !entry.isNull(key)) {
                val value: Any? = entry.opt(key)
                if (value is Boolean) return if (value) DONE else PENDING
            }
        }
        return ""
    }

    private fun firstText(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optString(k, "")
                if (v.isNotBlank()) return v
            }
        }
        return ""
    }

    /** [T-coding-m10-todo] At most one in_progress item: the first stays, later ones go back to pending. */
    fun singleInProgress(items: List<TodoItem>): List<TodoItem> {
        var seen = false
        var changed = false
        val out = ArrayList<TodoItem>(items.size)
        for (item in items) {
            if (item.status == IN_PROGRESS) {
                if (seen) {
                    out.add(item.copy(status = PENDING))
                    changed = true
                    continue
                }
                seen = true
            }
            out.add(item)
        }
        return if (changed) out else items
    }

    fun doneCount(items: List<TodoItem>): Int = items.count { it.status == DONE }

    /** [T-coding-m10-todo] A non-empty list with nothing left to do. */
    fun allDone(items: List<TodoItem>): Boolean = items.isNotEmpty() && items.all { it.status == DONE }

    /** [T-coding-m10-todo] 0..1 for the progress bar. */
    fun progress(items: List<TodoItem>): Float =
        if (items.isEmpty()) 0f else doneCount(items).toFloat() / items.size.toFloat()

    /**
     * [T-coding-m10-todo] An unfinished list the model has not written for
     * [STALE_AFTER_TURNS] user turns probably no longer describes what is going
     * on. A finished list is never stale: it is cleared instead.
     */
    fun isStale(items: List<TodoItem>, meta: TodoMeta?): Boolean =
        items.isNotEmpty() && !allDone(items) && (meta?.turnsSinceWrite ?: 0) >= STALE_AFTER_TURNS

    /**
     * [T-coding-m10-todo] The user tapped an item's state icon: anything not
     * done becomes done, done goes back to pending. (In progress is the
     * model's to set; a tap on it means "this is finished".)
     */
    fun toggled(items: List<TodoItem>, index: Int): List<TodoItem> {
        if (index < 0 || index >= items.size) return items
        val out = ArrayList(items)
        val item = items[index]
        out[index] = item.copy(status = if (item.status == DONE) PENDING else DONE)
        return out
    }

    /** [T-coding-m10-todo] The user removed an item. */
    fun removedAt(items: List<TodoItem>, index: Int): List<TodoItem> {
        if (index < 0 || index >= items.size) return items
        val out = ArrayList(items)
        out.removeAt(index)
        return out
    }

    /** What the collapsed card shows: the step in hand, else the next one, else null (all done). */
    fun headline(items: List<TodoItem>): TodoItem? =
        items.firstOrNull { it.status == IN_PROGRESS } ?: items.firstOrNull { it.status == PENDING }

    fun marker(status: String): String = when (status) {
        DONE -> "[x]"
        IN_PROGRESS -> "[>]"
        else -> "[ ]"
    }

    /** The tool result: the list as it now stands, so the model never has to remember it. */
    fun render(items: List<TodoItem>): String {
        if (items.isEmpty()) return "Todo list cleared."
        val done = doneCount(items)
        val sb = StringBuilder()
        sb.append("Todo list updated: ").append(done).append(" of ").append(items.size).append(" done.")
        if (done == items.size) sb.append(" Everything on it is finished.")
        for (item in items) {
            sb.append('\n').append(marker(item.status)).append(' ').append(item.content)
        }
        return sb.toString()
    }

    /**
     * [T-coding-m10-todo] The full tool result: [render], then what the parser
     * repaired, then - when the user changed the list by hand since the model
     * last wrote it - what the user's list was just before this call, so the
     * model can notice a change it has just overwritten. [userListBefore] is
     * null when the user did not touch the list.
     */
    fun renderResult(items: List<TodoItem>, notes: List<String>, userListBefore: List<TodoItem>?): String {
        val sb = StringBuilder(render(items))
        for (note in notes) sb.append('\n').append(note)
        if (userListBefore != null) {
            if (userListBefore.isEmpty()) {
                sb.append("\nNote: the user had cleared the list by hand before this call. Keep the new list only if it is still wanted.")
            } else if (userListBefore != items) {
                sb.append("\nNote: the user edited the list by hand since your last update. Just before this call it was:")
                for (item in userListBefore) {
                    sb.append('\n').append(marker(item.status)).append(' ').append(item.content)
                }
                sb.append("\nIf this call undid one of their changes, send the list again with it restored.")
            }
        }
        return sb.toString()
    }

    fun encode(items: List<TodoItem>): String {
        val array = JSONArray()
        for (item in items) {
            array.put(JSONObject().put("content", item.content).put("status", item.status))
        }
        return array.toString()
    }

    /** Tolerant on purpose: a damaged stored list reads as empty, never as a crash. */
    fun decode(stored: String?): List<TodoItem> {
        if (stored.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(stored)
            val items = ArrayList<TodoItem>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val content = obj.optString("content", "")
                val status = normalizeStatus(obj.optString("status", "")) ?: continue
                if (content.isNotBlank()) items.add(TodoItem(content, status))
            }
            items
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** [T-coding-m10-todo] "1,4" = edited by the user, 4 turns since the model's write. */
    fun encodeMeta(meta: TodoMeta): String = (if (meta.userEdited) "1" else "0") + "," + meta.turnsSinceWrite

    fun decodeMeta(stored: String?): TodoMeta {
        if (stored.isNullOrBlank()) return TodoMeta()
        val parts = stored.split(',')
        if (parts.size != 2) return TodoMeta()
        val turns = parts[1].trim().toIntOrNull() ?: return TodoMeta()
        return TodoMeta(userEdited = parts[0].trim() == "1", turnsSinceWrite = if (turns < 0) 0 else turns)
    }
}

/**
 * [T-coding-m2-todo] The task list of each conversation, held in memory for the
 * card above the composer and mirrored to SharedPreferences so it survives the
 * app being closed. One preference per conversation, removed when its list is
 * emptied.
 *
 * [T-coding-m10-todo] Next to each list sits a [TodoMeta] (preference
 * `<sessionId>#meta`): the user may now tick, remove and clear items, and the
 * card needs to know how fresh the model's last write is.
 */
object TodoStore {
    const val PREFS = "session_todos"
    internal const val META_SUFFIX = "#meta"

    private val _lists = MutableStateFlow<Map<String, List<TodoItem>>>(emptyMap())
    val lists: StateFlow<Map<String, List<TodoItem>>> = _lists.asStateFlow()

    private val _meta = MutableStateFlow<Map<String, TodoMeta>>(emptyMap())
    val meta: StateFlow<Map<String, TodoMeta>> = _meta.asStateFlow()

    fun get(sessionId: String): List<TodoItem> = _lists.value[sessionId].orEmpty()

    fun metaOf(sessionId: String): TodoMeta = _meta.value[sessionId] ?: TodoMeta()

    /**
     * Replace a conversation's list - the MODEL's write (the todo_write tool).
     * [persist] is false for a sub agent: its list lives only as long as its
     * run, and [context] may then be null.
     *
     * [T-coding-m10-todo] A model write makes the list current again: the
     * "edited by the user" mark and the turn counter are reset.
     */
    fun set(context: Context?, sessionId: String, items: List<TodoItem>, persist: Boolean) {
        write(context, sessionId, items, TodoMeta(), persist)
    }

    /**
     * [T-coding-m10-todo] The USER changed the list on the card (tick, remove,
     * clear). Stored like a model write, but marked so the next todo_write
     * result can tell the model. The turn counter is kept: ticking a box does
     * not make an abandoned list current.
     */
    fun userEdit(context: Context?, sessionId: String, items: List<TodoItem>) {
        write(context, sessionId, items, metaOf(sessionId).copy(userEdited = true), true)
    }

    /**
     * [T-coding-m10-todo] A new user message is being sent in [sessionId].
     * A finished list has served its purpose and is cleared; an unfinished one
     * is one turn older (see [TodoList.isStale]). Nothing happens without a list.
     */
    fun onUserTurn(context: Context?, sessionId: String) {
        val items = get(sessionId)
        if (items.isEmpty()) return
        if (TodoList.allDone(items)) {
            remove(context, sessionId)
            return
        }
        val old = metaOf(sessionId)
        // Past the threshold the exact number no longer matters; stop rewriting the preference.
        if (old.turnsSinceWrite >= TodoList.STALE_AFTER_TURNS) return
        write(context, sessionId, items, old.copy(turnsSinceWrite = old.turnsSinceWrite + 1), true)
    }

    /**
     * [T-coding-m10-todo] Forget a conversation's list entirely: the
     * conversation was deleted or cleared, or its finished list was dismissed.
     */
    fun remove(context: Context?, sessionId: String) {
        if (sessionId.isEmpty()) return
        _lists.update { current -> if (current.containsKey(sessionId)) current - sessionId else current }
        _meta.update { current -> if (current.containsKey(sessionId)) current - sessionId else current }
        if (context == null) return
        try {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(sessionId).remove(sessionId + META_SUFFIX).apply()
        } catch (_: Exception) {
            // Nothing stored, or the store is unavailable: nothing to forget.
        }
    }

    private fun write(context: Context?, sessionId: String, items: List<TodoItem>, meta: TodoMeta, persist: Boolean) {
        if (sessionId.isEmpty()) return
        _lists.update { current -> current + (sessionId to items) }
        _meta.update { current -> current + (sessionId to meta) }
        if (!persist || context == null) return
        try {
            val editor = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (items.isEmpty()) editor.remove(sessionId) else editor.putString(sessionId, TodoList.encode(items))
            // An emptied list keeps its mark only while the user's clearing is still news to the model.
            if (meta == TodoMeta() || (items.isEmpty() && !meta.userEdited)) {
                editor.remove(sessionId + META_SUFFIX)
            } else {
                editor.putString(sessionId + META_SUFFIX, TodoList.encodeMeta(meta))
            }
            editor.apply()
        } catch (_: Exception) {
            // The card still shows the list for this run; only the restart copy is lost.
        }
    }

    /** Bring a stored list back into memory, unless this run already has one. */
    fun ensureLoaded(context: Context, sessionId: String) {
        if (sessionId.isEmpty() || _lists.value.containsKey(sessionId)) return
        var storedMeta: String? = null
        val stored = try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            storedMeta = prefs.getString(sessionId + META_SUFFIX, null)
            prefs.getString(sessionId, null)
        } catch (_: Exception) {
            null
        }
        val items = TodoList.decode(stored)
        val loadedMeta = TodoList.decodeMeta(storedMeta)
        if (_lists.value.containsKey(sessionId)) return
        _meta.update { current -> if (current.containsKey(sessionId)) current else current + (sessionId to loadedMeta) }
        _lists.update { current -> if (current.containsKey(sessionId)) current else current + (sessionId to items) }
    }
}
