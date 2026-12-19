package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-ctx-user-cap] / [T-ctx-overflow-hard-stop]
 *
 * A user-chosen group context cap used to be judged by the native-window tier
 * table, where anything under 64K sets `compactThreshold = 0` — which
 * [ContextPolicy.check] reads as "auto-compact disabled". A 32K cap (the
 * lowest slider stop) therefore never compacted and never blocked, and an
 * over-capacity session kept sending. iOS parity: `ContextPolicyTests.swift`.
 */
class ContextPolicyUserCapTest {

    @Test
    fun `user cap of 32K keeps auto-compact available`() {
        val policy = ContextPolicy.forUserCap(32_000)
        assertEquals(25_600, policy.compactThreshold) // 80%
        assertEquals(20_800, policy.offloadThreshold) // 65%
        assertEquals(16_000, policy.offloadTarget) // 50% retain target
        assertFalse(policy.exhaustedOnly)
        assertTrue(policy.manualCompactAllowed)
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(25_600, 32_000),
        )
        assertEquals(ContextPolicy.CheckResult.OK, policy.check(25_599, 32_000))
    }

    /**
     * The same number as a model's NATIVE window must keep the legacy tier: a
     * genuinely small model still cannot pay for a summary plus warm-up turns.
     */
    @Test
    fun `native window of 32K keeps the legacy tier`() {
        val policy = ContextPolicy.forContextWindow(32_000)
        assertEquals(0, policy.compactThreshold)
        assertTrue(policy.exhaustedOnly)
    }

    @Test
    fun `user cap of 128K compacts proportionally`() {
        val policy = ContextPolicy.forUserCap(128_000)
        assertEquals(102_400, policy.compactThreshold) // 80%
        assertEquals(83_200, policy.offloadThreshold) // 65%
        assertEquals(64_000, policy.offloadTarget) // 50%
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(102_400, 128_000),
        )
    }

    /** The reported screenshot: 138.8k used against a 128k cap = 108%. */
    @Test
    fun `user cap of 128K compacts when already over the cap`() {
        val policy = ContextPolicy.forUserCap(128_000)
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(138_800, 128_000),
        )
    }

    /**
     * Previously OK: an exhausted-only tier returned OK up to its advisory line
     * and kept returning OK past 100%, so the over-length request still went.
     */
    @Test
    fun `overflow on an exhausted-only tier compacts when a summary is viable`() {
        val policy = ContextPolicy.forContextWindow(48_000)
        assertEquals(0, policy.compactThreshold) // precondition
        assertTrue(policy.manualCompactAllowed) // precondition
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(48_000, 48_000),
        )
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(60_000, 48_000),
        )
    }

    /** Below 32K a summary is not viable, so overflow must prompt instead. */
    @Test
    fun `overflow on a tiny window reports exhausted`() {
        val policy = ContextPolicy.forContextWindow(8_192)
        assertFalse(policy.manualCompactAllowed) // precondition
        assertEquals(
            ContextPolicy.CheckResult.EXHAUSTED,
            policy.check(9_000, 8_192),
        )
    }

    @Test
    fun `overflow handling leaves the large-window path alone`() {
        val policy = ContextPolicy.forContextWindow(200_000)
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(160_000, 200_000),
        )
        assertEquals(
            ContextPolicy.CheckResult.NEEDS_COMPACT,
            policy.check(250_000, 200_000),
        )
        assertEquals(ContextPolicy.CheckResult.OK, policy.check(159_999, 200_000))
    }

    /**
     * [fork: early compact] The native table, default reserve 16,384.
     * compact = min(80%W, W - reserved - headroom), headroom scaled
     * min(65,536, max(8,192, 10%W)); offload = min(70%W, compact - max(4,096, 5%W));
     * retain target 50%W. Small tiers unchanged (exhausted-only).
     * Rows: window, offload, target, compact.
     */
    @Test
    fun `native policy table compacts early`() {
        val rows = listOf(
            listOf(32_000, 22_000, 17_000, 0),
            listOf(48_000, 38_000, 33_000, 0),
            listOf(64_000, 35_712, 32_000, 39_808),
            listOf(128_000, 89_600, 64_000, 98_816),
            listOf(200_000, 140_000, 100_000, 160_000),
            listOf(1_000_000, 700_000, 500_000, 800_000),
        )
        for ((window, offload, target, compact) in rows) {
            val policy = ContextPolicy.forContextWindow(window)
            assertEquals("offload $window", offload, policy.offloadThreshold)
            assertEquals("target $window", target, policy.offloadTarget)
            assertEquals("compact $window", compact, policy.compactThreshold)
            if (compact > 0) {
                // Fires AT the new line, not one token before — the same
                // check pre-send and the in-loop guard both route through.
                assertEquals("at line $window",
                    ContextPolicy.CheckResult.NEEDS_COMPACT, policy.check(compact, window))
                assertEquals("below line $window",
                    ContextPolicy.CheckResult.OK, policy.check(compact - 1, window))
                assertTrue("retain below offload $window", target < offload)
                assertTrue("offload below compact $window", offload < compact)
            }
        }
    }

    @Test
    fun `a huge reserved output is clamped to a quarter window`() {
        // 128K window, model claims 128K output: reserve clamps to 32K, so
        // compact = 128K - 32K - 12.8K headroom, still positive and sane.
        val policy = ContextPolicy.forContextWindow(128_000, reservedOutputTokens = 128_000)
        assertEquals(83_200, policy.compactThreshold)
        assertEquals(76_800, policy.offloadThreshold)
        assertTrue(policy.compactThreshold > 0)
        assertTrue(policy.offloadThreshold in 0 until policy.compactThreshold)
        // A small reserve does not delay the 80% line on a large window.
        assertEquals(160_000,
            ContextPolicy.forContextWindow(200_000, reservedOutputTokens = 4_096).compactThreshold)
        // Nor does a huge one on 1M: 80% still binds.
        assertEquals(800_000,
            ContextPolicy.forContextWindow(1_000_000, reservedOutputTokens = 128_000).compactThreshold)
    }
}
