package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Chunked tool-group expansion (first members + every failure, then
 * "Show remaining N tools"), the plan-cache fingerprint, the cheap row
 * equals, and the floating-bar reserve predicate over the streaming overlay.
 */
class ToolGroupChunkTest {

    private fun tool(i: Int, status: ToolBlockStatus = ToolBlockStatus.SUCCESS) = AssistantBlock(
        id = "tu$i", kind = "tool_use", toolStatus = status,
        toolName = "shell_execute", toolArgs = "{\"n\":$i}",
    )

    private fun reply() = AssistantBlock(id = "reply", kind = "text", content = "Done.\nAll good.")

    private fun message(tools: List<AssistantBlock>, id: String = "m") = ChatMessage(
        id = id, role = "assistant", content = "", toolBlocks = tools + reply(),
    )

    private fun folded(m: ChatMessage, expanded: Boolean, revealedAll: Boolean = false, limit: Int = TOOL_GROUP_REVEAL_LIMIT): List<FlatChatItem> {
        val runs = mapOf(m.id to ToolFoldPlanner.foldedRuns(m.toolBlocks, turnEnded = true))
        val key = runs.getValue(m.id).single().key
        return applyToolFolds(
            buildFlatChatItems(listOf(m)), runs,
            expanded = if (expanded) setOf(key) else emptySet(),
            revealedAll = if (revealedAll) setOf(key) else emptySet(),
            revealLimit = limit,
        )
    }

    private fun visibleToolIds(rows: List<FlatChatItem>): List<String> =
        rows.filterIsInstance<FlatChatItem.AssistantToolUse>().map { it.block.id }

    @Test
    fun `an opened run shows its first tools plus every failure, then the remaining count`() {
        val tools = (0 until 30).map { tool(it, if (it == 25) ToolBlockStatus.FAILED else ToolBlockStatus.SUCCESS) }
        val rows = folded(message(tools), expanded = true)
        // First 20, then the failure at 25, in chronological order.
        assertEquals((0 until 20).map { "tu$it" } + "tu25", visibleToolIds(rows))
        val more = rows.filterIsInstance<FlatChatItem.AssistantToolGroupMore>().single()
        assertEquals(9, more.hiddenCount)
        assertEquals("toolgroupmore", more.contentType)
        // The more row closes the run: after the last shown member, before the reply.
        val moreAt = rows.indexOf(more)
        assertEquals("tool:m:tu25", rows[moreAt - 1].key)
        assertTrue(rows[moreAt + 1].key.startsWith("mdblock:m:reply"))
        // Collapsed: no members, no more row. Revealed: everything, no more row.
        assertTrue(visibleToolIds(folded(message(tools), expanded = false)).isEmpty())
        val all = folded(message(tools), expanded = true, revealedAll = true)
        assertEquals((0 until 30).map { "tu$it" }, visibleToolIds(all))
        assertTrue(all.none { it is FlatChatItem.AssistantToolGroupMore })
    }

    @Test
    fun `the limit counts tools, and a run at the limit has nothing remaining`() {
        val six = (0 until 6).map { tool(it, if (it == 4) ToolBlockStatus.TIMEOUT else ToolBlockStatus.SUCCESS) }
        val rows = folded(message(six), expanded = true, limit = 3)
        assertEquals(listOf("tu0", "tu1", "tu2", "tu4"), visibleToolIds(rows))
        assertEquals(2, rows.filterIsInstance<FlatChatItem.AssistantToolGroupMore>().single().hiddenCount)

        val atLimit = folded(message((0 until TOOL_GROUP_REVEAL_LIMIT).map { tool(it) }), expanded = true)
        assertEquals(TOOL_GROUP_REVEAL_LIMIT, visibleToolIds(atLimit).size)
        assertTrue(atLimit.none { it is FlatChatItem.AssistantToolGroupMore })

        val oneOver = folded(message((0 until TOOL_GROUP_REVEAL_LIMIT + 1).map { tool(it) }), expanded = true)
        assertEquals(TOOL_GROUP_REVEAL_LIMIT, visibleToolIds(oneOver).size)
        assertEquals(1, oneOver.filterIsInstance<FlatChatItem.AssistantToolGroupMore>().single().hiddenCount)
    }

    @Test
    fun `thinking and notes inside the shown span stay, later ones hide with their tools`() {
        val think = AssistantBlock(id = "k", kind = "thinking", content = "hm")
        val note = AssistantBlock(id = "note", kind = "text", content = "checking")
        val m = ChatMessage(
            id = "m", role = "assistant", content = "",
            toolBlocks = listOf(think, tool(0), tool(1), note, tool(2), tool(3), tool(4), reply()),
        )
        val rows = folded(m, expanded = true, limit = 3)
        val keys = rows.map { it.key }
        assertTrue(keys.toString(), "thinking:m:k" in keys)
        assertTrue(keys.toString(), keys.any { it.startsWith("mdblock:m:note") })
        assertEquals(listOf("tu0", "tu1", "tu2"), visibleToolIds(rows))
        assertEquals(2, rows.filterIsInstance<FlatChatItem.AssistantToolGroupMore>().single().hiddenCount)
    }

    @Test
    fun `thinking before a beyond-limit failure shows with it`() {
        val think = AssistantBlock(id = "k24", kind = "thinking", content = "hm")
        val blocks = ArrayList<AssistantBlock>()
        for (i in 0 until 30) {
            if (i == 25) blocks.add(think)
            blocks.add(tool(i, if (i == 25) ToolBlockStatus.FAILED else ToolBlockStatus.SUCCESS))
        }
        val rows = folded(
            ChatMessage(id = "m", role = "assistant", content = "", toolBlocks = blocks + reply()),
            expanded = true,
        )
        val keys = rows.map { it.key }
        assertTrue(keys.toString(), "thinking:m:k24" in keys)
        assertEquals((0 until 20).map { "tu$it" } + "tu25", visibleToolIds(rows))
        // Thinking right before the failure, and the hidden count is tools.
        assertEquals(keys.indexOf("tool:m:tu25") - 1, keys.indexOf("thinking:m:k24"))
        assertEquals(9, rows.filterIsInstance<FlatChatItem.AssistantToolGroupMore>().single().hiddenCount)
    }

    @Test
    fun `controller - reveal resets on collapse, failed tap opens chunked, search opens whole`() {
        val tools = (0 until 30).map { tool(it, if (it == 25) ToolBlockStatus.FAILED else ToolBlockStatus.SUCCESS) }
        val m = message(tools)
        val rows = buildFlatChatItems(listOf(m))
        val c = ToolFoldController().apply { enabled = true }
        val key = c.fold(rows, listOf(m), emptyList())
            .filterIsInstance<FlatChatItem.AssistantToolGroup>().single().runKey

        fun shown() = visibleToolIds(c.fold(rows, listOf(m), emptyList())).size
        assertEquals(0, shown())
        c.toggle(key)
        assertEquals(21, shown())
        c.revealAll(key)
        assertEquals(30, shown())
        c.toggle(key) // collapse resets the reveal
        assertEquals(0, shown())
        c.toggle(key)
        assertEquals("reopening starts chunked again", 21, shown())

        c.toggle(key)
        c.expandFailed(key)
        assertEquals("failed tap opens chunked, failure visible", 21, shown())
        assertEquals("tu25", c.firstFailedBlockId("m", key))

        c.toggle(key)
        c.expand(key) // search: the target row must exist wherever it sits
        assertEquals(30, shown())
    }

    @Test
    fun `the plan cache hits on a republished block list and replans on a status flip`() {
        val tools = (0 until 6).map { tool(it) }
        val m = message(tools)
        val c = ToolFoldController().apply { enabled = true }
        val planned = c.runsFor(m)
        // A streaming publish: fresh list, fresh block copies, same content.
        val republished = m.copy(toolBlocks = m.toolBlocks.map { it.copy() })
        assertEquals(
            ToolFoldPlanner.planFingerprint(m),
            ToolFoldPlanner.planFingerprint(republished),
        )
        assertSame(planned, c.runsFor(republished))
        // One call flips to failed: a different fingerprint and a fresh plan.
        val flipped = m.copy(
            toolBlocks = tools.mapIndexed { i, b ->
                if (i == 3) b.copy(toolStatus = ToolBlockStatus.FAILED) else b
            } + reply(),
        )
        assertFalse(
            ToolFoldPlanner.planFingerprint(m) == ToolFoldPlanner.planFingerprint(flipped),
        )
        val replanned = c.runsFor(flipped)
        assertNotSame(planned, replanned)
        assertEquals(1, replanned.single().group.failedCount)
        assertEquals(listOf("tu3"), replanned.single().failedIds)
    }

    @Test
    fun `fold prunes plans of messages no longer present`() {
        val a = message((0 until 4).map { tool(it) }, id = "a")
        val b = message((0 until 4).map { tool(it) }, id = "b")
        val c = ToolFoldController().apply { enabled = true }
        c.fold(buildFlatChatItems(listOf(a)), listOf(a), emptyList())
        val plannedA = c.runsFor(a)
        c.fold(buildFlatChatItems(listOf(b)), listOf(b), emptyList())
        assertNotSame("a's plan was pruned with its message", plannedA, c.runsFor(a))
    }

    @Test
    fun `tool and thinking rows compare by block identity, not by walking content`() {
        val block = tool(0)
        val row = FlatChatItem.AssistantToolUse("m", block)
        assertEquals(row, FlatChatItem.AssistantToolUse("m", block))
        assertEquals(row.hashCode(), FlatChatItem.AssistantToolUse("m", block).hashCode())
        assertFalse(row == FlatChatItem.AssistantToolUse("m", block.copy()))
        assertFalse(row == FlatChatItem.AssistantToolUse("m", block, isLastCancelled = true))
        assertFalse(row == FlatChatItem.AssistantToolUse("other", block))

        val think = AssistantBlock(id = "k", kind = "thinking", content = "hm")
        val tRow = FlatChatItem.AssistantThinking("m", think, isLast = true, messageIsStreaming = false)
        assertEquals(tRow, FlatChatItem.AssistantThinking("m", think, isLast = true, messageIsStreaming = false))
        assertEquals(
            tRow.hashCode(),
            FlatChatItem.AssistantThinking("m", think, isLast = true, messageIsStreaming = false).hashCode(),
        )
        assertFalse(tRow == FlatChatItem.AssistantThinking("m", think.copy(), isLast = true, messageIsStreaming = false))
        assertFalse(tRow == FlatChatItem.AssistantThinking("m", think, isLast = false, messageIsStreaming = false))
        assertFalse(
            tRow == FlatChatItem.AssistantThinking(
                "m", think, isLast = true, messageIsStreaming = false,
                messageThinkingLevel = com.openminis.app.data.model.ThinkingLevel.HIGH,
            ),
        )
    }

    @Test
    fun `the reserve predicate over the overlay agrees with the merged list`() {
        val stored = ChatMessage(id = "m", role = "assistant", content = "", toolBlocks = emptyList())
        val compacted = stored.copy(id = "c", isCompactedHistory = true)
        val withTool = stored.copy(id = "t", toolBlocks = listOf(tool(0)))
        val delta = mapOf("m" to StreamingDelta("", listOf(tool(1)), false))
        val emptyDelta = mapOf("t" to StreamingDelta("", emptyList(), false))
        val cases = listOf(
            listOf(stored) to delta,
            listOf(stored) to emptyMap(),
            listOf(compacted) to mapOf("c" to StreamingDelta("", listOf(tool(2)), false)),
            listOf(withTool) to emptyDelta,
            listOf(compacted, stored) to delta,
        )
        for ((messages, streaming) in cases) {
            assertEquals(
                hasFloatingToolBarBlocks(mergeStreamingOverlay(messages, streaming)),
                hasFloatingToolBarBlocks(messages, streaming),
            )
        }
        assertTrue(hasFloatingToolBarBlocks(listOf(stored), delta))
        assertFalse(hasFloatingToolBarBlocks(listOf(withTool), emptyDelta))
    }

    @Test
    fun `the new fold strings exist in English and Vietnamese`() {
        val res = File(ProductionSources.mainRoot()!!, "../../../../res")
        for (locale in listOf("values", "values-vi")) {
            val text = File(res, "$locale/strings_tool_fold.xml").readText()
            for (key in listOf("tool_fold_show_remaining", "tool_fold_failed_hint")) {
                assertTrue("$locale lacks $key", text.contains("name=\"$key\""))
            }
            assertTrue("$locale count placeholder", text.contains("%1\$d"))
        }
    }

    @Test
    fun `wiring - failed tap, show-remaining row, throttled floating bar`() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("toolFold.expandFailed(item.runKey)"))
        assertTrue(screen.contains("toolFold.firstFailedBlockId(item.messageId, item.runKey)"))
        assertTrue(screen.contains("is FlatChatItem.AssistantToolGroupMore -> ToolGroupMoreRow(item) {"))
        assertTrue(screen.contains("toolFold.revealAll(item.runKey)"))
        val bar = screen.substringAfter("var lastToolBlocks by remember")
            .substringBefore("val allToolBlocks = lastToolBlocks")
        assertTrue(bar.contains(".throttleLatest(80L)"))
        assertTrue(bar.contains("withContext(Dispatchers.Default)"))
        assertTrue(bar.contains("floatingToolBarBlocks(merged)"))
        val row = ProductionSources.read("ui/chat/ToolGroupRow.kt")
        assertTrue(row.contains("onFailedTap"))
        assertFalse("no dead cancelled segment", row.contains("cancelledCount"))
    }
}
