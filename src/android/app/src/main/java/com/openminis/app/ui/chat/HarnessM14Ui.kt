package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.agent.HookConfig
import com.openminis.app.agent.HookEngine
import com.openminis.app.agent.ShellJobRules
import com.openminis.app.agent.ShellJobs

/**
 * [T-coding-m14-jobs] [T-coding-m14-hooks] One row above the message box:
 *  - a chip per background job of this conversation; a running one stops on
 *    tap (after a confirmation), a finished one is dismissed on tap;
 *  - "Project hooks: review" when the project of this conversation has a
 *    `.minis/hooks.json` the user has neither approved nor declined in its
 *    current form. The dialog shows every command verbatim.
 *
 * Draws nothing when there is neither. [sessionId] is a lambda for the same
 * reason as in [SessionTodoCard]; [messageCount] only makes the row look again
 * after a turn (the project file may have appeared).
 */
@Composable
internal fun HarnessM14Bar(
    sessionId: () -> String,
    messageCount: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val jobsVersion by ShellJobs.version.collectAsState()
    val hooksVersion by HookEngine.version.collectAsState()
    val id = sessionId()
    if (id.isEmpty()) return

    val jobs = remember(id, jobsVersion) { ShellJobs.list(id) }
    val pending = remember(id, hooksVersion, messageCount) {
        if (!HookEngine.isEnabled(context)) {
            null
        } else {
            HookEngine.projectSource(context, id)?.takeIf {
                it.specs.isNotEmpty() && HookEngine.projectState(context, it.key, it.hash) == HookEngine.ProjectState.PENDING
            }
        }
    }
    if (jobs.isEmpty() && pending == null) return

    var confirmStop by remember(id) { mutableStateOf<ShellJobs.Job?>(null) }
    var reviewing by remember(id) { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (pending != null) {
            HarnessChip(text = "Project hooks: review", accent = HarnessWarn, onClick = { reviewing = true })
        }
        for (job in jobs) {
            val name = ShellJobRules.oneLine(job.title.ifEmpty { job.command }, 28)
            if (job.isRunning) {
                HarnessChip(text = "\u25A0 " + job.id + "  " + name, accent = HarnessRun, onClick = { confirmStop = job })
            } else {
                HarnessChip(
                    text = "\u2715 " + job.id + " " + ShellJobRules.statusText(job.status, job.exitCode, null),
                    accent = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = { ShellJobs.dismiss(id, job.id) },
                )
            }
        }
    }

    confirmStop?.let { job ->
        AlertDialog(
            onDismissRequest = { confirmStop = null },
            title = { Text("Stop " + job.id + "?") },
            text = {
                Column {
                    Text("This background command was started by the agent:", fontSize = 13.sp)
                    Text(
                        text = ShellJobRules.oneLine(job.command, 400),
                        modifier = Modifier.padding(top = 8.dp),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    ShellJobs.kill(job, "stopped by the user")
                    confirmStop = null
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = null }) { Text("Keep running") } },
        )
    }

    if (reviewing && pending != null) {
        AlertDialog(
            onDismissRequest = { reviewing = false },
            title = { Text("Hooks from this project") },
            text = {
                Column(modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        text = "This project has a .minis/hooks.json file. If you approve it, the app runs these " +
                            "shell commands by itself, without asking, in " + pending.key + ". They are code from " +
                            "the project, not from the app: approve only what you have read and trust. The approval " +
                            "covers this exact file; if it changes you are asked again. Scripts that a command " +
                            "calls are not checked.",
                        fontSize = 13.sp,
                    )
                    for (spec in pending.specs) {
                        Text(
                            text = spec.event + "  [" + spec.matcher + "]  " + spec.timeoutSeconds + "s",
                            modifier = Modifier.padding(top = 10.dp),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(text = spec.command, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    HookEngine.approveProject(context, pending.key, pending.hash)
                    reviewing = false
                }) { Text("Approve and run") }
            },
            dismissButton = {
                TextButton(onClick = {
                    HookEngine.declineProject(context, pending.key, pending.hash)
                    reviewing = false
                }) { Text("Keep disabled") }
            },
        )
    }
}

private val HarnessRun = Color(0xFF2E7D32)
private val HarnessWarn = Color(0xFFB26A00)

@Composable
private fun HarnessChip(text: String, accent: Color, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Text(
        text = text,
        modifier = Modifier
            .clip(shape)
            .background(accent.copy(alpha = 0.08f))
            .border(0.8.dp, accent.copy(alpha = 0.4f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        color = accent,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
