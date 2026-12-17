package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The token-usage footer is ALWAYS visible when a finished turn reported
 * usage. It used to be tap-to-reveal, then visible-but-dismissible; both
 * gestures are gone - there is no hidden set, no toggle, no blank-tap band.
 * `ctx:47.0k in:818 out:735 cache:46.2k 11:55` is the number that tells you
 * whether the next turn is anywhere near the context limit, so it simply
 * sits under the reply.
 *
 * The rule lives in the row builder (no usage row while streaming) and the
 * two renderers (classic chat + helper transcript), which can silently
 * disagree, so this pins the wiring as well as the builder's behaviour.
 */
class UsageCapsuleVisibilityTest {

    private fun source(rel: String) = ProductionSources.read(rel)

    @Test
    fun `no dismissal state or toggle remains anywhere`() {
        for (rel in listOf(
            "ui/chat/ChatViewModel.kt",
            "ui/chat/ChatScreen.kt",
            "ui/chat/HelperUi.kt",
            "ui/chat/StreamingMarkdownText.kt",
            "ui/chat/ChatAssistantMessageUI.kt",
        )) {
            val src = source(rel)
            for (dead in listOf(
                "hiddenUsageIds", "toggleUsageCapsule", "UsageTapBand",
                "UsageCapsuleRow", "LocalMarkdownBlankTapHandler", "revealedUsage",
            )) {
                assertFalse("$rel still carries $dead", src.contains(dead))
            }
        }
    }

    @Test
    fun `both renderers show the capsule whenever there is usage`() {
        for (rel in listOf("ui/chat/ChatScreen.kt", "ui/chat/HelperUi.kt")) {
            val src = source(rel)
            assertTrue(
                "$rel must render the capsule straight from the row's usage",
                src.contains("item.usage?.let { usage ->"),
            )
            assertTrue("$rel must draw the capsule", src.contains("UsageCapsule("))
        }
        // The legacy renderer gates on !isStreaming only.
        val legacy = source("ui/chat/ChatAssistantMessageUI.kt")
        assertTrue(legacy.contains("visible = !message.isStreaming,"))
        assertFalse(legacy.contains("revealed"))
    }

    @Test
    fun `streaming turns get no usage row, finished turns always do`() {
        val usage = ChatTokenUsage(10, 5, 0, 0, 100)
        fun rows(streaming: Boolean, withUsage: Boolean) = buildFlatChatItems(
            listOf(
                ChatMessage(
                    id = "m", role = "assistant", content = "Done.",
                    isStreaming = streaming,
                    tokenUsage = if (withUsage) usage else null,
                    toolBlocks = listOf(
                        AssistantBlock(id = "t", kind = "text", content = "Done."),
                    ),
                ),
            ),
        ).filterIsInstance<FlatChatItem.AssistantUsage>()

        assertEquals("no row while streaming", 0, rows(streaming = true, withUsage = true).size)
        assertEquals(usage, rows(streaming = false, withUsage = true).single().usage)
        // A finished turn with no usage still gets its (capsule-less) row:
        // it hosts the quick actions, and no capsule is invented for it.
        assertEquals(null, rows(streaming = false, withUsage = false).single().usage)
    }

    @Test
    fun `the copy-all action is a text chip, not a second identical copy glyph`() {
        // Two ContentCopy glyphs side by side under a reply were indistinguishable; the
        // second scope is spelled out instead of drawn a second time.
        val src = source("ui/chat/ChatScreen.kt")
        assertTrue("the chip label must be used", src.contains("labelText = stringResource(R.string.chat_copy_all_short)"))
        val row = source("ui/chat/ChatMiscViews.kt")
        assertTrue("the row must render chip text", row.contains("fontFamily = FontFamily.Monospace"))
    }
}
