package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The derived row data a streaming publish needs, computed off-main in the
 * flatten effect: key selection (newest / tuck tail / latest tool row) and
 * the copy maps, with unchanged maps reused by instance.
 */
class ChatRowDerivedTest {

    private fun md(messageId: String, blockId: String, index: Int, markdown: String) =
        FlatChatItem.AssistantMarkdownBlock(
            messageId = messageId, parentBlockId = blockId, rawText = markdown,
            blockIndex = index, isLastBlockOfMessage = false,
            messageIsStreaming = false, messageMarkdown = markdown,
        )

    private fun tool(messageId: String, id: String) = FlatChatItem.AssistantToolUse(
        messageId,
        AssistantBlock(id = id, kind = "tool_use", toolStatus = ToolBlockStatus.SUCCESS, toolName = "shell_execute"),
    )

    private val usage = ChatTokenUsage(10, 5, 0, 0, 100)

    @Test
    fun `newest and tuck tail keys follow the last rows`() {
        val rows = listOf(
            FlatChatItem.AssistantHeader("a"),
            md("a", "t1", 0, "Done."),
            FlatChatItem.AssistantUsage("a", usage, null),
        )
        val derived = chatRowDerived(rows)
        assertEquals("usage:a", derived.newestKey)
        // The capsule is always visible: the usage row is the tuck tail.
        assertEquals("usage:a", derived.tuckTailKey)
        assertNull(derived.latestToolRowKey)

        // No usage: the row holds only quick actions, the text above tucks,
        // but the usage row is still the newest.
        val noUsage = chatRowDerived(rows.dropLast(1) + FlatChatItem.AssistantUsage("a", null, null))
        assertEquals("usage:a", noUsage.newestKey)
        assertEquals(rows[1].key, noUsage.tuckTailKey)

        val empty = chatRowDerived(emptyList())
        assertNull(empty.newestKey)
        assertNull(empty.tuckTailKey)
        assertNull(empty.latestToolRowKey)
    }

    @Test
    fun `the latest tool row is the last message's last tool row`() {
        val rows = listOf(
            tool("a", "t1"),
            md("a", "x", 0, "checking"),
            tool("a", "t2"),
            md("a", "y", 0, "Done."),
        )
        assertEquals("tool:a:t2", chatRowDerived(rows).latestToolRowKey)
        // A newer message after it clears it: its rows are another turn's.
        val next = rows + FlatChatItem.AssistantHeader("b") + md("b", "z", 0, "hi")
        assertNull(chatRowDerived(next).latestToolRowKey)
    }

    @Test
    fun `copy maps key by original message id and unchanged maps are reused`() {
        val rows = listOf(
            md("a", "t1", 0, "one"),
            md("a", "t1", 1, "one\n\ntwo"),
            md("b#2", "t2", 0, "other"),
        )
        val first = chatRowDerived(rows)
        assertEquals(mapOf("a" to "one\n\ntwo", "b" to "other"), first.assistantTurnText)
        assertEquals(1, first.textBlockCounts["a"])

        val again = chatRowDerived(rows, first)
        assertSame(first.assistantTurnText, again.assistantTurnText)
        assertSame(first.textBlockCounts, again.textBlockCounts)

        val grown = chatRowDerived(rows + md("a", "t1", 2, "one\n\ntwo\n\nthree"), first)
        assertEquals("one\n\ntwo\n\nthree", grown.assistantTurnText["a"])
        assertFalse(grown.assistantTurnText === first.assistantTurnText)
    }

    @Test
    fun `wiring - derived off-main in the flatten effect, rows read keys not the list`() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("chatRowDerived(foldedRows, rowDerived.current)"))
        assertTrue(screen.contains("rowDerived.publish(derived)"))
        assertTrue(screen.contains("item.key == rowDerived.newestKey"))
        assertTrue(screen.contains("item.key == rowDerived.tuckTailKey"))
        assertFalse("no O(rows) remember in composition", screen.contains("remember(flatItems)"))
        assertFalse(screen.contains("item == flatItems.lastOrNull()"))
        assertFalse(screen.contains("PreviewTuckRule.tailItem(flatItems)"))
    }
}
