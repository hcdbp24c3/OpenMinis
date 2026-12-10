package com.openminis.app.agent

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-coding-m13-plan] */
class PlanDecisionTest {

    @Test
    fun `the buttons need plan mode an answer and an idle agent`() {
        assertTrue(PlanDecision.shouldOffer(planOn = true, isStreaming = false, messageCount = 4, baseline = 2))
        assertFalse(PlanDecision.shouldOffer(planOn = false, isStreaming = false, messageCount = 4, baseline = 2))
        assertFalse(PlanDecision.shouldOffer(planOn = true, isStreaming = true, messageCount = 4, baseline = 2))
        assertFalse("nothing was answered since plan mode came on", PlanDecision.shouldOffer(true, false, 2, 2))
        assertFalse(PlanDecision.shouldOffer(true, false, 0, 0))
    }

    @Test
    fun `a discard does not bring the buttons back by itself`() {
        val baseline = PlanDecision.baselineAfterDiscard(6)
        assertEquals(8, baseline)
        assertFalse(PlanDecision.shouldOffer(true, false, 7, baseline))
        assertFalse(PlanDecision.shouldOffer(true, false, 8, baseline))
        assertTrue("the next plan does", PlanDecision.shouldOffer(true, false, 10, baseline))
    }

    @Test
    fun `the messages say what happens to plan mode`() {
        assertTrue(PlanDecision.APPROVE_MESSAGE.contains("plan mode is now off"))
        assertTrue(PlanDecision.APPROVE_MESSAGE.contains("Carry out the plan"))
        assertTrue(PlanDecision.DISCARD_MESSAGE.contains("do not carry out any part of it"))
        assertTrue(PlanDecision.DISCARD_MESSAGE.contains("Plan mode stays on"))
    }

    @Test
    fun `approve leaves plan mode before sending and discard keeps it`() {
        val ui = ProductionSources.read("ui/chat/PlanDecisionUi.kt")
        val approve = ui.substringAfter("text = \"Approve plan\"").substringBefore("text = \"Discard plan\"")
        val off = approve.indexOf("PlanMode.set(context, id, false)")
        val send = approve.indexOf("onSend(PlanDecision.APPROVE_MESSAGE)")
        assertTrue(off > 0 && off < send)
        val discard = ui.substringAfter("text = \"Discard plan\"")
        assertTrue(discard.contains("onSend(PlanDecision.DISCARD_MESSAGE)"))
        assertFalse(discard.substringBefore("private fun PlanDecisionChip").contains("PlanMode.set("))
    }

    @Test
    fun `the bar sits under the coding bar whose call is unchanged`() {
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        val bar = screen.indexOf("SessionCodingBar(sessionId = { viewModel.currentSessionId })")
        val decision = screen.indexOf("PlanDecisionBar(")
        assertTrue(bar > 0 && decision > bar && decision - bar < 400)
    }
}
