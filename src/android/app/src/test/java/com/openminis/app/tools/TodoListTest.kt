package com.openminis.app.tools

import com.openminis.app.ProductionSources
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m2-todo] The task list's rules, the tool around them, and the wiring. */
class TodoListTest {

    private fun args(todos: Any?): JSONObject {
        val obj = JSONObject()
        obj.put("tool_title", "t")
        if (todos != null) obj.put("todos", todos)
        return obj
    }

    private fun item(content: String, status: String): JSONObject =
        JSONObject().put("content", content).put("status", status)

    @Test
    fun `a list arrives as an array or as a string holding one`() {
        val array = JSONArray().put(item("write tests", "in_progress")).put(item("ship", "pending"))
        val expected = listOf(TodoItem("write tests", TodoList.IN_PROGRESS), TodoItem("ship", TodoList.PENDING))
        assertEquals(expected, TodoList.parse(args(array)).items)
        assertEquals(expected, TodoList.parse(args(array.toString())).items)
    }

    @Test
    fun `the spellings models send are mapped onto three states`() {
        assertEquals(TodoList.DONE, TodoList.normalizeStatus("completed"))
        assertEquals(TodoList.DONE, TodoList.normalizeStatus(" Done "))
        assertEquals(TodoList.IN_PROGRESS, TodoList.normalizeStatus("in-progress"))
        assertEquals(TodoList.IN_PROGRESS, TodoList.normalizeStatus("In Progress"))
        assertEquals(TodoList.PENDING, TodoList.normalizeStatus(""))
        assertEquals(TodoList.PENDING, TodoList.normalizeStatus(null))
        assertNull(TodoList.normalizeStatus("cancelled"))
    }

    @Test
    fun `a bare string is a pending item and blank items are dropped`() {
        val array = JSONArray().put("read the code").put("   ").put(item("", "done"))
        assertEquals(listOf(TodoItem("read the code", TodoList.PENDING)), TodoList.parse(args(array)).items)
    }

    @Test
    fun `an unknown status is an error and names the item`() {
        val parsed = TodoList.parse(args(JSONArray().put(item("deploy", "blocked"))))
        val error = parsed.error
        assertNotNull(error)
        assertTrue(error.orEmpty().contains("blocked"))
        assertTrue(error.orEmpty().contains("deploy"))
        assertTrue(parsed.items.isEmpty())
    }

    @Test
    fun `missing todos and broken JSON are errors, an empty list is not`() {
        assertNotNull(TodoList.parse(args(null)).error)
        assertNotNull(TodoList.parse(args("[{")).error)
        val empty = TodoList.parse(args(JSONArray()))
        assertNull(empty.error)
        assertTrue(empty.items.isEmpty())
    }

    @Test
    fun `too many items is refused and long text is cut`() {
        val many = JSONArray()
        for (i in 0..TodoList.MAX_ITEMS) many.put(item("step $i", "pending"))
        assertNotNull(TodoList.parse(args(many)).error)

        val long = TodoList.parse(args(JSONArray().put(item("x".repeat(500), "pending")))).items.single()
        assertEquals(TodoList.MAX_CONTENT_CHARS, long.content.length)
    }

    @Test
    fun `the result reads the list back with its progress`() {
        val items = listOf(
            TodoItem("a", TodoList.DONE),
            TodoItem("b", TodoList.IN_PROGRESS),
            TodoItem("c", TodoList.PENDING),
        )
        assertEquals("Todo list updated: 1 of 3 done.\n[x] a\n[>] b\n[ ] c", TodoList.render(items))
        assertEquals("Todo list cleared.", TodoList.render(emptyList()))
        assertTrue(TodoList.render(listOf(TodoItem("a", TodoList.DONE))).contains("finished"))
    }

    @Test
    fun `the card headline is the step in hand, then the next one, then nothing`() {
        val a = TodoItem("a", TodoList.DONE)
        val b = TodoItem("b", TodoList.PENDING)
        val c = TodoItem("c", TodoList.IN_PROGRESS)
        assertEquals(c, TodoList.headline(listOf(a, b, c)))
        assertEquals(b, TodoList.headline(listOf(a, b)))
        assertNull(TodoList.headline(listOf(a)))
    }

    @Test
    fun `a stored list round-trips and a damaged one reads as empty`() {
        val items = listOf(TodoItem("a \"quoted\" step", TodoList.DONE), TodoItem("b", TodoList.PENDING))
        assertEquals(items, TodoList.decode(TodoList.encode(items)))
        assertTrue(TodoList.decode("not json").isEmpty())
        assertTrue(TodoList.decode(null).isEmpty())
    }

    @Test
    fun `the tool replaces the conversation's list and a bad call leaves it alone`() {
        val session = "todo-test-" + System.nanoTime()
        val first = TodoWriteTool.execute(
            args(JSONArray().put(item("one", "in_progress")).put(item("two", "pending"))).toString(),
            session,
            null,
            false,
        )
        assertTrue(first.output, first.success)
        assertEquals(2, TodoStore.get(session).size)
        assertEquals(TodoStore.get(session), TodoStore.lists.value[session])

        val bad = TodoWriteTool.execute(args(JSONArray().put(item("one", "nope"))).toString(), session, null, false)
        assertFalse(bad.success)
        assertEquals(2, TodoStore.get(session).size)

        val second = TodoWriteTool.execute(args(JSONArray().put(item("one", "done"))).toString(), session, null, false)
        assertTrue(second.success)
        assertEquals(listOf(TodoItem("one", TodoList.DONE)), TodoStore.get(session))

        assertTrue(TodoWriteTool.execute(args("[]").toString(), session, null, false).success)
        assertTrue(TodoStore.get(session).isEmpty())
    }

    // ------------------------------------------------- [T-coding-m10-todo]

    @Test
    fun `more status spellings are understood and unknown ones still are not`() {
        assertEquals(TodoList.DONE, TodoList.normalizeStatus("finished"))
        assertEquals(TodoList.DONE, TodoList.normalizeStatus("Complete"))
        assertEquals(TodoList.DONE, TodoList.normalizeStatus("checked"))
        assertEquals(TodoList.IN_PROGRESS, TodoList.normalizeStatus("doing"))
        assertEquals(TodoList.IN_PROGRESS, TodoList.normalizeStatus("active"))
        assertEquals(TodoList.IN_PROGRESS, TodoList.normalizeStatus("started"))
        assertEquals(TodoList.IN_PROGRESS, TodoList.normalizeStatus("WIP"))
        assertEquals(TodoList.PENDING, TodoList.normalizeStatus("todo"))
        assertEquals(TodoList.PENDING, TodoList.normalizeStatus("open"))
        assertEquals(TodoList.PENDING, TodoList.normalizeStatus("not started"))
        assertEquals(TodoList.PENDING, TodoList.normalizeStatus("to-do"))
        assertNull(TodoList.normalizeStatus("blocked"))
        assertNull(TodoList.normalizeStatus("skipped"))
    }

    @Test
    fun `field aliases and a boolean done flag are read`() {
        val array = JSONArray()
            .put(JSONObject().put("task", "one").put("state", "completed"))
            .put(JSONObject().put("title", "two").put("status", "doing"))
            .put(JSONObject().put("description", "three"))
            .put(JSONObject().put("text", "four").put("done", true))
            .put(JSONObject().put("content", "five").put("completed", false))
        val expected = listOf(
            TodoItem("one", TodoList.DONE),
            TodoItem("two", TodoList.IN_PROGRESS),
            TodoItem("three", TodoList.PENDING),
            TodoItem("four", TodoList.DONE),
            TodoItem("five", TodoList.PENDING),
        )
        val parsed = TodoList.parse(args(array))
        assertNull(parsed.error)
        assertEquals(expected, parsed.items)
        assertTrue(parsed.notes.isEmpty())
    }

    @Test
    fun `a wrapped list is unwrapped, as an object or as a string`() {
        val inner = JSONArray().put(item("a", "done")).put(item("b", "pending"))
        val expected = listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.PENDING))
        assertEquals(expected, TodoList.parse(args(JSONObject().put("todos", inner))).items)
        assertEquals(expected, TodoList.parse(args(JSONObject().put("items", inner))).items)
        assertEquals(expected, TodoList.parse(args(JSONObject().put("items", inner).toString())).items)
        // The list under another common name, when `todos` itself is absent.
        val renamed = JSONObject().put("tool_title", "t").put("items", inner)
        assertEquals(expected, TodoList.parse(renamed).items)
        // A fenced JSON string.
        val fenced = "```json\n" + inner.toString() + "\n```"
        assertEquals(expected, TodoList.parse(args(fenced)).items)
    }

    @Test
    fun `markdown checkboxes and bullets are a last resort, prose is refused`() {
        val boxes = "- [ ] read the code\n- [x] write the fix\n* [>] run the tests\n1. [X] ship"
        assertEquals(
            listOf(
                TodoItem("read the code", TodoList.PENDING),
                TodoItem("write the fix", TodoList.DONE),
                TodoItem("run the tests", TodoList.IN_PROGRESS),
                TodoItem("ship", TodoList.DONE),
            ),
            TodoList.parse(args(boxes)).items,
        )
        assertEquals(
            listOf(TodoItem("first", TodoList.PENDING), TodoItem("second", TodoList.DONE)),
            TodoList.parse(args("[ ] first\n[x] second")).items,
        )
        assertEquals(
            listOf(TodoItem("one", TodoList.PENDING), TodoItem("two", TodoList.PENDING)),
            TodoList.parse(args("1. one\n2) two")).items,
        )
        // Checkbox text as array items, too.
        assertEquals(
            listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.PENDING)),
            TodoList.parse(args(JSONArray().put("- [x] a").put("b"))).items,
        )
        val prose = TodoList.parse(args("I will read the code and then fix it."))
        assertNotNull(prose.error)
        assertTrue(prose.error.orEmpty().contains("Expected:"))
        assertTrue(prose.items.isEmpty())
        val mixed = TodoList.parse(args("- [ ] a\nand then something else"))
        assertNotNull(mixed.error)
    }

    @Test
    fun `a second in_progress item is demoted and reported, not refused`() {
        val array = JSONArray()
            .put(item("a", "in_progress"))
            .put(item("b", "in_progress"))
            .put(item("c", "done"))
            .put(item("d", "doing"))
        val parsed = TodoList.parse(args(array))
        assertNull(parsed.error)
        assertEquals(
            listOf(
                TodoItem("a", TodoList.IN_PROGRESS),
                TodoItem("b", TodoList.PENDING),
                TodoItem("c", TodoList.DONE),
                TodoItem("d", TodoList.PENDING),
            ),
            parsed.items,
        )
        assertEquals(1, parsed.notes.size)
        assertTrue(parsed.notes[0].contains("in_progress"))

        val session = "todo-test-single-" + System.nanoTime()
        val result = TodoWriteTool.execute(args(array).toString(), session, null, false)
        assertTrue(result.success)
        assertTrue(result.output, result.output.contains("only one item can be in_progress"))
        assertTrue(result.output.startsWith("Todo list updated: 1 of 4 done."))

        val untouched = listOf(TodoItem("a", TodoList.IN_PROGRESS), TodoItem("b", TodoList.PENDING))
        assertTrue(TodoList.singleInProgress(untouched) === untouched)
    }

    @Test
    fun `errors show the expected shape`() {
        assertTrue(TodoList.parse(args(null)).error.orEmpty().contains(TodoList.EXPECTED_SHAPE))
        assertTrue(TodoList.parse(args("[{")).error.orEmpty().contains(TodoList.EXPECTED_SHAPE))
        assertTrue(TodoList.parse(args(42)).error.orEmpty().contains(TodoList.EXPECTED_SHAPE))
        // The shape itself is a valid call.
        val shape = JSONObject(TodoList.EXPECTED_SHAPE.removePrefix("Expected: "))
        assertEquals(3, TodoList.parse(shape).items.size)
    }

    @Test
    fun `ticking, unticking and removing an item`() {
        val items = listOf(
            TodoItem("a", TodoList.PENDING),
            TodoItem("b", TodoList.IN_PROGRESS),
            TodoItem("c", TodoList.DONE),
        )
        assertEquals(TodoList.DONE, TodoList.toggled(items, 0)[0].status)
        assertEquals(TodoList.DONE, TodoList.toggled(items, 1)[1].status)
        assertEquals(TodoList.PENDING, TodoList.toggled(items, 2)[2].status)
        assertEquals(items, TodoList.toggled(items, 7))
        assertEquals(items, TodoList.toggled(items, -1))
        assertEquals(listOf(items[0], items[2]), TodoList.removedAt(items, 1))
        assertEquals(items, TodoList.removedAt(items, 3))
        // The original list is never modified in place.
        assertEquals(TodoList.PENDING, items[0].status)
    }

    @Test
    fun `finished, progress and outdated`() {
        val open = listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.PENDING))
        val finished = listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.DONE))
        assertFalse(TodoList.allDone(open))
        assertTrue(TodoList.allDone(finished))
        assertFalse(TodoList.allDone(emptyList()))
        assertEquals(0.5f, TodoList.progress(open), 0.0001f)
        assertEquals(0f, TodoList.progress(emptyList()), 0.0001f)

        assertFalse(TodoList.isStale(open, null))
        assertFalse(TodoList.isStale(open, TodoMeta(turnsSinceWrite = TodoList.STALE_AFTER_TURNS - 1)))
        assertTrue(TodoList.isStale(open, TodoMeta(turnsSinceWrite = TodoList.STALE_AFTER_TURNS)))
        assertFalse("a finished list is cleared, not called outdated", TodoList.isStale(finished, TodoMeta(turnsSinceWrite = 99)))
        assertFalse(TodoList.isStale(emptyList(), TodoMeta(turnsSinceWrite = 99)))
    }

    @Test
    fun `the list's side data round-trips and a damaged one reads as fresh`() {
        val meta = TodoMeta(userEdited = true, turnsSinceWrite = 4)
        assertEquals(meta, TodoList.decodeMeta(TodoList.encodeMeta(meta)))
        assertEquals(TodoMeta(), TodoList.decodeMeta(TodoList.encodeMeta(TodoMeta())))
        assertEquals(TodoMeta(), TodoList.decodeMeta(null))
        assertEquals(TodoMeta(), TodoList.decodeMeta("garbage"))
        assertEquals(TodoMeta(), TodoList.decodeMeta("1,x"))
        assertEquals(0, TodoList.decodeMeta("0,-5").turnsSinceWrite)
    }

    @Test
    fun `the result tells the model when the user changed the list`() {
        val now = listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.IN_PROGRESS))
        val plain = TodoList.renderResult(now, emptyList(), null)
        assertEquals(TodoList.render(now), plain)

        val before = listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.DONE))
        val edited = TodoList.renderResult(now, emptyList(), before)
        assertTrue(edited.startsWith(TodoList.render(now)))
        assertTrue(edited.contains("the user edited the list by hand"))
        assertTrue(edited.contains("[x] b"))

        // The model sent exactly what the user left: nothing to report.
        assertEquals(TodoList.render(now), TodoList.renderResult(now, emptyList(), now))
        assertTrue(TodoList.renderResult(now, emptyList(), emptyList()).contains("cleared the list by hand"))
        assertTrue(TodoList.renderResult(now, listOf("Note: x"), null).endsWith("\nNote: x"))
    }

    @Test
    fun `a user edit is reported once, on the model's next write`() {
        val session = "todo-test-edit-" + System.nanoTime()
        val write = args(JSONArray().put(item("one", "in_progress")).put(item("two", "pending"))).toString()
        assertTrue(TodoWriteTool.execute(write, session, null, false).success)
        assertFalse(TodoStore.metaOf(session).userEdited)

        TodoStore.userEdit(null, session, TodoList.toggled(TodoStore.get(session), 1))
        assertTrue(TodoStore.metaOf(session).userEdited)
        assertEquals(TodoList.DONE, TodoStore.get(session)[1].status)

        val second = TodoWriteTool.execute(write, session, null, false)
        assertTrue(second.success)
        assertTrue(second.output, second.output.contains("the user edited the list by hand"))
        assertTrue(second.output.contains("[x] two"))
        assertFalse("the model's write makes the list its own again", TodoStore.metaOf(session).userEdited)

        val third = TodoWriteTool.execute(write, session, null, false)
        assertFalse(third.output.contains("by hand"))

        // A failed call neither changes the list nor uses up the notice.
        TodoStore.userEdit(null, session, TodoList.removedAt(TodoStore.get(session), 0))
        assertFalse(TodoWriteTool.execute(args(JSONArray().put(item("one", "nope"))).toString(), session, null, false).success)
        assertTrue(TodoStore.metaOf(session).userEdited)
        assertEquals(1, TodoStore.get(session).size)

        // Cleared by the user: the model hears that as well.
        TodoStore.userEdit(null, session, emptyList())
        assertTrue(TodoStore.get(session).isEmpty())
        assertTrue(TodoWriteTool.execute(write, session, null, false).output.contains("cleared the list by hand"))
        TodoStore.remove(null, session)
    }

    @Test
    fun `user turns age an unfinished list and clear a finished one`() {
        val session = "todo-test-turns-" + System.nanoTime()
        TodoStore.onUserTurn(null, session)
        assertTrue("no list, nothing to count", TodoStore.lists.value[session] == null)

        TodoStore.set(null, session, listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.PENDING)), false)
        for (i in 1..TodoList.STALE_AFTER_TURNS + 2) TodoStore.onUserTurn(null, session)
        assertEquals(TodoList.STALE_AFTER_TURNS, TodoStore.metaOf(session).turnsSinceWrite)
        assertTrue(TodoList.isStale(TodoStore.get(session), TodoStore.metaOf(session)))

        // A user tick does not make it current; a model write does.
        TodoStore.userEdit(null, session, TodoStore.get(session))
        assertEquals(TodoList.STALE_AFTER_TURNS, TodoStore.metaOf(session).turnsSinceWrite)
        TodoStore.set(null, session, listOf(TodoItem("a", TodoList.DONE), TodoItem("b", TodoList.DONE)), false)
        assertEquals(TodoMeta(), TodoStore.metaOf(session))

        // Everything done: the next user message clears it.
        TodoStore.onUserTurn(null, session)
        assertTrue(TodoStore.get(session).isEmpty())
        assertNull(TodoStore.lists.value[session])
        assertNull(TodoStore.meta.value[session])
    }

    @Test
    fun `removing a conversation forgets its list`() {
        val session = "todo-test-remove-" + System.nanoTime()
        TodoStore.set(null, session, listOf(TodoItem("a", TodoList.PENDING)), false)
        TodoStore.userEdit(null, session, TodoStore.get(session))
        TodoStore.remove(null, session)
        assertNull(TodoStore.lists.value[session])
        assertNull(TodoStore.meta.value[session])
        TodoStore.remove(null, session)
        TodoStore.remove(null, "")
    }

    @Test
    fun `the tool declares a real array and explains itself briefly`() {
        val def = TodoWriteTool.definition()
        val todos = def.parameters["todos"]
        assertNotNull(todos)
        val schema = todos!!.toJson()
        assertEquals("array", schema.getString("type"))
        val itemSchema = schema.getJSONObject("items")
        assertEquals("object", itemSchema.getString("type"))
        val status = itemSchema.getJSONObject("properties").getJSONObject("status")
        assertEquals("[\"pending\",\"in_progress\",\"done\"]", status.getJSONArray("enum").toString())
        assertEquals("ARRAY", todos.toGeminiJson().getString("type"))
        assertEquals(listOf("tool_title", "todos"), def.required)

        val text = def.description
        assertTrue(text.contains("REPLACES the whole list"))
        assertTrue(text.contains("pending, in_progress, done"))
        assertTrue(text.contains("Exactly one item is in_progress"))
        assertTrue(text.contains("\"todos\": []"))
        assertTrue("the description must stay short", text.length < 1200)
        // The literal example in the description is itself a valid call.
        val example = JSONObject(text.substringAfter("Example: "))
        val parsed = TodoList.parse(example)
        assertNull(parsed.error)
        assertEquals(3, parsed.items.size)
        assertTrue(parsed.notes.isEmpty())

        // A string holding the array is decoded to the declared array before the tool runs.
        val asString = JSONObject().put("tool_title", "t").put("todos", "[{\"content\":\"a\",\"status\":\"done\"}]")
        assertTrue(def.coerceNestedJsonStrings(asString).opt("todos") is JSONArray)
    }

    // ---------------------------------------------------------- source guards

    @Test
    fun `todo_write is offered, dispatched and shown`() {
        assertTrue(AgentTools.makeAgentTools().any { it.name == TodoWriteTool.NAME })
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val at = vm.indexOf("TodoWriteTool.execute(")
        assertTrue("the dispatcher must route todo_write", at > 0)
        assertTrue(
            "a sub agent's list must not be written to disk",
            vm.substring(at, at + 300).contains("persist = helperConfig == null"),
        )
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("SessionTodoCard(sessionId = { viewModel.currentSessionId })"))
    }

    @Test
    fun `the list is cleaned up, aged and never put in the system prompt`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val send = vm.indexOf("    fun sendMessage(text: String) {")
        assertTrue(send > 0)
        // Merge: upstream's stop-tap stamp + stats hook and the fork's
        // shadow/todo/learn hooks pushed onUserTurn past the old fixed
        // 900-char window. Pin it structurally instead: inside the public
        // sendMessage, before it hands off to the private send funnel (so
        // the list is aged before the prompt for this turn is built).
        val handoff = vm.indexOf("val outcome = sendMessage(", send)
        assertTrue(handoff > send)
        assertTrue(
            "a user turn must age or clear the list",
            vm.substring(send, handoff).contains("TodoStore.onUserTurn(context, activeSessionId)"),
        )
        val clear = vm.indexOf("fun clearChat() {")
        assertTrue(clear > 0)
        assertTrue(
            "clearing a conversation clears its list",
            vm.substring(clear, clear + 2500).contains("TodoStore.remove(context, sid)"),
        )
        val deleter = ProductionSources.read("data/session/SessionDeleter.kt")
        assertTrue(deleter.contains("TodoStore.remove(context, id)"))
        assertTrue(deleter.contains("CodingPanels.forget(id)"))

        // Prompt cache: the list reaches the model through tool results only.
        assertFalse(ProductionSources.read("agent/CodingPrompt.kt").contains("TodoStore"))
        assertFalse("the view model must not read the list back into a prompt", vm.contains("TodoStore.lists"))
        // [fork: dsh compaction] One sanctioned read: the compaction
        // summarizer input gets the live list verbatim so State survives.
        // It must stay out of the per-turn system prompt (cache) — exactly
        // one TodoStore.get, inside generateCompactSummaryWithSplitting.
        assertEquals(1, vm.split("TodoStore.get(").size - 1)
        val compactFn = vm.indexOf("private suspend fun generateCompactSummaryWithSplitting(")
        assertTrue(vm.indexOf("TodoStore.get(") > compactFn)
    }

    @Test
    fun `the card answers a panel request and lets the user edit`() {
        val card = ProductionSources.read("ui/chat/TodoCardUi.kt")
        assertTrue(card.contains("CodingPanels.request.collectAsState()"))
        assertTrue(card.contains("request.panel == CodingPanels.TODO"))
        assertTrue(card.contains("request.sessionId == id"))
        assertTrue(card.contains("CodingPanels.consume(request.seq)"))
        assertTrue(card.contains("No todo list in this conversation yet"))
        assertTrue(card.contains("TodoStore.userEdit(context, id, TodoList.toggled(items, index))"))
        assertTrue(card.contains("TodoStore.userEdit(context, id, TodoList.removedAt(items, index))"))
        assertTrue(card.contains("TodoStore.userEdit(context, id, emptyList())"))
        assertTrue(card.contains("internal fun SessionTodoCard(\n    sessionId: () -> String,\n    modifier: Modifier = Modifier,\n)"))
    }
}
