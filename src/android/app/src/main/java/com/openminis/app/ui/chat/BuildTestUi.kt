package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.agent.BuildTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val BuildAccent = Color(0xFF0E7C86)
internal val GoalAccent = Color(0xFFD96C33)

/**
 * [batch2-build] The Build & Test dashboard sheet: detected commands for the
 * project, one tap to run, pass/fail with the condensed log. The result is
 * kept in [BuildTest.results], so the agent reads the same outcome through
 * the `build_test` tool. A tap here is the user's own action (like the Git
 * panel), so it does not go through shell approval; the tool path does.
 */
@Composable
internal fun BuildTestDialog(sessionId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dir by remember(sessionId) { mutableStateOf<String?>(null) }
    var detected by remember(sessionId) { mutableStateOf<List<BuildTest.Detected>>(emptyList()) }
    var loaded by remember(sessionId) { mutableStateOf(false) }
    val results by BuildTest.results.collectAsState()
    val running by BuildTest.running.collectAsState()
    val result = results[sessionId]
    val isRunning = sessionId in running
    // [audit-p1] SSH conversation: the dashboard is local-sandbox only.
    val remote = remember(sessionId) { BuildTest.isRemote(context, sessionId) }

    LaunchedEffect(sessionId) {
        if (remote) {
            loaded = true
            return@LaunchedEffect
        }
        val (d, list) = withContext(Dispatchers.IO) { BuildTest.detectFor(context, sessionId) }
        dir = d
        detected = list
        loaded = true
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.build_test_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = dir ?: stringResource(R.string.build_test_no_project),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (remote) {
                    Text(
                        stringResource(R.string.build_test_remote_ssh),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else if (!loaded) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.build_test_detecting))
                    }
                } else if (detected.isEmpty()) {
                    Text(
                        stringResource(R.string.build_test_none_detected),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    for (cmd in detected) {
                        val shape = RoundedCornerShape(10.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(BuildAccent.copy(alpha = 0.08f))
                                .border(0.8.dp, BuildAccent.copy(alpha = 0.4f), shape)
                                .clickable(enabled = !isRunning && dir != null) {
                                    val projectDir = dir ?: return@clickable
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            BuildTest.run(sessionId, projectDir, cmd.command, cmd.kind)
                                        }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    cmd.label,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    cmd.command,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                if (isRunning) {
                                    stringResource(R.string.build_test_running)
                                } else {
                                    stringResource(R.string.build_test_run)
                                },
                                color = BuildAccent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
                if (isRunning) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.build_test_running))
                    }
                }
                if (result != null) {
                    val ok = result.passed
                    Text(
                        text = stringResource(
                            if (ok) R.string.build_test_passed else R.string.build_test_failed,
                            result.command,
                            result.exitCode,
                            (result.durationMs / 1000).toInt(),
                        ),
                        color = if (ok) Color(0xFF34C759) else MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = result.condensedLog,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                            .padding(8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.build_test_close)) }
        },
    )
}
