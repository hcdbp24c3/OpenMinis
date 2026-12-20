package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch2-goal] Parsing, stop conditions and state round-trip. */
class GoalLoopTest {

    private fun start(raw: String): GoalLoop.Spec {
        val parsed = GoalLoop.parse(raw)
        assertTrue("expected Start, got $parsed", parsed is GoalLoop.Parsed.Start)
        return (parsed as GoalLoop.Parsed.Start).spec
    }

    @Test
    fun `objective with defaults`() {
        val spec = start("make the tests pass")
        assertEquals("make the tests pass", spec.objective)
        assertEquals(GoalLoop.DEFAULT_MAX_TURNS, spec.maxTurns)
        assertNull(spec.maxTokens)
        assertNull(spec.maxMinutes)
        assertNull(spec.checkCommand)
    }

    @Test
    fun `flags and check command`() {
        val spec = start("fix the build --turns 8 --tokens 200k --minutes 30 --check ./gradlew test --tests Foo")
        assertEquals("fix the build", spec.objective)
        assertEquals(8, spec.maxTurns)
        assertEquals(200_000L, spec.maxTokens)
        assertEquals(30, spec.maxMinutes)
        assertEquals("./gradlew test --tests Foo", spec.checkCommand)
    }

    @Test
    fun `stop and status`() {
        assertTrue(GoalLoop.parse("stop") is GoalLoop.Parsed.Stop)
        assertTrue(GoalLoop.parse("cancel") is GoalLoop.Parsed.Stop)
        assertTrue(GoalLoop.parse("status") is GoalLoop.Parsed.StatusQuery)
    }

    @Test
    fun `invalid input explains itself`() {
        assertTrue(GoalLoop.parse("") is GoalLoop.Parsed.Invalid)
        assertTrue(GoalLoop.parse("--turns 0 do it") is GoalLoop.Parsed.Invalid)
        assertTrue(GoalLoop.parse("--turns 999 do it") is GoalLoop.Parsed.Invalid)
        assertTrue(GoalLoop.parse("--tokens lots do it") is GoalLoop.Parsed.Invalid)
        assertTrue(GoalLoop.parse("do it --check") is GoalLoop.Parsed.Invalid)
        // A dangerous check is refused up front.
        assertTrue(GoalLoop.parse("clean up --check rm -rf /") is GoalLoop.Parsed.Invalid)
    }

    @Test
    fun `token counts`() {
        assertEquals(200_000L, GoalLoop.parseTokenCount("200k"))
        assertEquals(1_500_000L, GoalLoop.parseTokenCount("1.5m"))
        assertEquals(42L, GoalLoop.parseTokenCount("42"))
        assertNull(GoalLoop.parseTokenCount("lots"))
        assertNull(GoalLoop.parseTokenCount("0"))
    }

    private fun state(
        spec: GoalLoop.Spec = GoalLoop.Spec("obj", maxTurns = 3),
        turns: Int = 1,
        tokens: Long = 0,
        startedAt: Long = 1_000L,
    ) = GoalLoop.State(spec = spec, turnsUsed = turns, tokensUsed = tokens, startedAtMs = startedAt)

    @Test
    fun `passing check stops, failing check continues`() {
        val s = state(GoalLoop.Spec("obj", maxTurns = 3, checkCommand = "./gradlew test"))
        assertEquals(
            GoalLoop.StopReason.CHECK_PASSED,
            GoalLoop.stopReasonAfterTurn(s, 2_000L, checkExit = 0, "", cancelled = false),
        )
        assertNull(GoalLoop.stopReasonAfterTurn(s, 2_000L, checkExit = 1, "", cancelled = false))
    }

    @Test
    fun `done marker stops only without a check`() {
        val s = state()
        assertEquals(
            GoalLoop.StopReason.OBJECTIVE_MET,
            GoalLoop.stopReasonAfterTurn(s, 2_000L, null, "All done.\nGOAL_DONE", cancelled = false),
        )
        assertNull(GoalLoop.stopReasonAfterTurn(s, 2_000L, null, "still working", cancelled = false))
        // The marker mid-sentence is not a claim.
        assertNull(GoalLoop.stopReasonAfterTurn(s, 2_000L, null, "I will write GOAL_DONE later", cancelled = false))
    }

    @Test
    fun `limits stop with their reason, success on the last turn wins`() {
        val turnLimited = state(turns = 3)
        assertEquals(
            GoalLoop.StopReason.TURN_LIMIT,
            GoalLoop.stopReasonAfterTurn(turnLimited, 2_000L, null, "", cancelled = false),
        )
        val metOnLast = state(GoalLoop.Spec("obj", maxTurns = 3, checkCommand = "true"), turns = 3)
        assertEquals(
            GoalLoop.StopReason.CHECK_PASSED,
            GoalLoop.stopReasonAfterTurn(metOnLast, 2_000L, 0, "", cancelled = false),
        )
        val tokenLimited = state(GoalLoop.Spec("obj", maxTurns = 9, maxTokens = 1_000), tokens = 1_000)
        assertEquals(
            GoalLoop.StopReason.TOKEN_LIMIT,
            GoalLoop.stopReasonAfterTurn(tokenLimited, 2_000L, null, "", cancelled = false),
        )
        val timeLimited = state(GoalLoop.Spec("obj", maxTurns = 9, maxMinutes = 5), startedAt = 0L)
        assertEquals(
            GoalLoop.StopReason.TIME_LIMIT,
            GoalLoop.stopReasonAfterTurn(timeLimited, 5 * 60_000L, null, "", cancelled = false),
        )
        assertNull(GoalLoop.stopReasonAfterTurn(timeLimited, 4 * 60_000L, null, "", cancelled = false))
    }

    @Test
    fun `cancel wins over everything`() {
        val s = state(GoalLoop.Spec("obj", maxTurns = 3, checkCommand = "true"))
        assertEquals(
            GoalLoop.StopReason.CANCELLED,
            GoalLoop.stopReasonAfterTurn(s, 2_000L, 0, "GOAL_DONE", cancelled = true),
        )
    }

    @Test
    fun `state survives encode and decode`() {
        val original = GoalLoop.State(
            spec = GoalLoop.Spec("fix it", maxTurns = 5, maxTokens = 10_000, maxMinutes = 20,
                checkCommand = "./gradlew test"),
            turnsUsed = 2,
            tokensBaseline = 500,
            tokensUsed = 1_234,
            startedAtMs = 99L,
            status = GoalLoop.Status.STOPPED,
            stopReason = GoalLoop.StopReason.TURN_LIMIT,
            lastCheckExit = 1,
            reported = true,
        )
        assertEquals(original, GoalLoop.decode(GoalLoop.encode(original)))
        assertNull(GoalLoop.decode("not json"))
        assertNull(GoalLoop.decode(null))
    }

    @Test
    fun `continuation prompt names the failing check`() {
        val s = state(GoalLoop.Spec("obj", maxTurns = 3, checkCommand = "./gradlew test"), turns = 1)
            .copy(lastCheckExit = 1)
        val prompt = GoalLoop.continuationPrompt(s, "FooTest FAILED")
        assertTrue(prompt.contains("Turn 2 of 3"))
        assertTrue(prompt.contains("./gradlew test"))
        assertTrue(prompt.contains("FooTest FAILED"))
    }
}
