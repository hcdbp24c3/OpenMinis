package com.openminis.app.agent

/**
 * [T-coding-m13-plan] The two answers to a finished plan, as buttons above the
 * message box while plan mode is on.
 *
 *  - Approve: plan mode is switched off and [APPROVE_MESSAGE] is sent, so the
 *    agent carries out the plan it just presented with its tools back.
 *  - Discard: [DISCARD_MESSAGE] is sent and plan mode STAYS ON, so nothing can
 *    change while the user says what they want instead.
 *
 * The buttons are offered only once the agent has answered since plan mode was
 * switched on (or since the last discard) and nothing is running; see
 * [shouldOffer]. Pure logic, so it is unit-tested.
 */
object PlanDecision {

    const val APPROVE_MESSAGE: String =
        "The plan is approved and plan mode is now off. Carry out the plan as you presented it, step by step. " +
            "Do not widen its scope; if a step turns out to be wrong or impossible, stop and tell me instead of improvising. " +
            "Verify the result the way the plan said and report what you ran."

    const val DISCARD_MESSAGE: String =
        "Discard that plan; do not carry out any part of it. Plan mode stays on. " +
            "Reply with one short line and wait: I will tell you what I want instead."

    /**
     * [messageCount] is the number of messages on screen now, [baseline] the
     * number when plan mode was switched on or a plan was last discarded.
     */
    fun shouldOffer(planOn: Boolean, isStreaming: Boolean, messageCount: Int, baseline: Int): Boolean =
        planOn && !isStreaming && messageCount > baseline

    /**
     * The baseline after a discard: the discard message and the agent's
     * one-line answer to it must not bring the buttons back by themselves.
     */
    fun baselineAfterDiscard(messageCount: Int): Int = messageCount + 2
}
