package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch1-walkthrough] Stepping, accept/revert marks, progress. */
class ChangesWalkthroughTest {

    @Test
    fun `next and previous stop at the ends`() {
        var walk = ChangesWalkthrough.start(listOf("a", "b", "c"))
        assertEquals("a", walk.current)
        assertFalse(walk.canPrevious)
        walk = walk.previous()
        assertEquals("a", walk.current)
        walk = walk.next().next()
        assertEquals("c", walk.current)
        assertFalse(walk.canNext)
        assertEquals("c", walk.next().current)
        assertEquals("b", walk.previous().current)
    }

    @Test
    fun `accept marks and advances to the next unreviewed file`() {
        var walk = ChangesWalkthrough.start(listOf("a", "b", "c"))
        walk = walk.acceptCurrent()
        assertEquals(setOf("a"), walk.accepted)
        assertEquals("b", walk.current)
        assertEquals(1, walk.reviewedCount)
        assertFalse(walk.isDone)
        walk = walk.next().acceptCurrent()
        assertEquals("b", walk.current)
        walk = walk.acceptCurrent()
        assertTrue(walk.isDone)
        assertEquals(3, walk.reviewedCount)
    }

    @Test
    fun `revert marks, clears an accept, and keeps the slot`() {
        var walk = ChangesWalkthrough.start(listOf("a", "b"))
        walk = walk.acceptCurrent().previous()
        assertEquals("a", walk.current)
        walk = walk.markCurrentReverted()
        assertEquals(setOf("a"), walk.reverted)
        assertTrue(walk.accepted.isEmpty())
        assertEquals("b", walk.current)
        assertEquals(listOf("a", "b"), walk.paths)
    }

    @Test
    fun `empty and duplicate paths are safe`() {
        val empty = ChangesWalkthrough.start(emptyList())
        assertEquals(null, empty.current)
        assertFalse(empty.isDone)
        assertEquals(empty, empty.acceptCurrent())
        assertEquals(listOf("a"), ChangesWalkthrough.start(listOf("a", "a")).paths)
    }
}
