package com.openminis.app.ui.chat

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m10-draft] The rules of the per-conversation draft, and where it is hooked in. */
class ChatDraftsTest {

    private val none: Map<String, ChatDrafts.Entry> = emptyMap()

    @Test
    fun `each conversation keeps its own draft`() {
        var drafts = ChatDrafts.put(none, "a", "hello", 1L)
        drafts = ChatDrafts.put(drafts, "b", "other", 2L)
        assertEquals("hello", drafts["a"]?.text)
        assertEquals("other", drafts["b"]?.text)
        assertNull(drafts["c"])
    }

    @Test
    fun `blank text removes the draft and an empty key is ignored`() {
        val one = ChatDrafts.put(none, "a", "hello", 1L)
        assertTrue(ChatDrafts.put(one, "a", "", 2L).isEmpty())
        assertTrue(ChatDrafts.put(one, "a", "   \n ", 2L).isEmpty())
        assertTrue(ChatDrafts.put(one, "a", null, 2L).isEmpty())
        assertSame(one, ChatDrafts.put(one, "", "text", 2L))
        assertSame(none, ChatDrafts.put(none, "a", "", 2L))
        assertSame(one, ChatDrafts.remove(one, "missing"))
    }

    @Test
    fun `the text comes back exactly as typed, up to the cap`() {
        val typed = "  line one\n\nline two  \n"
        assertEquals(typed, ChatDrafts.put(none, "a", typed, 1L)["a"]?.text)
        val long = "x".repeat(ChatDrafts.MAX_CHARS + 500)
        assertEquals(ChatDrafts.MAX_CHARS, ChatDrafts.put(none, "a", long, 1L)["a"]?.text?.length)
    }

    @Test
    fun `over the cap the oldest draft goes, never the one just written`() {
        var drafts = none
        for (i in 1..ChatDrafts.MAX_SESSIONS) {
            drafts = ChatDrafts.put(drafts, "s$i", "t$i", i.toLong())
        }
        assertEquals(ChatDrafts.MAX_SESSIONS, drafts.size)
        // Written with the OLDEST timestamp on purpose: it must still survive.
        drafts = ChatDrafts.put(drafts, "new", "fresh", 0L)
        assertEquals(ChatDrafts.MAX_SESSIONS, drafts.size)
        assertEquals("fresh", drafts["new"]?.text)
        assertNull(drafts["s1"])
        assertNotNull(drafts["s2"])
    }

    @Test
    fun `a new chat's draft follows it to its real id`() {
        val draftId = ChatDrafts.NEW_CHAT_PREFIX + "1234"
        val typed = ChatDrafts.put(none, draftId, "half a thought", 5L)
        val moved = ChatDrafts.carryOver(typed, draftId, "real-id")
        assertNull(moved[draftId])
        assertEquals("half a thought", moved["real-id"]?.text)
        assertEquals(5L, moved["real-id"]?.updatedAtMs)

        // Nothing to move, or nowhere to move it: unchanged.
        assertSame(typed, ChatDrafts.carryOver(typed, "absent", "real-id"))
        assertSame(typed, ChatDrafts.carryOver(typed, draftId, draftId))
        assertSame(typed, ChatDrafts.carryOver(typed, draftId, ""))

        // A draft already under the real id wins; the temporary one is dropped.
        val both = ChatDrafts.put(typed, "real-id", "newer", 9L)
        val merged = ChatDrafts.carryOver(both, draftId, "real-id")
        assertEquals("newer", merged["real-id"]?.text)
        assertNull(merged[draftId])
    }

    @Test
    fun `a stored draft round-trips and a damaged one reads as none`() {
        val entry = ChatDrafts.Entry("first\nsecond \"quoted\"\n", 1234567890123L)
        assertEquals(entry, ChatDrafts.decode(ChatDrafts.encode(entry)))
        assertNull(ChatDrafts.decode(null))
        assertNull(ChatDrafts.decode(""))
        assertNull(ChatDrafts.decode("no newline"))
        assertNull(ChatDrafts.decode("notanumber\ntext"))
        assertNull(ChatDrafts.decode("12\n   "))
    }

    @Test
    fun `loading drops expired new-chat drafts but keeps old drafts of real conversations`() {
        val now = 100L * 24 * 60 * 60 * 1000
        val old = now - ChatDrafts.NEW_CHAT_MAX_AGE_MS - 1
        val loaded = mapOf(
            ChatDrafts.NEW_CHAT_PREFIX + "stale" to ChatDrafts.Entry("gone", old),
            ChatDrafts.NEW_CHAT_PREFIX + "recent" to ChatDrafts.Entry("kept", now - 1000),
            "real" to ChatDrafts.Entry("kept too", old),
            "blank" to ChatDrafts.Entry("  ", now),
        )
        val pruned = ChatDrafts.pruned(loaded, now)
        assertEquals(setOf(ChatDrafts.NEW_CHAT_PREFIX + "recent", "real"), pruned.keys)
    }

    @Test
    fun `only the conversations that changed are written`() {
        val before = ChatDrafts.put(ChatDrafts.put(none, "a", "one", 1L), "b", "two", 2L)
        val after = ChatDrafts.remove(ChatDrafts.put(before, "c", "three", 3L), "a")
        assertEquals(setOf("a", "c"), ChatDrafts.changedKeys(before, after))
        assertTrue(ChatDrafts.changedKeys(before, before).isEmpty())
    }

    @Test
    fun `the store keeps drafts in memory without a context`() {
        ChatDraftStore.resetForTest()
        val key = "draft-test-" + System.nanoTime()
        ChatDraftStore.set(null, key, "typed")
        assertEquals("typed", ChatDraftStore.get(key))
        ChatDraftStore.rename(null, key, "$key-real")
        assertEquals("", ChatDraftStore.get(key))
        assertEquals("typed", ChatDraftStore.get("$key-real"))
        ChatDraftStore.set(null, "$key-real", "")
        assertEquals("", ChatDraftStore.get("$key-real"))
        ChatDraftStore.set(null, key, "again")
        ChatDraftStore.remove(null, key)
        assertEquals("", ChatDraftStore.get(key))
        ChatDraftStore.resetForTest()
    }

    // ---------------------------------------------------------- source guards

    @Test
    fun `the view model restores and follows the draft, and carries it to the real id`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val init = vm.indexOf("    init {\n        loadSession()")
        assertTrue("class-body init not found", init > 0)
        assertTrue(
            "the draft must be bound where the view model is built",
            vm.substring(init, init + 900).contains("ChatDraftStore.bind(context, viewModelScope, _inputText) { activeSessionId }"),
        )
        val rename = vm.indexOf("ChatViewModelStore.rename(sessionId, session.id)")
        assertTrue(rename > 0)
        assertTrue(
            "a new chat's draft must follow it to its real id",
            vm.substring(rename, rename + 400).contains("ChatDraftStore.rename(context, sessionId, session.id)"),
        )
    }

    @Test
    fun `an empty conversation holding unsent text is not deleted on leaving`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val at = vm.indexOf("fun cleanupIfEmptyOnExit() {")
        assertTrue(at > 0)
        val body = vm.substring(at, at + 900)
        val guard = body.indexOf("if (_inputText.value.isNotBlank()) return")
        val delete = body.indexOf("chatRepository.messageCount(sid)")
        assertTrue("unsent text must keep the conversation", guard > 0)
        assertTrue(delete > 0)
        assertTrue("the guard must run before the delete is started", guard < delete)
    }

    @Test
    fun `deleting a conversation drops its draft`() {
        assertTrue(
            ProductionSources.read("data/session/SessionDeleter.kt")
                .contains("ChatDraftStore.remove(context, id)"),
        )
        assertEquals("chat_drafts", ChatDraftStore.PREFS)
    }
}
