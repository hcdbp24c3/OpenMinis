package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m10-panels] The request channel between tools / slash commands and the panels. */
class CodingPanelsTest {

    @Test
    fun `normalize maps what models and users type onto the three panels`() {
        for (raw in listOf("changes", "Changes", " change ", "review", "Review changes", "review-changes", "diff", "turn_changes")) {
            assertEquals(raw, CodingPanels.CHANGES, CodingPanels.normalize(raw))
        }
        for (raw in listOf("git", "GIT", "git panel", "source control", "source-control", "scm")) {
            assertEquals(raw, CodingPanels.GIT, CodingPanels.normalize(raw))
        }
        for (raw in listOf("todo", "todos", "Todo list", "tasks", "task-list", "plan")) {
            assertEquals(raw, CodingPanels.TODO, CodingPanels.normalize(raw))
        }
        assertNull(CodingPanels.normalize(null))
        assertNull(CodingPanels.normalize(""))
        assertNull(CodingPanels.normalize("terminal"))
        assertEquals(listOf("changes", "git", "todo", "build", "prompts"), CodingPanels.ALL)
        for (panel in CodingPanels.ALL) assertEquals(panel, CodingPanels.normalize(panel))
    }

    @Test
    fun `labels are the names the user sees`() {
        assertEquals("Review changes", CodingPanels.label(CodingPanels.CHANGES))
        assertEquals("Git", CodingPanels.label(CodingPanels.GIT))
        assertEquals("Todo list", CodingPanels.label(CodingPanels.TODO))
        assertEquals("other", CodingPanels.label("other"))
    }

    @Test
    fun `open posts a request and consume clears only that request`() {
        val sid = "panels-test-open"
        try {
            assertTrue(CodingPanels.open(sid, "diff"))
            val first = CodingPanels.request.value
            assertNotNull(first)
            assertEquals(sid, first!!.sessionId)
            assertEquals(CodingPanels.CHANGES, first.panel)
            assertTrue(CodingPanels.isTouched(sid))

            assertTrue(CodingPanels.open(sid, "git"))
            val second = CodingPanels.request.value
            assertNotNull(second)
            assertEquals(CodingPanels.GIT, second!!.panel)
            assertTrue("every request gets a newer sequence number", second.seq > first.seq)

            CodingPanels.consume(first.seq)
            assertEquals("consuming a stale request leaves the newer one", second, CodingPanels.request.value)
            CodingPanels.consume(second.seq)
            assertNull(CodingPanels.request.value)
            assertTrue("consuming does not hide the coding bar again", CodingPanels.isTouched(sid))
        } finally {
            CodingPanels.forget(sid)
        }
    }

    @Test
    fun `a blank session or an unknown panel is rejected and posts nothing`() {
        val sid = "panels-test-reject"
        try {
            CodingPanels.forget(sid)
            val before = CodingPanels.request.value
            assertFalse(CodingPanels.open("", "git"))
            assertFalse(CodingPanels.open("   ", "git"))
            assertFalse(CodingPanels.open(sid, "terminal"))
            assertFalse(CodingPanels.open(sid, null))
            assertEquals(before, CodingPanels.request.value)
            assertFalse(CodingPanels.isTouched(sid))
        } finally {
            CodingPanels.forget(sid)
        }
    }

    @Test
    fun `forget drops the session's request and its touched mark`() {
        val sid = "panels-test-forget"
        val other = "panels-test-forget-other"
        try {
            assertTrue(CodingPanels.open(sid, "todo"))
            CodingPanels.forget(sid)
            assertNull(CodingPanels.request.value)
            assertFalse(CodingPanels.isTouched(sid))

            assertTrue(CodingPanels.open(other, "todo"))
            CodingPanels.forget(sid)
            val kept = CodingPanels.request.value
            assertNotNull("another conversation's request survives", kept)
            assertEquals(other, kept!!.sessionId)
        } finally {
            CodingPanels.forget(sid)
            CodingPanels.forget(other)
        }
    }

    @Test
    fun `the slash commands are the panels`() {
        assertEquals(CodingPanels.ALL, PanelCommands.ALL.map { it.id })
        assertEquals(listOf("Changes", "Git", "Todo", "Build", "Prompts"), PanelCommands.ALL.map { it.title })
        for (c in PanelCommands.ALL) {
            assertTrue(c.id, c.subtitle.isNotBlank())
            assertEquals(c.id, CodingPanels.normalize(c.id))
            assertNull("a panel command is an action, not a prompt", CodingCommands.promptFor(c.id))
        }
        assertEquals(setOf("changes", "git", "todo", "build", "prompts"), PanelCommands.IDS)
    }
}
