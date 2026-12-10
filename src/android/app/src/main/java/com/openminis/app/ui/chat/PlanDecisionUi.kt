package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.PlanDecision
import com.openminis.app.agent.PlanMode

/**
 * [T-coding-m13-plan] "Approve plan" / "Discard plan" above the message box.
 *
 * Draws nothing unless plan mode is on for this conversation, the agent has
 * answered since it was switched on, and nothing is running. Approve switches
 * plan mode off and sends the go-ahead; Discard sends the rejection and leaves
 * plan mode on. The plan-mode chip in [SessionCodingBar] is untouched and still
 * leaves plan mode without sending anything.
 *
 * [sessionId] is a lambda for the same reason as in [SessionTodoCard].
 */
@Composable
internal fun PlanDecisionBar(
    sessionId: () -> String,
    isStreaming: Boolean,
    messageCount: Int,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val planVersion by PlanMode.version.collectAsState()
    val id = sessionId()
    val planOn = remember(id, planVersion) { PlanMode.isOn(context, id) }
    // The message count when plan mode came on (or this chat was opened with it
    // on, before its messages loaded): only an answer after that is a plan.
    var baseline by remember(id, planOn) { mutableIntStateOf(messageCount) }

    if (id.isEmpty() || !PlanDecision.shouldOffer(planOn, isStreaming, messageCount, baseline)) return

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlanDecisionChip(
            text = "Approve plan",
            accent = PlanAccent,
            filled = true,
            onClick = {
                PlanMode.set(context, id, false)
                onSend(PlanDecision.APPROVE_MESSAGE)
            },
        )
        PlanDecisionChip(
            text = "Discard plan",
            accent = MaterialTheme.colorScheme.onSurfaceVariant,
            filled = false,
            onClick = {
                baseline = PlanDecision.baselineAfterDiscard(messageCount)
                onSend(PlanDecision.DISCARD_MESSAGE)
            },
        )
    }
}

@Composable
private fun PlanDecisionChip(text: String, accent: Color, filled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Text(
        text = text,
        modifier = Modifier
            .clip(shape)
            .background(if (filled) accent else accent.copy(alpha = 0.08f))
            .border(0.8.dp, accent.copy(alpha = if (filled) 1f else 0.4f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        color = if (filled) Color.White else accent,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
