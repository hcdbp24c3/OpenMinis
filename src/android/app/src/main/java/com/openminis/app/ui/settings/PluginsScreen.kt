package com.openminis.app.ui.settings

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.ui.components.safeLaunchPicker
import com.openminis.app.plugins.PluginBundle
import com.openminis.app.plugins.PluginException
import com.openminis.app.plugins.PluginSources
import com.openminis.app.plugins.PluginStore
import com.openminis.app.plugins.Plugins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [T-coding-m14-plugins] Settings › Plugins.
 *
 * The list of installed plugins, the three ways to install one (a zip file,
 * a folder in the sandbox, a repository or zip link), and for each plugin
 * exactly what it brings. Skills and slash commands have plain switches.
 * MCP servers, hooks and sub-agents are off until the user reads the exact
 * commands and links in a dialog and allows them.
 *
 * Nothing here runs plugin code: installing only unpacks and reads files.
 * Strings are literals, like the other screens of this fork.
 */
@Composable
fun PluginsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()

    var records by remember { mutableStateOf<List<PluginStore.Record>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var selectedContents by remember { mutableStateOf<PluginBundle.Contents?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<Pair<String, String>?>(null) }
    var prepared by remember { mutableStateOf<Plugins.Prepared?>(null) }
    var showInstall by remember { mutableStateOf(false) }
    var askLink by remember { mutableStateOf(false) }
    var askFolder by remember { mutableStateOf(false) }
    var allowKind by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }

    LaunchedEffect(refresh, selectedId) {
        val id = selectedId
        val result = withContext(Dispatchers.IO) {
            val list = try {
                Plugins.store(appContext).list()
            } catch (_: Throwable) {
                emptyList()
            }
            val contents = if (id == null) null else try {
                Plugins.contents(appContext, id)
            } catch (_: Throwable) {
                null
            }
            Pair(list, contents)
        }
        records = result.first
        selectedContents = result.second
        loaded = true
        if (id != null && result.first.none { it.id == id }) selectedId = null
    }

    // A plugin that was fetched but never confirmed leaves nothing behind.
    DisposableEffect(Unit) {
        onDispose {
            val left = prepared
            if (left != null) Plugins.discard(left)
        }
    }

    fun problems(title: String, list: List<String>) {
        if (list.isNotEmpty()) message = Pair(title, list.joinToString("\n\n"))
    }

    /** Run [work] off the main thread with a progress line; show what went wrong, if anything. */
    fun run(label: String, work: () -> List<String>) {
        if (busy != null) return
        busy = label
        scope.launch {
            val result: Pair<List<String>, String?> = withContext(Dispatchers.IO) {
                try {
                    Pair(work(), null)
                } catch (e: PluginException) {
                    Pair(emptyList(), e.message ?: "Something went wrong.")
                } catch (e: Throwable) {
                    Pair(emptyList(), e.message ?: e.javaClass.simpleName)
                }
            }
            busy = null
            refresh++
            val error = result.second
            if (error != null) message = Pair("Could not finish", error) else problems("Done, with notes", result.first)
        }
    }

    /** Fetch and read a plugin, then show it for confirmation. */
    fun prepare(label: String, fetch: () -> Plugins.Prepared) {
        if (busy != null) return
        busy = label
        scope.launch {
            val result: Pair<Plugins.Prepared?, String?> = withContext(Dispatchers.IO) {
                try {
                    Pair(fetch(), null)
                } catch (e: PluginException) {
                    Pair(null, e.message ?: "Something went wrong.")
                } catch (e: Throwable) {
                    Pair(null, e.message ?: e.javaClass.simpleName)
                }
            }
            busy = null
            val got = result.first
            if (got != null) {
                prepared = got
            } else {
                message = Pair("Could not read the plugin", result.second ?: "Something went wrong.")
            }
        }
    }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            prepare("Reading the zip…") {
                val name = displayName(appContext, uri)
                val stream = appContext.contentResolver.openInputStream(uri)
                    ?: throw PluginException("That file could not be opened.")
                stream.use { Plugins.prepareFromZip(appContext, it, name) }
            }
        }
    }

    BackHandler(enabled = selectedId != null) { selectedId = null }

    val selected = records.firstOrNull { it.id == selectedId }

    if (selected == null) {
        SettingsScaffold(title = "Plugins", onBack = onBack) {
            if (busy != null) BusyLine(busy.orEmpty())
            SettingsSection(
                footer = "A plugin is a folder of skills, slash commands, sub-agents, MCP servers and hooks made by someone else. " +
                    "Installing one only unpacks and reads its files. Skills and commands work as soon as the plugin is on; " +
                    "anything that can run a program or reach the network stays off until you allow it on the plugin's page.",
            ) {
                SettingsRow(
                    title = "Install a plugin",
                    subtitle = "From a zip file, a sandbox folder or a repository link",
                    onClick = { showInstall = true },
                    showDivider = false,
                )
            }
            SettingsSection(header = "Installed") {
                if (loaded && records.isEmpty()) {
                    SettingsRow(title = "No plugins yet", showDivider = false)
                }
                records.forEachIndexed { index, r ->
                    SettingsRow(
                        title = r.name,
                        subtitle = listSubtitle(r),
                        onClick = { selectedId = r.id },
                        showDivider = index < records.size - 1,
                        minHeight = 72.dp,
                    )
                }
            }
        }
    } else {
        val r = selected
        val c = selectedContents
        SettingsScaffold(title = r.name, onBack = { selectedId = null }) {
            if (busy != null) BusyLine(busy.orEmpty())
            SettingsSection(
                footer = if (r.description.isNotEmpty()) r.description else null,
            ) {
                SettingsSwitchRow(
                    title = "Enabled",
                    subtitle = if (r.enabled) "Its skills and commands are available" else "Nothing from this plugin is active",
                    checked = r.enabled,
                    onCheckedChange = { on -> run(if (on) "Turning on…" else "Turning off…") { Plugins.setEnabled(appContext, r.id, on) } },
                    enabled = busy == null,
                )
                SettingsValueRow(title = "Version", value = r.version)
                SettingsValueRow(title = "Id", value = r.id)
                if (r.author.isNotEmpty()) SettingsValueRow(title = "Author", value = r.author)
                SettingsRow(title = "Source", subtitle = sourceText(r))
                if (r.homepage.isNotEmpty()) SettingsRow(title = "Homepage", subtitle = r.homepage)
                SettingsRow(
                    title = "Content fingerprint",
                    subtitle = "SHA-256 " + r.hash.take(16) + "…",
                    showDivider = false,
                )
            }

            if (c == null) {
                SettingsSection(footer = "This plugin's files can no longer be read. Remove it and install it again.") {}
            } else {
                if (c.skills.isNotEmpty()) {
                    SettingsSection(
                        header = "Skills (${c.skills.size})",
                        footer = "Listed for the model like your own skills, marked as coming from a third-party plugin. " +
                            "Also shown under Settings › Skills, where they can be switched per chat.",
                    ) {
                        c.skills.forEachIndexed { index, s ->
                            SettingsSwitchRow(
                                title = s.name,
                                subtitle = s.description.ifEmpty { null },
                                checked = r.enabled && s.slug !in r.disabledSkills,
                                onCheckedChange = { on -> run("Updating skills…") { Plugins.setSkillEnabled(appContext, r.id, s.slug, on) } },
                                enabled = r.enabled && busy == null,
                                showDivider = index < c.skills.size - 1,
                            )
                        }
                    }
                }
                if (c.commands.isNotEmpty()) {
                    SettingsSection(
                        header = "Slash commands (${c.commands.size})",
                        footer = "Choosing one in the / menu only fills the message box; nothing is sent until you send it. " +
                            "Your own command with the same name wins.",
                    ) {
                        c.commands.forEachIndexed { index, cmd ->
                            SettingsSwitchRow(
                                title = "/" + cmd.name,
                                subtitle = cmd.description.ifEmpty { null },
                                checked = r.enabled && cmd.name !in r.disabledCommands,
                                onCheckedChange = { on ->
                                    run("Updating commands…") {
                                        Plugins.setCommandEnabled(appContext, r.id, cmd.name, on)
                                        emptyList()
                                    }
                                },
                                enabled = r.enabled && busy == null,
                                showDivider = index < c.commands.size - 1,
                            )
                        }
                    }
                }
                if (c.mcp.isNotEmpty()) {
                    GatedSection(
                        header = "MCP servers (${c.mcp.size})",
                        what = "These start a program in the sandbox or connect to a server on the network.",
                        lines = c.mcp.map { it.name + ":  " + it.summary() },
                        allowedFingerprint = r.mcpAllowed,
                        currentFingerprint = c.mcpFingerprint(),
                        pluginEnabled = r.enabled,
                        busy = busy != null,
                        onAllow = { allowKind = Plugins.KIND_MCP },
                        onStop = { run("Removing the MCP servers…") { Plugins.allow(appContext, r.id, Plugins.KIND_MCP, false) } },
                    )
                }
                if (c.hooks.isNotEmpty()) {
                    GatedSection(
                        header = "Hooks (${c.hooks.size})",
                        what = "These shell commands run by themselves in the sandbox when the event happens.",
                        lines = c.hooks.map { it.summary() },
                        allowedFingerprint = r.hooksAllowed,
                        currentFingerprint = c.hooksFingerprint(),
                        pluginEnabled = r.enabled,
                        busy = busy != null,
                        onAllow = { allowKind = Plugins.KIND_HOOKS },
                        onStop = { run("Switching the hooks off…") { Plugins.allow(appContext, r.id, Plugins.KIND_HOOKS, false) } },
                    )
                }
                if (c.agents.isNotEmpty()) {
                    GatedSection(
                        header = "Sub-agents (${c.agents.size})",
                        what = "These are added to your sub-agent list; their instructions steer a helper the agent can start.",
                        lines = c.agents.map { it.name + (if (it.description.isEmpty()) "" else " — " + it.description) },
                        allowedFingerprint = r.agentsAllowed,
                        currentFingerprint = c.agentsFingerprint(),
                        pluginEnabled = r.enabled,
                        busy = busy != null,
                        onAllow = { allowKind = Plugins.KIND_AGENTS },
                        onStop = { run("Removing the sub-agents…") { Plugins.allow(appContext, r.id, Plugins.KIND_AGENTS, false) } },
                    )
                }
                if (c.notes.isNotEmpty()) {
                    SettingsSection(header = "Not used from this plugin") {
                        SettingsCardBlock {
                            Text(
                                c.notes.joinToString("\n") { "• $it" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            SettingsSection {
                if (r.sourceKind != PluginSources.KIND_ZIP) {
                    SettingsRow(
                        title = "Check for an update",
                        subtitle = "Fetches the source again and shows what would change",
                        onClick = {
                            prepare("Fetching…") { Plugins.prepareUpdate(appContext, r) }
                        },
                        showChevron = false,
                    )
                } else {
                    SettingsRow(
                        title = "Update",
                        subtitle = "Installed from a zip file: install the newer zip to update it",
                    )
                }
                SettingsRow(
                    title = "Remove plugin",
                    titleColor = MaterialTheme.colorScheme.error,
                    onClick = { confirmRemove = true },
                    showChevron = false,
                    showDivider = false,
                )
            }
        }
    }

    // ----------------------------------------------------------- dialogs

    if (showInstall) {
        AlertDialog(
            onDismissRequest = { showInstall = false },
            title = { Text("Install a plugin") },
            text = {
                Column {
                    SettingsRow(
                        title = "Zip file",
                        subtitle = "Pick a .zip from this device",
                        onClick = {
                            showInstall = false
                            zipPicker.safeLaunchPicker(
                                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                                context,
                                "PluginsScreen",
                            )
                        },
                        showChevron = false,
                    )
                    SettingsRow(
                        title = "Sandbox folder",
                        subtitle = "A folder the agent can see, such as /var/minis/shared/my-plugin",
                        onClick = {
                            showInstall = false
                            askFolder = true
                        },
                        showChevron = false,
                    )
                    SettingsRow(
                        title = "Repository or zip link",
                        subtitle = "owner/repo, a GitHub, GitLab or Gitea link, or an https link to a .zip",
                        onClick = {
                            showInstall = false
                            askLink = true
                        },
                        showChevron = false,
                        showDivider = false,
                    )
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showInstall = false }) { Text("Cancel") } },
        )
    }

    if (askLink) {
        InputDialog(
            title = "Repository or zip link",
            hint = "owner/repo",
            help = "Public repositories only. The repository is downloaded as a zip archive over HTTPS; nothing in it is run. " +
                "Add @branch-or-tag for a version and #folder for a plugin inside a bigger repository.",
            confirm = "Fetch",
            onDismiss = { askLink = false },
            onConfirm = { text ->
                askLink = false
                prepare("Downloading…") { Plugins.prepareFromUrl(appContext, text) }
            },
        )
    }

    if (askFolder) {
        InputDialog(
            title = "Sandbox folder",
            hint = "/var/minis/shared/my-plugin",
            help = "The folder is copied; later changes to it do not reach the installed plugin until you update it.",
            confirm = "Read",
            onDismiss = { askFolder = false },
            onConfirm = { text ->
                askFolder = false
                prepare("Reading the folder…") { Plugins.prepareFromFolder(appContext, text) }
            },
        )
    }

    val shown = prepared
    if (shown != null) {
        val m = shown.contents.manifest
        val existing = shown.existing
        AlertDialog(
            onDismissRequest = {},
            title = { Text(if (existing == null) "Install \"${m.name}\"?" else "Update \"${m.name}\"?") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    if (existing != null) {
                        Text("Version: " + shown.change, fontWeight = FontWeight.SemiBold)
                        if (existing.sourceLabel != shown.sourceLabel) {
                            Text(
                                "This replaces the plugin with the same id (${m.id}) that came from ${existing.sourceLabel}.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    } else {
                        Text("Version " + m.version + (if (m.author.isEmpty()) "" else " · by " + m.author))
                    }
                    if (m.description.isNotEmpty()) {
                        Text(m.description, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                    }
                    Text(
                        "From: " + shown.sourceLabel + (if (shown.sourceSubdir.isEmpty()) "" else "  (folder " + shown.sourceSubdir + ")") +
                            "\n" + shown.files + " files, " + sizeText(shown.bytes) + "\nSHA-256 " + shown.hash.take(16) + "…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Text("Active once installed", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                    Text(
                        passiveText(shown.contents),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val gated = gatedText(shown.contents)
                    if (gated.isNotEmpty()) {
                        Text("Stays off until you allow it", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                        SelectionContainer {
                            Text(gated, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                        }
                    }
                    if (shown.contents.notes.isNotEmpty()) {
                        Text("Not used", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                        Text(
                            shown.contents.notes.joinToString("\n") { "• $it" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        "Skills are instructions the model reads. Install plugins only from people you trust.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !shown.isNoChange,
                    onClick = {
                        prepared = null
                        run(if (existing == null) "Installing…" else "Updating…") {
                            val done = Plugins.install(appContext, shown)
                            done.second
                        }
                    },
                ) { Text(if (shown.isNoChange) "Up to date" else if (existing == null) "Install" else "Update") }
            },
            dismissButton = {
                TextButton(onClick = {
                    prepared = null
                    scope.launch(Dispatchers.IO) { Plugins.discard(shown) }
                }) { Text(if (shown.isNoChange) "Close" else "Cancel") }
            },
        )
    }

    val kind = allowKind
    if (kind != null && selected != null && selectedContents != null) {
        val c = selectedContents!!
        val title: String
        val warning: String
        val lines: List<String>
        when (kind) {
            Plugins.KIND_MCP -> {
                title = "Allow these MCP servers?"
                warning = "Each one below starts a program inside the sandbox, or connects to a server on the network, whenever the " +
                    "agent uses it. A program can read and change the files the sandbox can reach and use the network. " +
                    "Values of environment variables and headers are not shown; only their names."
                lines = c.mcp.map { it.name + ":\n  " + it.summary() }
            }
            Plugins.KIND_HOOKS -> {
                title = "Allow these hooks?"
                warning = "Each shell command below runs by itself inside the sandbox when its event happens, without asking. " +
                    "It can read and change the files the sandbox can reach and use the network."
                lines = c.hooks.map { it.summary() }
            }
            else -> {
                title = "Add these sub-agents?"
                warning = "Each one is added to your sub-agent list with the plugin author's instructions, shown in full below. " +
                    "The agent may start them as helpers, and a helper follows these instructions."
                lines = c.agents.map {
                    it.name + (if (it.description.isEmpty()) "" else " — " + it.description) + "\n" + it.instructions
                }
            }
        }
        AlertDialog(
            onDismissRequest = { allowKind = null },
            title = { Text(title) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    SelectionContainer {
                        Text(
                            lines.joinToString("\n\n"),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    Text(
                        "If an update changes this list, it is switched off again until you allow the new one.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    allowKind = null
                    val id = selected.id
                    run("Applying…") { Plugins.allow(appContext, id, kind, true) }
                }) { Text("Allow", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { allowKind = null }) { Text("Cancel") } },
        )
    }

    if (confirmRemove && selected != null) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove \"${selected.name}\"?") },
            text = {
                Text(
                    "Its skills, commands, MCP servers, hooks and sub-agents are taken out and its files deleted. " +
                        "Your own skills and settings are not touched.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    val id = selected.id
                    selectedId = null
                    run("Removing…") { Plugins.remove(appContext, id) }
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
        )
    }

    val note = message
    if (note != null) {
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text(note.first) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer { Text(note.second) }
                }
            },
            confirmButton = { TextButton(onClick = { message = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun BusyLine(text: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

/** One of the kinds that need the user's explicit yes: shows exactly what it holds and its state. */
@Composable
private fun GatedSection(
    header: String,
    what: String,
    lines: List<String>,
    allowedFingerprint: String,
    currentFingerprint: String,
    pluginEnabled: Boolean,
    busy: Boolean,
    onAllow: () -> Unit,
    onStop: () -> Unit,
) {
    val state = PluginsScreenText.gateState(allowedFingerprint, currentFingerprint)
    val footer = what + " " + when (state) {
        PluginsScreenText.GATE_ON -> if (pluginEnabled) "Allowed by you." else "Allowed by you; inactive while the plugin is off."
        PluginsScreenText.GATE_CHANGED -> "Switched off: an update changed this list since you allowed it. Review it again."
        else -> "Off until you allow it."
    }
    SettingsSection(header = header, footer = footer) {
        SettingsCardBlock {
            SelectionContainer {
                Text(
                    lines.joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (state == PluginsScreenText.GATE_ON) {
            SettingsRow(
                title = "Switch off",
                onClick = if (busy) null else onStop,
                showChevron = false,
                showDivider = false,
            )
        } else {
            SettingsRow(
                title = if (state == PluginsScreenText.GATE_CHANGED) "Review and allow again…" else "Review and allow…",
                titleColor = MaterialTheme.colorScheme.primary,
                onClick = if (busy) null else onAllow,
                showChevron = false,
                showDivider = false,
            )
        }
    }
}

@Composable
private fun InputDialog(
    title: String,
    hint: String,
    help: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(500) },
                    singleLine = true,
                    placeholder = { Text(hint) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    help,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onConfirm(text.trim()) }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun displayName(context: android.content.Context, uri: Uri): String {
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
    } catch (_: Exception) {
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "plugin.zip"
}

private fun listSubtitle(r: PluginStore.Record): String = PluginsScreenText.listSubtitle(
    r.version, r.enabled, r.applied.skills.size, r.applied.mcp.size, r.applied.agents.size, r.applied.hooks,
)

private fun sourceText(r: PluginStore.Record): String {
    val kind = when (r.sourceKind) {
        PluginSources.KIND_ZIP -> "Zip file"
        PluginSources.KIND_FOLDER -> "Sandbox folder"
        else -> "Link"
    }
    return kind + ": " + r.sourceLabel + (if (r.sourceSubdir.isEmpty()) "" else "  (folder " + r.sourceSubdir + ")")
}

private fun sizeText(bytes: Long): String = PluginsScreenText.sizeText(bytes)

private fun passiveText(c: PluginBundle.Contents): String {
    val parts = ArrayList<String>()
    if (c.skills.isNotEmpty()) parts.add("Skills: " + c.skills.joinToString(", ") { it.name })
    if (c.commands.isNotEmpty()) parts.add("Slash commands: " + c.commands.joinToString(", ") { "/" + it.name })
    return if (parts.isEmpty()) "Nothing." else parts.joinToString("\n")
}

private fun gatedText(c: PluginBundle.Contents): String {
    val parts = ArrayList<String>()
    for (m in c.mcp) parts.add("MCP " + m.name + ": " + m.summary())
    for (h in c.hooks) parts.add("Hook " + h.summary())
    for (a in c.agents) parts.add("Sub-agent " + a.name)
    return parts.joinToString("\n")
}

/** The screen's small wording rules, kept apart from the composables so they can be unit-tested. */
internal object PluginsScreenText {
    const val GATE_OFF = 0
    const val GATE_ON = 1
    const val GATE_CHANGED = 2

    /** Off, on, or "was allowed but what it holds changed since" (which counts as off). */
    fun gateState(allowed: String, current: String): Int = when {
        allowed.isEmpty() -> GATE_OFF
        allowed == current -> GATE_ON
        else -> GATE_CHANGED
    }

    fun listSubtitle(version: String, enabled: Boolean, skills: Int, mcp: Int, agents: Int, hooks: Boolean): String {
        if (!enabled) return "v$version · Off"
        val parts = ArrayList<String>()
        if (skills > 0) parts.add(if (skills == 1) "1 skill" else "$skills skills")
        if (mcp > 0) parts.add(if (mcp == 1) "1 MCP server" else "$mcp MCP servers")
        if (agents > 0) parts.add(if (agents == 1) "1 sub-agent" else "$agents sub-agents")
        if (hooks) parts.add("hooks")
        return "v$version · On" + (if (parts.isEmpty()) "" else " · " + parts.joinToString(", "))
    }

    fun sizeText(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> (bytes / 1024L).toString() + " KB"
        else -> {
            val tenths = bytes * 10L / (1024L * 1024L)
            (tenths / 10L).toString() + "." + (tenths % 10L).toString() + " MB"
        }
    }
}
