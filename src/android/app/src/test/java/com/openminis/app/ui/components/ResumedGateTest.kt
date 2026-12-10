package com.openminis.app.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m10-back-stuck] The gate is a latch: opens on resume, stays open. */
class ResumedGateTest {
    @Test
    fun staysClosedUntilTheFirstResume() {
        assertFalse(resumedLatchAfter(false, false))
    }

    @Test
    fun opensOnResume() {
        assertTrue(resumedLatchAfter(false, true))
    }

    @Test
    fun staysOpenThroughLaterPauseAndStop() {
        assertTrue(resumedLatchAfter(true, false))
        assertTrue(resumedLatchAfter(true, true))
    }
}
