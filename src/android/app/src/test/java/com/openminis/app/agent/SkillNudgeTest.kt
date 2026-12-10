package com.openminis.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-learn] */
class SkillNudgeTest {

    private fun turn(start: SkillNudge.State, toolCalls: Int, tool: String = "shell_execute"): SkillNudge.State {
        var s = start
        for (i in 0 until toolCalls) s = SkillNudge.onToolCall(s, tool)
        return SkillNudge.onUserTurn(s)
    }

    @Test
    fun aChatWithLightTurnsIsNeverMarked() {
        var s = SkillNudge.State()
        for (i in 0 until 50) s = turn(s, SkillNudge.HEAVY_TURN_TOOL_CALLS - 1)
        assertFalse(s.triggered)
        assertEquals(0, s.score)
    }

    @Test
    fun twoHeavyTurnsMarkTheConversationAtTheNextUserTurn() {
        var s = SkillNudge.State()
        s = turn(s, SkillNudge.HEAVY_TURN_TOOL_CALLS)
        assertFalse(s.triggered)
        assertEquals(1, s.score)
        for (i in 0 until SkillNudge.HEAVY_TURN_TOOL_CALLS) s = SkillNudge.onToolCall(s, "file_edit")
        assertFalse("not in the middle of a turn", s.triggered)
        s = SkillNudge.onUserTurn(s)
        assertTrue(s.triggered)
        assertEquals(0, s.toolCallsThisTurn)
    }

    @Test
    fun oneVeryHeavyTurnIsEnough() {
        val s = turn(SkillNudge.State(), SkillNudge.VERY_HEAVY_TURN_TOOL_CALLS)
        assertTrue(s.triggered)
    }

    @Test
    fun aSkillSaveResetsTheCountAndTheSkillToolIsNotWork() {
        var s = turn(SkillNudge.State(), SkillNudge.HEAVY_TURN_TOOL_CALLS)
        for (i in 0 until SkillNudge.HEAVY_TURN_TOOL_CALLS) s = SkillNudge.onToolCall(s, "shell_execute")
        s = SkillNudge.onSkillSaved(s)
        s = SkillNudge.onUserTurn(s)
        assertFalse(s.triggered)
        assertEquals(0, s.score)
        val onlySkillCalls = turn(SkillNudge.State(), 40, SkillNudge.SKILL_TOOL)
        assertFalse(onlySkillCalls.triggered)
        assertEquals(0, onlySkillCalls.score)
    }

    @Test
    fun aMarkIsPermanentSoThePromptLineKeepsItsBytes() {
        var s = turn(SkillNudge.State(), SkillNudge.VERY_HEAVY_TURN_TOOL_CALLS)
        s = SkillNudge.onSkillSaved(s)
        s = turn(s, 0)
        assertTrue(s.triggered)
        assertFalse("the line must stay true after a save", SkillNudge.PROMPT_LINE.contains("nothing was saved"))
        assertFalse(SkillNudge.PROMPT_LINE.contains("$"))
        assertTrue(SkillNudge.PROMPT_LINE.startsWith("- "))
        assertTrue(SkillNudge.PROMPT_LINE.contains("skill_manage"))
    }

    @Test
    fun turnScoreBands() {
        assertEquals(0, SkillNudge.turnScore(0))
        assertEquals(0, SkillNudge.turnScore(SkillNudge.HEAVY_TURN_TOOL_CALLS - 1))
        assertEquals(1, SkillNudge.turnScore(SkillNudge.HEAVY_TURN_TOOL_CALLS))
        assertEquals(1, SkillNudge.turnScore(SkillNudge.VERY_HEAVY_TURN_TOOL_CALLS - 1))
        assertEquals(2, SkillNudge.turnScore(SkillNudge.VERY_HEAVY_TURN_TOOL_CALLS))
    }

    @Test
    fun onlyTheOldestMarksAreDropped() {
        val all = mapOf("a" to 30L, "b" to 10L, "c" to 20L, "d" to 40L)
        assertEquals(listOf("b", "c"), SelfLearning.keysToDrop(all, 2))
        assertEquals(emptyList<String>(), SelfLearning.keysToDrop(all, 4))
        assertEquals(emptyList<String>(), SelfLearning.keysToDrop(all, 9))
    }

    @Test
    fun theBaseSectionIsStaticAndAbsentWhenOffOrForASubAgent() {
        assertEquals("", SelfLearning.basePromptSection(enabled = false, isSubAgent = false))
        assertEquals("", SelfLearning.basePromptSection(enabled = true, isSubAgent = true))
        val on = SelfLearning.basePromptSection(enabled = true, isSubAgent = false)
        assertTrue(on.startsWith("\n\n"))
        assertTrue(on.contains(SelfLearning.BASE_SECTION))
        assertFalse(SelfLearning.BASE_SECTION.contains("$"))
        assertTrue(SelfLearning.BASE_SECTION.contains("skill_manage"))
        assertTrue(SelfLearning.BASE_SECTION.contains("memory_write"))
        assertTrue(SelfLearning.BASE_SECTION.contains("user_approved_overwrite"))
        assertTrue(SelfLearning.BASE_SECTION.length < 3400)
    }
}
