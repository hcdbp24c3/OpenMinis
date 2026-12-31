package com.openminis.app.agent.ssh

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [S-T12] Test-all scheduling: bounded parallelism, total budget, progress. */
class SshTestAllTest {

    @Test
    fun `at most the concurrency cap runs at once and every item reports`() = runBlocking {
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val done = mutableListOf<Pair<Int, Int?>>()
        SshTestAll.run(
            items = (1..12).toList(),
            concurrency = 4,
            deadlineMs = 60_000,
            onDone = { item, result -> done.add(item to result) },
        ) { item ->
            val now = inFlight.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            delay(30)
            inFlight.decrementAndGet()
            item * 10
        }
        assertEquals(12, done.size)
        assertEquals((1..12).map { it to it * 10 }.toSet(), done.toSet())
        assertTrue("peak ${peak.get()} over cap", peak.get() <= 4)
        assertTrue("peak ${peak.get()} not parallel", peak.get() >= 2)
    }

    @Test
    fun `nothing starts after the deadline and skipped items report null`() = runBlocking {
        var clock = 0L
        val done = mutableListOf<Pair<Int, Int?>>()
        SshTestAll.run(
            items = (1..6).toList(),
            concurrency = 2,
            deadlineMs = 100,
            nowMs = { clock },
            onDone = { item, result -> done.add(item to result) },
        ) { item ->
            clock += 60 // each started test pushes the clock past the budget
            item
        }
        // First two start at t=0 (both permits), the rest see t>=100.
        assertEquals(6, done.size)
        assertEquals(2, done.count { it.second != null })
        assertEquals(4, done.count { it.second == null })
    }

    @Test
    fun `empty list is a no-op and defaults are the documented caps`() = runBlocking {
        var calls = 0
        SshTestAll.run(emptyList<Int>(), onDone = { _, _ -> calls++ }) { calls++; it }
        assertEquals(0, calls)
        assertEquals(4, SshTestAll.CONCURRENCY)
        assertEquals(240_000L, SshTestAll.DEADLINE_MS)
    }
}
