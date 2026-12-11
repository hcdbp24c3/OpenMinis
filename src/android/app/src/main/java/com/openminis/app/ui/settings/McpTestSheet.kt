package com.openminis.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.mcp.test.McpTestLogic
import com.openminis.app.mcp.test.McpTestRunner
import com.openminis.app.ui.components.MinisTextButton
import kotlinx.coroutines.delay
import org.json.JSONObject

// [T-coding-m13-mcp-test] The "Test" action of Settings > MCP Integrations:
// a small button for each server row and the sheet it opens. The sheet runs
// the saved entry through the same in-sandbox client the agent uses (see
// McpTestRunner) and shows what came back. Text here is the fork's own, so it
// is plain English rather than string resources.

/** The per-row button. Sized to sit beside the row's switch. */
@Composable
fun McpTestButton(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clickable(onClickLabel = "Test this MCP server", onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.PlayArrow,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(2.dp))
        Text("Test", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

/** One thing the sheet was asked to do: the connection test, or one tool call. */
private data class McpTestJob(
    val serial: Int,
    val mode: String,
    val tool: String? = null,
    val args: JSONObject? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpTestSheet(
    server: MCPRepository.MCPServerConfig,
    onDismiss: () -> Unit,
    onEditServer: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var testJob by remember { mutableStateOf(McpTestJob(1, McpTestLogic.MODE_TEST)) }
    var testRunning by remember { mutableStateOf(true) }
    var testStep by remember { mutableStateOf("") }
    var testStartedAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var testWallMs by remember { mutableLongStateOf(0L) }
    var testOutcome by remember { mutableStateOf<McpTestLogic.Outcome?>(null) }
    var testRunner by remember { mutableStateOf<McpTestRunner?>(null) }

    var callJob by remember { mutableStateOf<McpTestJob?>(null) }
    var callRunning by remember { mutableStateOf(false) }
    var callStep by remember { mutableStateOf("") }
    var callStartedAt by remember { mutableLongStateOf(0L) }
    var callWallMs by remember { mutableLongStateOf(0L) }
    var callOutcome by remember { mutableStateOf<McpTestLogic.Outcome?>(null) }
    var callRunner by remember { mutableStateOf<McpTestRunner?>(null) }

    var tryTool by remember { mutableStateOf<McpTestLogic.ToolInfo?>(null) }
    var tryArgs by remember { mutableStateOf("{}") }
    var tryError by remember { mutableStateOf<String?>(null) }
    var serialCounter by remember { mutableIntStateOf(1) }

    // The connection test. Re-keyed by "Run again". Leaving the composition
    // (sheet closed) cancels the coroutine, and the runner then stops the probe.
    LaunchedEffect(testJob) {
        val runner = McpTestRunner(context)
        testRunner = runner
        testRunning = true
        testStep = ""
        testOutcome = null
        testStartedAt = System.currentTimeMillis()
        val outcome = runner.run(server, McpTestLogic.MODE_TEST) { step -> testStep = step }
        testWallMs = System.currentTimeMillis() - testStartedAt
        testOutcome = outcome
        testRunning = false
    }

    // One "Try tool" call, only ever started by the Call button.
    LaunchedEffect(callJob) {
        val job = callJob ?: return@LaunchedEffect
        val runner = McpTestRunner(context)
        callRunner = runner
        callRunning = true
        callStep = ""
        callOutcome = null
        callStartedAt = System.currentTimeMillis()
        val outcome = runner.run(server, McpTestLogic.MODE_CALL, job.tool, job.args) { step -> callStep = step }
        callWallMs = System.currentTimeMillis() - callStartedAt
        callOutcome = outcome
        callRunning = false
    }

    DisposableEffect(Unit) {
        onDispose {
            if (testRunning) testRunner?.cancel()
            if (callRunning) callRunner?.cancel()
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .padding(bottom = 32.dp)
                .imePadding()
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Test ${server.id}", style = MaterialTheme.typography.titleMedium)
            Text(
                (if (server.isStdio) "STDIO" else "HTTP") + " · " + McpTestLogic.redact(server.transportSummary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            val selected = tryTool
            if (selected != null) {
                McpTryToolPane(
                    tool = selected,
                    args = tryArgs,
                    onArgsChange = {
                        tryArgs = it
                        tryError = null
                    },
                    argsError = tryError,
                    running = callRunning,
                    runningStep = callStep,
                    startedAt = callStartedAt,
                    outcome = callOutcome,
                    wallMs = callWallMs,
                    isStdio = server.isStdio,
                    onCall = {
                        when (val check = McpTestLogic.validateArgs(tryArgs)) {
                            is McpTestLogic.ArgsCheck.Invalid -> tryError = check.message
                            is McpTestLogic.ArgsCheck.Ok -> {
                                tryError = null
                                serialCounter += 1
                                callJob = McpTestJob(serialCounter, McpTestLogic.MODE_CALL, selected.name, check.args)
                            }
                        }
                    },
                    onCancel = { callRunner?.cancel() },
                    onBack = {
                        if (callRunning) callRunner?.cancel()
                        tryTool = null
                        callOutcome = null
                        callJob = null
                    },
                )
            } else if (testRunning) {
                McpRunningPane(
                    stepId = testStep,
                    startedAt = testStartedAt,
                    isStdio = server.isStdio,
                    onCancel = { testRunner?.cancel() },
                )
            } else {
                McpOutcomePane(
                    serverId = server.id, // [T-coding-m15-mcp-tokens]
                    outcome = testOutcome,
                    wallMs = testWallMs,
                    onTryTool = { tool ->
                        tryTool = tool
                        tryArgs = McpTestLogic.argsTemplate(tool.inputSchema)
                        tryError = null
                        callOutcome = null
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val finished = testOutcome as? McpTestLogic.Outcome.Finished
                    if (finished != null) {
                        MinisTextButton(onClick = {
                            copyToClipboard(context, McpTestLogic.summaryText(finished.report, testWallMs))
                        }) { Text("Copy report") }
                    }
                    if (onEditServer != null && finished != null && !finished.report.succeeded) {
                        MinisTextButton(onClick = onEditServer) { Text("Edit server") }
                    }
                    MinisTextButton(onClick = {
                        serialCounter += 1
                        testJob = McpTestJob(serialCounter, McpTestLogic.MODE_TEST)
                    }) { Text("Run again") }
                    MinisTextButton(onClick = onDismiss) { Text("Close") }
                }
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    runCatching { cm.setPrimaryClip(ClipData.newPlainText("MCP test", text)) }
}

/** Elapsed time since [startedAt], refreshed a few times a second. */
@Composable
private fun elapsedSince(startedAt: Long): Long {
    var now by remember(startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(250)
        }
    }
    return (now - startedAt).coerceAtLeast(0L)
}

@Composable
private fun McpRunningPane(stepId: String, startedAt: Long, isStdio: Boolean, onCancel: () -> Unit) {
    val elapsed = elapsedSince(startedAt)
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                if (stepId.isEmpty()) "Starting the sandbox client…" else McpTestLogic.stepLabel(stepId) + "…",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                McpTestLogic.formatMs(elapsed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MinisTextButton(onClick = onCancel) { Text("Cancel") }
    }
    if (isStdio && elapsed > 8_000L) {
        Text(
            "A first run can take a while: the command may be downloading its packages.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun McpBanner(icon: ImageVector, tint: Color, title: String, detail: String?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tint.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            if (!detail.isNullOrEmpty()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun McpSectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun McpKeyValue(key: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            key,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(104.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** A block of monospace text that scrolls sideways instead of wrapping. */
@Composable
private fun McpCodeBlock(text: String, maxHeightDp: Int = 260) {
    SelectionContainer {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeightDp.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(10.dp),
        ) {
            Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun McpStepRows(report: McpTestLogic.Report, wallMs: Long) {
    McpSectionTitle("Timing")
    McpKeyValue("Total", McpTestLogic.formatMs(wallMs))
    for (step in report.steps) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (step.ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                contentDescription = if (step.ok) "ok" else "failed",
                tint = if (step.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                McpTestLogic.stepLabel(step.id),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Text(
                McpTestLogic.formatMs(step.ms),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val overhead = McpTestLogic.overheadMs(wallMs, report.steps)
    if (overhead > 0) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(22.dp))
            Text(
                "Sandbox and client startup",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                McpTestLogic.formatMs(overhead),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The failed steps of [report], each explained. */
@Composable
private fun McpErrors(report: McpTestLogic.Report, optionalOnly: Boolean) {
    for (step in report.steps) {
        val error = step.error ?: continue
        val optional = step.id in McpTestLogic.OPTIONAL_STEPS
        if (optional != optionalOnly) continue
        val ex = McpTestLogic.explain(error, step.id, report.isStdio, report.oauth, report.viaProxy)
        McpBanner(
            icon = Icons.Filled.Warning,
            tint = MaterialTheme.colorScheme.error,
            title = if (optional) "${McpTestLogic.stepLabel(step.id)}: ${ex.title}" else ex.title,
            detail = ex.advice,
        )
        if (error.message.isNotBlank()) McpCodeBlock(error.message, maxHeightDp = 140)
    }
}

@Composable
private fun McpOutcomePane(
    serverId: String, // [T-coding-m15-mcp-tokens] for the per-tool switches
    outcome: McpTestLogic.Outcome?,
    wallMs: Long,
    onTryTool: (McpTestLogic.ToolInfo) -> Unit,
) {
    when (outcome) {
        null -> Unit
        McpTestLogic.Outcome.Cancelled ->
            McpBanner(Icons.Filled.Info, MaterialTheme.colorScheme.onSurfaceVariant, "Cancelled", "The test was stopped.")
        is McpTestLogic.Outcome.NoResult ->
            McpBanner(Icons.Filled.Warning, MaterialTheme.colorScheme.error, outcome.title, outcome.detail)
        is McpTestLogic.Outcome.Finished -> McpReportPane(serverId, outcome.report, wallMs, onTryTool)
    }
}

@Composable
private fun McpReportPane(
    serverId: String, // [T-coding-m15-mcp-tokens]
    report: McpTestLogic.Report,
    wallMs: Long,
    onTryTool: (McpTestLogic.ToolInfo) -> Unit,
) {
    val ok = report.succeeded
    val counts = McpTestLogic.countsLine(report)
    McpBanner(
        icon = when {
            ok && !report.partial -> Icons.Filled.CheckCircle
            report.status == "cancelled" -> Icons.Filled.Info
            else -> Icons.Filled.Warning
        },
        tint = when {
            ok -> MaterialTheme.colorScheme.primary
            report.status == "cancelled" -> MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.error
        },
        title = McpTestLogic.headline(report),
        detail = listOf(McpTestLogic.formatMs(wallMs), counts).filter { it.isNotEmpty() }.joinToString(" · "),
    )
    if (report.status != "cancelled") McpErrors(report, optionalOnly = false)

    if (!report.enabled) {
        McpBanner(
            Icons.Filled.Info,
            MaterialTheme.colorScheme.onSurfaceVariant,
            "This server is switched off",
            "The test ran anyway. The agent cannot use the server until it is switched on.",
        )
    }
    for (warning in report.warnings) {
        McpBanner(Icons.Filled.Info, MaterialTheme.colorScheme.tertiary, "Note", warning)
    }
    if (report.stderrTail.isNotBlank()) {
        McpSectionTitle("Last output of the server process")
        McpCodeBlock(report.stderrTail, maxHeightDp = 180)
    }

    val serverLine = McpTestLogic.serverLine(report)
    if (serverLine.isNotEmpty() || report.protocolVersion.isNotEmpty()) {
        McpSectionTitle("Server")
        if (serverLine.isNotEmpty()) McpKeyValue("Name", serverLine)
        if (report.protocolVersion.isNotEmpty()) McpKeyValue("Protocol", report.protocolVersion)
        if (report.capabilities.isNotEmpty()) McpKeyValue("Capabilities", report.capabilities.joinToString(", "))
        McpKeyValue(
            "Route",
            when {
                report.isStdio -> "Process in the sandbox"
                report.viaProxy -> "HTTP via the MCP route in Settings > Network"
                else -> "HTTP, direct"
            } + if (report.oauth) " · OAuth" else "",
        )
        if (report.instructions.isNotBlank()) {
            McpExpandable("Server instructions") { McpCodeBlock(report.instructions, maxHeightDp = 200) }
        }
    }

    if (report.steps.isNotEmpty()) McpStepRows(report, wallMs)

    val tools = report.tools
    if (tools != null) {
        McpSectionTitle(
            "Tools (" + (if (report.toolsTotal > tools.size) report.toolsTotal else tools.size) +
                (if (report.toolsMore) "+" else "") + ")",
        )
        if (tools.isEmpty()) {
            Text(
                "The server offers no tools.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // [T-coding-m15-mcp-tokens] Each row carries a switch; say what it does.
        if (tools.isNotEmpty()) McpFootnote(MCP_TOOL_SWITCH_HINT)
        for (tool in tools) McpToolRow(serverId, tool, onTryTool)
        if (report.toolsTotal > tools.size) {
            McpFootnote("Showing the first ${tools.size} of ${report.toolsTotal}.")
        }
        if (report.toolsMore) {
            McpFootnote(
                "The server has more tools on further pages. The app's client reads only the first page, " +
                    "so the agent sees the same list as above.",
            )
        }
    }

    val resources = report.resources
    if (resources != null) {
        McpSectionTitle(
            "Resources (" + (if (report.resourcesTotal > resources.size) report.resourcesTotal else resources.size) +
                (if (report.resourcesMore) "+" else "") + ")",
        )
        for (r in resources) {
            McpNamedRow(
                r.name.ifBlank { r.uri },
                listOf(r.uri.takeIf { it.isNotBlank() && it != r.name.ifBlank { r.uri } }, r.mimeType, r.description)
                    .filter { !it.isNullOrBlank() }.joinToString(" · "),
            )
        }
        if (report.resourcesTotal > resources.size) {
            McpFootnote("Showing the first ${resources.size} of ${report.resourcesTotal}.")
        }
    }

    val prompts = report.prompts
    if (prompts != null) {
        McpSectionTitle(
            "Prompts (" + (if (report.promptsTotal > prompts.size) report.promptsTotal else prompts.size) +
                (if (report.promptsMore) "+" else "") + ")",
        )
        for (p in prompts) {
            McpNamedRow(
                p.name,
                listOf(
                    p.description,
                    if (p.arguments.isEmpty()) "" else "Arguments: " + p.arguments.joinToString(", "),
                ).filter { it.isNotBlank() }.joinToString(" · "),
            )
        }
        if (report.promptsTotal > prompts.size) {
            McpFootnote("Showing the first ${prompts.size} of ${report.promptsTotal}.")
        }
    }

    if (report.status != "cancelled") McpErrors(report, optionalOnly = true)
}

@Composable
private fun McpFootnote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun McpNamedRow(name: String, detail: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        if (detail.isNotBlank()) {
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun McpExpandable(title: String, content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { open = !open }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Icon(
            if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
            contentDescription = if (open) "Collapse" else "Expand",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (open) content()
}

@Composable
private fun McpToolRow(serverId: String, tool: McpTestLogic.ToolInfo, onTryTool: (McpTestLogic.ToolInfo) -> Unit) {
    var open by remember(tool.name) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { open = !open }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(tool.name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                val line = if (open) tool.description.trim() else McpTestLogic.firstLine(tool.description, 140)
                if (line.isNotEmpty()) {
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (open) 40 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // [T-coding-m15-mcp-tokens] Off = hidden from the agent, not callable.
            McpToolSwitch(serverId, tool.name)
            Spacer(Modifier.width(8.dp))
            Icon(
                if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (open) "Collapse" else "Expand",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (open) {
            if (tool.title.isNotBlank() && tool.title != tool.name) McpFootnote(tool.title)
            when {
                tool.inputSchema != null -> {
                    McpFootnote("Input schema")
                    Spacer(Modifier.height(4.dp))
                    McpCodeBlock(tool.inputSchema, maxHeightDp = 220)
                }
                tool.schemaTooLarge -> McpFootnote("The input schema is too large to show here.")
                else -> McpFootnote("No input schema.")
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MinisTextButton(onClick = { onTryTool(tool) }) { Text("Try tool") }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }
}

@Composable
private fun McpTryToolPane(
    tool: McpTestLogic.ToolInfo,
    args: String,
    onArgsChange: (String) -> Unit,
    argsError: String?,
    running: Boolean,
    runningStep: String,
    startedAt: Long,
    outcome: McpTestLogic.Outcome?,
    wallMs: Long,
    isStdio: Boolean,
    onCall: () -> Unit,
    onCancel: () -> Unit,
    onBack: () -> Unit,
) {
    McpSectionTitle("Try tool")
    Text(tool.name, style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace)
    McpBanner(
        Icons.Filled.Info,
        MaterialTheme.colorScheme.tertiary,
        "This really calls the tool",
        "Whatever the tool does (send, write, delete, spend) will happen on the server, once, with the " +
            "arguments below. Nothing is called until you press Call.",
    )
    if (tool.inputSchema != null) {
        McpExpandable("Input schema") { McpCodeBlock(tool.inputSchema, maxHeightDp = 200) }
    }
    OutlinedTextField(
        value = args,
        onValueChange = onArgsChange,
        modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
        label = { Text("Arguments (JSON object)") },
        isError = argsError != null,
        supportingText = if (argsError != null) ({ Text(argsError) }) else null,
        enabled = !running,
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
    )
    if (running) {
        McpRunningPane(stepId = runningStep, startedAt = startedAt, isStdio = isStdio, onCancel = onCancel)
    } else {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            MinisTextButton(onClick = onBack) { Text("Back to results") }
            MinisTextButton(onClick = onCall) { Text(if (outcome == null) "Call" else "Call again") }
        }
    }
    if (!running) {
        when (outcome) {
            null -> Unit
            McpTestLogic.Outcome.Cancelled -> McpBanner(
                Icons.Filled.Info,
                MaterialTheme.colorScheme.onSurfaceVariant,
                "Cancelled",
                "The call was stopped here. If the request had already reached the server, the tool may still have run.",
            )
            is McpTestLogic.Outcome.NoResult ->
                McpBanner(Icons.Filled.Warning, MaterialTheme.colorScheme.error, outcome.title, outcome.detail)
            is McpTestLogic.Outcome.Finished -> McpCallResult(outcome.report, wallMs)
        }
    }
}

@Composable
private fun McpCallResult(report: McpTestLogic.Report, wallMs: Long) {
    val call = report.call
    val toolFailed = call?.isError == true
    val callStep = report.steps.firstOrNull { it.id == "call" }
    McpBanner(
        icon = if (report.succeeded && !toolFailed) Icons.Filled.CheckCircle else Icons.Filled.Warning,
        tint = if (report.succeeded && !toolFailed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        title = McpTestLogic.headline(report),
        detail = if (callStep != null && callStep.ok) {
            "Call ${McpTestLogic.formatMs(callStep.ms)} · total ${McpTestLogic.formatMs(wallMs)}"
        } else {
            McpTestLogic.formatMs(wallMs)
        },
    )
    if (report.status != "cancelled") McpErrors(report, optionalOnly = false)
    if (report.status == "timeout" || report.status == "cancelled") {
        McpFootnote("If the request had already reached the server, the tool may still have run.")
    }
    if (report.stderrTail.isNotBlank()) {
        McpSectionTitle("Last output of the server process")
        McpCodeBlock(report.stderrTail, maxHeightDp = 160)
    }
    if (call != null) {
        McpSectionTitle(if (toolFailed) "Tool error" else "Result")
        if (call.text.isNotEmpty()) {
            McpCodeBlock(call.text)
            if (call.textTruncated) McpFootnote("The text was cut; the agent would receive all of it.")
        } else {
            McpFootnote("The tool returned no text.")
        }
        if (call.otherParts > 0) {
            McpFootnote("Plus ${call.otherParts} non-text part(s) (image, audio or resource), not shown.")
        }
        if (call.raw.isNotEmpty()) {
            McpExpandable("Raw response") {
                McpCodeBlock(call.raw)
                if (call.rawTruncated) McpFootnote("The raw response was cut.")
            }
        }
    }
}
