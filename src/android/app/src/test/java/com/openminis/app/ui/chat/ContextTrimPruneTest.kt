package com.openminis.app.ui.chat

import com.openminis.app.data.ContextSizeMeter
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [fork: tool-prune] Continuous tool-result budget pruning (PR level) and
 * identical-result de-duplication.
 *
 * The simulation mirrors the field chat that motivated this: a 1M window
 * at ~47% used, tool results 388.6k tokens (37.1%) from 113 medium
 * results averaging 3,439 tokens — far below every old trim trigger, so
 * nothing touched them. Here 113 distinct ~13.8k-char results (~3.3k
 * estimated tokens each) under a 160k budget must come down to ~128k
 * (80% of budget) with the newest results kept whole.
 */
class ContextTrimPruneTest {

    private val fixed = 21_000
    private val measure: (List<LLMMessage>) -> Int =
        { ContextSizeMeter.estimateTokens(it, includeReasoning = true) + fixed }

    private class FakeOffloader : ContextTrimPlanner.Offloader {
        val calls = mutableListOf<Pair<String, String>>()
        override fun offload(content: String, toolId: String, toolName: String): String {
            calls += toolId to toolName
            return "/var/minis/offloads/tools/${toolName}_$toolId.txt"
        }
    }

    private fun user(text: String, id: String) =
        LLMMessage(LLMMessage.Role.USER, text, contentParts = listOf(AgentContentPart.Text(text)), dbMessageId = id)

    private fun iteration(i: Int, result: String, tool: String = "shell_execute"): List<LLMMessage> {
        val id = "call_$i"
        val asst = LLMMessage(
            LLMMessage.Role.ASSISTANT, "",
            contentParts = listOf(
                AgentContentPart.ToolUse(id, tool, JSONObject().put("command", "run $i").put("tool_title", "step $i")),
            ),
            dbMessageId = "a$i",
        )
        val carrier = LLMMessage(
            LLMMessage.Role.USER, "",
            contentParts = listOf(AgentContentPart.ToolResult(id, tool, result)),
            dbMessageId = "r$i",
        )
        return listOf(asst, carrier)
    }

    /** ~13.8k chars of ordinary prose, distinct per iteration. */
    private fun mediumResult(i: Int): String {
        val sentence = "lorem ipsum dolor sit amet consectetur adipiscing elit "
        val body = sentence.repeat(250) // 13,750 chars
        return "step $i output\n$body\nstep $i done"
    }

    private fun results(list: List<LLMMessage>) =
        list.flatMap { it.contentParts.filterIsInstance<AgentContentPart.ToolResult>() }

    private fun dump(list: List<LLMMessage>) = list.joinToString("\n") { m ->
        "${m.role}|${m.dbMessageId}|${m.content}|${m.reasoningContent}|" + m.contentParts.joinToString(";") { p ->
            when (p) {
                is AgentContentPart.ToolUse -> "U:${p.id}:${p.name}:${p.input}"
                is AgentContentPart.ToolResult -> "R:${p.id}:${p.content}"
                is AgentContentPart.Text -> "T:${p.text}"
                else -> p.toString()
            }
        }
    }

    // ── budget sizing ────────────────────────────────────────────────────

    @Test
    fun `budget is a fifth of the window, clamped`() {
        assertEquals(160_000, ContextTrimPlanner.budgetForWindow(1_000_000))
        assertEquals(160_000, ContextTrimPlanner.budgetForWindow(2_000_000))
        assertEquals(51_200, ContextTrimPlanner.budgetForWindow(256_000))
        assertEquals(32_000, ContextTrimPlanner.budgetForWindow(128_000))
        assertEquals(32_000, ContextTrimPlanner.budgetForWindow(64_000))
    }

    // ── the 113-result simulation ────────────────────────────────────────

    @Test
    fun `113 medium results prune to the budget far below the watermark target`() {
        val history = listOf(user("do the long task", "u0")) +
            (0 until 113).flatMap { iteration(it, mediumResult(it)) }
        val wm = ContextTrimPlanner.watermarks(1_000_000, fixed, 16_384)!!
        val toolBefore = ContextTrimPlanner.toolResultTokens(history)
        assertTrue("tool tokens before: $toolBefore", toolBefore in 300_000..430_000)
        assertTrue("total is below the old target: ${measure(history)} < ${wm.target}", measure(history) < wm.target)

        val off = FakeOffloader()
        val r = ContextTrimPlanner.plan(
            history, wm.target,
            ContextTrimPlanner.Options(
                stripReasoning = false, keepRecentIterations = 3,
                toolResultBudgetTokens = ContextTrimPlanner.budgetForWindow(wm.window),
            ),
            measure, off,
        )
        val toolAfter = ContextTrimPlanner.toolResultTokens(r.messages)
        println("[tool-prune sim] tool tokens $toolBefore -> $toolAfter, total ${r.before} -> ${r.after}, steps=${r.steps}")
        assertTrue("PR fired: ${r.steps}", r.steps.any { it.startsWith("PR(") })
        assertTrue("no skeleton/collapse on a budget-only plan: ${r.steps}",
            r.steps.none { it.startsWith("SK") || it.startsWith("L4") || it.startsWith("L2L3") })
        assertTrue("tool tokens after: $toolAfter", toolAfter <= 140_000)
        assertTrue(r.reachedTarget)

        val res = results(r.messages)
        val pruned = res.filter { ContextTrimPlanner.isPrunedPlaceholder(it.content) }
        assertTrue("most older results pruned: ${pruned.size}", pruned.size in 60..110)
        assertTrue("placeholders name the spill path",
            pruned.all { it.content.contains("full output: /var/minis/offloads/tools/") })
        assertTrue("placeholders keep the first line",
            pruned.all { it.content.startsWith("step ") })
        // Newest three iterations stay whole.
        for (i in 110 until 113) {
            assertEquals(mediumResult(i), res[i].content)
        }
        // Oldest pruned first: no full result older than a pruned one
        // beyond the protected tail.
        val firstFull = res.indexOfFirst { !ContextTrimPlanner.isPrunedPlaceholder(it.content) }
        assertTrue("pruned prefix is contiguous from $firstFull",
            res.drop(firstFull).none { ContextTrimPlanner.isPrunedPlaceholder(it.content) })
    }

    @Test
    fun `budget off is the old behaviour`() {
        val history = listOf(user("do the long task", "u0")) +
            (0 until 113).flatMap { iteration(it, mediumResult(it)) }
        val wm = ContextTrimPlanner.watermarks(1_000_000, fixed, 16_384)!!
        val r = ContextTrimPlanner.plan(
            history, wm.target,
            ContextTrimPlanner.Options(stripReasoning = false, keepRecentIterations = 3),
            measure, FakeOffloader(),
        )
        assertTrue(r.state.isEmpty)
        assertTrue(r.steps.isEmpty())
        assertEquals(dump(history), dump(r.messages))
    }

    @Test
    fun `frozen prune state is prefix-stable as the history grows`() {
        val history = listOf(user("do the long task", "u0")) +
            (0 until 113).flatMap { iteration(it, mediumResult(it)) }
        val wm = ContextTrimPlanner.watermarks(1_000_000, fixed, 16_384)!!
        val off = FakeOffloader()
        val r = ContextTrimPlanner.plan(
            history, wm.target,
            ContextTrimPlanner.Options(
                stripReasoning = false, keepRecentIterations = 3,
                toolResultBudgetTokens = ContextTrimPlanner.budgetForWindow(wm.window),
            ),
            measure, off,
        )
        val grown = history + (113 until 118).flatMap { iteration(it, mediumResult(it)) }
        val again = ContextTrimPlanner.apply(grown, r.state, off)!!
        assertEquals("old bytes identical", dump(r.messages), dump(again.take(r.messages.size)))
        // New iterations arrive whole.
        assertEquals(mediumResult(117), results(again).last().content)
    }

    @Test
    fun `prune is idempotent`() {
        val history = listOf(user("task", "u0")) +
            (0 until 20).flatMap { iteration(it, mediumResult(it)) }
        val off = FakeOffloader()
        val state = ContextTrimPlanner.State(
            pruneBefore = ContextTrimPlanner.THROUGH + ContextTrimPlanner.iterations(history).last().key,
        )
        val once = ContextTrimPlanner.apply(history, state, off)!!
        val callsAfterOnce = off.calls.size
        val twice = ContextTrimPlanner.apply(once, state, off)!!
        assertEquals(dump(once), dump(twice))
        assertEquals("no second spill writes", callsAfterOnce, off.calls.size)
    }

    // ── placeholder shape ────────────────────────────────────────────────

    @Test
    fun `placeholder keeps first line, up to three error lines, and the tail`() {
        val body = buildString {
            append("build started\n")
            repeat(200) { append("compiling module number $it with some ordinary output text\n") }
            append("error: first failure\n")
            append("FAILED second\n")
            append("exception third\n")
            append("exit code 1 fourth\n")
            repeat(200) { append("more ordinary output lines after the failures here\n") }
            append("FINAL TAIL MARKER")
        }
        val history = listOf(user("task", "u0")) + iteration(0, body)
        val state = ContextTrimPlanner.State(
            pruneBefore = ContextTrimPlanner.THROUGH + ContextTrimPlanner.iterations(history).last().key,
        )
        val applied = ContextTrimPlanner.apply(history, state, FakeOffloader())!!
        val text = results(applied).single().content
        assertTrue(text.startsWith("build started"))
        assertTrue(text.contains("error: first failure"))
        assertTrue(text.contains("FAILED second"))
        assertTrue(text.contains("exception third"))
        assertFalse("fourth error line is over the cap", text.contains("exit code 1 fourth"))
        assertTrue(text.contains("FINAL TAIL MARKER"))
        assertTrue(text.contains(ContextTrimPlanner.PRUNED_MARKER))
        assertTrue(text.contains("full output: /var/minis/offloads/tools/shell_execute_call_0.txt"))
        assertTrue(text.length < 2_000)
    }

    @Test
    fun `failed spill keeps head and tail and invents no path`() {
        val body = "HEAD " + "x".repeat(10_000) + " TAIL"
        val history = listOf(user("task", "u0")) + iteration(0, body)
        val state = ContextTrimPlanner.State(
            pruneBefore = ContextTrimPlanner.THROUGH + ContextTrimPlanner.iterations(history).last().key,
        )
        val applied = ContextTrimPlanner.apply(history, state) { _, _, _ -> null }!!
        val text = results(applied).single().content
        assertTrue(text.startsWith("HEAD "))
        assertTrue(text.endsWith(" TAIL"))
        assertTrue(text.contains("could not be saved"))
        assertFalse(text.contains("/var/minis/"))
    }

    @Test
    fun `results at or under the prune size are untouched`() {
        val small = "y".repeat(ContextTrimPlanner.PRUNE_CHARS)
        val history = listOf(user("task", "u0")) + iteration(0, small)
        val state = ContextTrimPlanner.State(
            pruneBefore = ContextTrimPlanner.THROUGH + ContextTrimPlanner.iterations(history).last().key,
        )
        val applied = ContextTrimPlanner.apply(history, state, FakeOffloader())!!
        assertEquals(small, results(applied).single().content)
    }

    // ── de-duplication ───────────────────────────────────────────────────

    @Test
    fun `identical results keep the first copy whole, even with no trim state`() {
        val same = "z".repeat(5_000)
        val history = listOf(user("task", "u0")) +
            iteration(0, same) + iteration(1, "different " + "w".repeat(5_000)) + iteration(2, same)
        val applied = ContextTrimPlanner.apply(history, ContextTrimPlanner.State(), FakeOffloader())!!
        val res = results(applied)
        assertEquals("first copy byte-identical", same, res[0].content)
        assertTrue(res[1].content.startsWith("different"))
        assertEquals(
            "[duplicate tool result omitted: identical to an earlier shell_execute result, 5000 chars]",
            res[2].content,
        )
        // Prefix-stable under growth.
        val grown = history + iteration(3, same)
        val again = ContextTrimPlanner.apply(grown, ContextTrimPlanner.State(), FakeOffloader())!!
        assertEquals(dump(applied), dump(again.take(applied.size)))
        assertTrue(results(again).last().content.startsWith(ContextTrimPlanner.DUPLICATE_MARKER))
    }

    @Test
    fun `small identical results are not de-duplicated, and no duplicates means identity`() {
        val same = "z".repeat(ContextTrimPlanner.DEDUP_MIN_CHARS - 1)
        val history = listOf(user("task", "u0")) + iteration(0, same) + iteration(1, same)
        assertTrue(history === ContextTrimPlanner.apply(history, ContextTrimPlanner.State(), FakeOffloader()))
        val atThreshold = "z".repeat(ContextTrimPlanner.DEDUP_MIN_CHARS)
        val h2 = listOf(user("task", "u0")) + iteration(0, atThreshold) + iteration(1, atThreshold)
        val applied = ContextTrimPlanner.apply(h2, ContextTrimPlanner.State(), FakeOffloader())!!
        assertTrue(results(applied)[1].content.startsWith(ContextTrimPlanner.DUPLICATE_MARKER))
    }
}
