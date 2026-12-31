package com.openminis.app.agent.ssh

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * [S-T12] "Test all hosts" scheduling: bounded parallelism and a total
 * budget, instead of up to [SshProfileRules.MAX_PROFILES] sequential
 * tests at ~30-60 s each (worst case over twenty minutes).
 *
 * Trust semantics are the caller's: this only decides WHEN a test runs.
 * A host whose turn would start after [DEADLINE_MS] is not started at
 * all and is reported through [run]'s callback with a null result, so
 * the UI can say so per host instead of spinning. Tests already running
 * at the deadline finish under their own per-host timeouts (probe and
 * connect are each bounded), so the whole sweep ends within roughly one
 * per-host timeout of the deadline.
 */
object SshTestAll {

    /** Hosts tested at once. Each test is one PRoot ssh invocation. */
    const val CONCURRENCY = 4

    /** No new test starts after this long; see the class comment. */
    const val DEADLINE_MS = 240_000L

    /**
     * Run [task] over [items] with at most [concurrency] in flight.
     * [onDone] is called once per item, in completion order, on the
     * caller's dispatcher; a null result means the item was not started
     * because the deadline had passed. Exceptions from [task] propagate
     * (the caller maps them to a per-host failure first if it wants the
     * sweep to continue).
     */
    suspend fun <T, R> run(
        items: List<T>,
        concurrency: Int = CONCURRENCY,
        deadlineMs: Long = DEADLINE_MS,
        nowMs: () -> Long = System::currentTimeMillis,
        onDone: (T, R?) -> Unit,
        task: suspend (T) -> R,
    ) {
        if (items.isEmpty()) return
        val startedAt = nowMs()
        val gate = Semaphore(concurrency.coerceAtLeast(1))
        coroutineScope {
            val jobs = items.map { item ->
                async {
                    val result: R? = gate.withPermit {
                        if (nowMs() - startedAt >= deadlineMs) {
                            null
                        } else {
                            task(item)
                        }
                    }
                    onDone(item, result)
                }
            }
            jobs.forEach { it.await() }
        }
    }
}
