package com.openminis.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m10-provider-delete-async] Bookkeeping of in-flight provider deletions. */
class PendingInstanceDeletesTest {

    @Test
    fun beginMarksTheIdAndASecondBeginIsRefused() {
        val pending = PendingInstanceDeletes()
        assertFalse(pending.isPending("a"))
        assertTrue(pending.begin("a"))
        assertTrue(pending.isPending("a"))
        assertFalse("a second delete of the same provider is not queued", pending.begin("a"))
        assertEquals(setOf("a"), pending.ids.value)
    }

    @Test
    fun endClearsOnlyThatIdAndIsIdempotent() {
        val pending = PendingInstanceDeletes()
        assertTrue(pending.begin("a"))
        assertTrue(pending.begin("b"))
        pending.end("a")
        assertFalse(pending.isPending("a"))
        assertTrue(pending.isPending("b"))
        pending.end("a")
        pending.end("never-started")
        assertEquals(setOf("b"), pending.ids.value)
        assertTrue("the id can be deleted again after a failed attempt", pending.begin("a"))
    }

    @Test
    fun withoutPendingHidesPendingRowsAndKeepsOrder() {
        val rows = listOf("a", "b", "c", "d")
        val shown = PendingInstanceDeletes.withoutPending(rows, setOf("b", "d")) { it }
        assertEquals(listOf("a", "c"), shown)
    }

    @Test
    fun withoutPendingReturnsTheSameListWhenNothingIsPending() {
        val rows = listOf("a", "b")
        val shown = PendingInstanceDeletes.withoutPending(rows, emptySet()) { it }
        assertSame(rows, shown)
    }

    @Test
    fun concurrentBeginLetsExactlyOneCallerWin() {
        val pending = PendingInstanceDeletes()
        val wins = java.util.concurrent.atomic.AtomicInteger(0)
        val threads = ArrayList<Thread>()
        for (i in 0 until 8) {
            threads.add(Thread { if (pending.begin("x")) wins.incrementAndGet() })
        }
        for (t in threads) t.start()
        for (t in threads) t.join()
        assertEquals(1, wins.get())
    }
}
