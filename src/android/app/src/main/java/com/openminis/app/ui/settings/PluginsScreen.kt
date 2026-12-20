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
import com.openminis.app.plugins.PluginMarketStore
import com.openminis.app.plugins.PluginMarketplace
import com.openminis.app.plugins.PluginPrefs
import com.openminis.app.plugins.PluginSources
import com.openminis.app.plugins.PluginStore
import com.openminis.app.plugins.PluginUpdates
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
 *
 * [T-coding-m15-plugins] Also: installing from npm and from marketplaces
 * the user added (their own pages inside this screen), "Check for updates"
 * (looks only, never installs) and "Update" for one plugin or for all.
 * Every install and update still goes through the same confirmation
 * dialog, which now also says what happens to the gated parts.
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
    // [T-coding-m15-plugins] npm, marketplaces, updates.
    var updates by remember { mutableStateOf<Map<String, PluginUpdates.State>>(emptyMap()) }
    var prefs by remember { mutableStateOf(PluginPrefs.Settings()) }
    var markets by remember { mutableStateOf<List<PluginMarketStore.Market>>(emptyList()) }
    // null = not in the marketplace pages, "" = the list of marketplaces, else one marketplace's id.
    var marketPage by remember { mutableStateOf<String?>(null) }
    var marketDoc by remember { mutableStateOf<PluginMarketplace.Doc?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var entryShown by remember { mutableStateOf<PluginMarketplace.Entry?>(null) }
    var askNpm by remember { mutableStateOf(false) }
    var askMarket by remember { mutableStateOf(false) }
    var askRegistry by remember { mutableStateOf(false) }
    var confirmRemoveMarket by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf<Plugins.Batch?>(null) }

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
            val extra = try {
                Triple(Plugins.prefs(appContext).updates(), Plugins.prefs(appContext).settings(), Plugins.marketStore(appContext).list())
            } catch (_: Throwable) {
                Triple(emptyMap<String, PluginUpdates.State>(), PluginPrefs.Settings(), emptyList<PluginMarketStore.Market>())
            }
            Triple(list, contents, extra)
        }
        records = result.first
        selectedContents = result.second
        updates = result.third.first
        prefs = result.third.second
        markets = result.third.third
        loaded = true
        if (id != null && result.first.none { it.id == id }) selectedId = null
    }

    // The stored list of the marketplace that is open.
    LaunchedEffect(refresh, marketPage) {
        val id = marketPage
        marketDoc = if (id.isNullOrEmpty()) null else withContext(Dispatchers.IO) {
            try {
                Plugins.marketDoc(appContext, id)
            } catch (_: Throwable) {
                null
            }
        }
    }

    // Only when the user switched it on, at most once a day, and it only looks: nothing is installed.
    LaunchedEffect(Unit) {
        val checked = withContext(Dispatchers.IO) {
            try {
                Plugins.autoCheckIfDue(appContext)
            } catch (_: Throwable) {
                null
            }
        }
        if (checked != null) refresh++
    }

    // A plugin that was fetched but never confirmed leaves nothing behind.
    DisposableEffect(Unit) {
        onDispose {
            val left = prepared
            if (left != null) Plugins.discard(left)
            val many = batch
            if (many != null) for (p in many.ready) Plugins.discard(p)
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

    /** Run [work] off the main thread and show what it says under [title]. */
    fun report(label: String, title: String, work: () -> String) {
        if (busy != null) return
        busy = label
        scope.launch {
            val result: Pair<String, String?> = withContext(Dispatchers.IO) {
                try {
                    Pair(work(), null)
                } catch (e: PluginException) {
                    Pair("", e.message ?: "Something went wrong.")
                } catch (e: Throwable) {
                    Pair("", e.message ?: e.javaClass.simpleName)
                }
            }
            busy = null
            refresh++
            val error = result.second
            if (error != null) message = Pair("Could not finish", error) else if (result.first.isNotEmpty()) message = Pair(title, result.first)
        }
    }

    /** Fetch every plugin that changed at its source, then show them together for one confirmation. */
    fun updateAll() {
        if (busy != null) return
        busy = "Fetching updates…"
        scope.launch {
            val result: Pair<Plugins.Batch?, String?> = withContext(Dispatchers.IO) {
                try {
                    Pair(Plugins.prepareUpdateAll(appContext), null)
                } catch (e: Throwable) {
                    Pair(null, e.message ?: e.javaClass.simpleName)
                }
            }
            busy = null
            refresh++
            val got = result.first
            if (got == null) {
                message = Pair("Could not finish", result.second ?: "Something went wrong.")
            } else if (got.ready.isEmpty()) {
                message = Pair("Nothing to update", PluginsScreenText.batchSummary(0, got.upToDate, got.skipped, got.problems))
            } else {
                batch = got
            }
        }
    }

    /** Download a marketplace's list, keep it, and open it. Installs nothing. */
    fun addMarket(input: String) {
        if (busy != null) return
        busy = "Downloading the list…"
        scope.launch {
            val result: Pair<PluginMarketStore.Market?, String?> = withContext(Dispatchers.IO) {
                try {
                    Pair(Plugins.addMarket(appContext, input), null)
                } catch (e: PluginException) {
                    Pair(null, e.message ?: "Something went wrong.")
                } catch (e: Throwable) {
                    Pair(null, e.message ?: e.javaClass.simpleName)
                }
            }
            busy = null
            refresh++
            val added = result.first
            if (added != null) {
                marketQuery = ""
                marketPage = added.id
            } else {
                message = Pair("Could not add the marketplace", result.second ?: "Something went wrong.")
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

    BackHandler(enabled = selectedId != null || marketPage != null) {
        if (selectedId != null) selectedId = null else if (marketPage.isNullOrEmpty()) marketPage = null else marketPage = ""
    }

    val selected = records.firstOrNull { it.id == selectedId }
    val openMarket = markets.firstOrNull { it.id == marketPage }

    if (selected == null && marketPage != null && openMarket == null) {
        // ------------------------------------------------ marketplaces
        SettingsScaffold(title = "Marketplaces", onBack = { marketPage = null }) {
            if (busy != null) BusyLine(busy.orEmpty())
            SettingsSection(
                footer = "A marketplace is a list of plugins that someone publishes, usually as a file in a repository. " +
                    "None is built in: you add the ones you trust. Adding or refreshing one only downloads its list; " +
                    "nothing is installed until you pick a plugin and confirm it.",
            ) {
                SettingsRow(
                    title = "Add a marketplace",
                    subtitle = "owner/repo or a link to a marketplace.json",
                    onClick = { askMarket = true },
                    showDivider = false,
                )
            }
            SettingsSection(header = "Added") {
                if (markets.isEmpty()) SettingsRow(title = "No marketplaces yet", showDivider = false)
                markets.forEachIndexed { index, m ->
                    SettingsRow(
                        title = m.name,
                        subtitle = m.source + " · " + PluginsScreenText.count(m.entryCount, "plugin"),
                        onClick = {
                            marketQuery = ""
                            marketPage = m.id
                        },
                        showDivider = index < markets.size - 1,
                        minHeight = 72.dp,
                    )
                }
            }
        }
    } else if (selected == null && openMarket != null) {
        // ---------------------------------------------- one marketplace
        val doc = marketDoc
        val all = doc?.entries ?: emptyList()
        val found = PluginMarketplace.search(all, marketQuery)
        val visible = found.take(PluginsScreenText.MAX_ENTRIES_SHOWN)
        SettingsScaffold(title = openMarket.name, onBack = { marketPage = "" }) {
            if (busy != null) BusyLine(busy.orEmpty())
            SettingsSection(
                footer = listOf(openMarket.description, if (openMarket.owner.isEmpty()) "" else "Published by " + openMarket.owner)
                    .filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { null },
            ) {
                SettingsRow(title = "Source", subtitle = openMarket.source)
                SettingsRow(
                    title = "Refresh",
                    subtitle = "Downloads the list again · last " + PluginsScreenText.whenText(openMarket.refreshedAt),
                    onClick = {
                        val id = openMarket.id
                        run("Refreshing…") {
                            Plugins.refreshMarket(appContext, id)
                            emptyList()
                        }
                    },
                    showChevron = false,
                )
                SettingsRow(
                    title = "Remove marketplace",
                    titleColor = MaterialTheme.colorScheme.error,
                    onClick = { confirmRemoveMarket = true },
                    showChevron = false,
                    showDivider = false,
                )
            }
            SettingsSection {
                SettingsCardBlock {
                    OutlinedTextField(
                        value = marketQuery,
                        onValueChange = { marketQuery = it.take(80) },
                        singleLine = true,
                        placeholder = { Text("Search this marketplace") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            SettingsSection(
                header = if (marketQuery.isBlank()) "Plugins (${all.size})" else "Matches (${found.size})",
                footer = PluginsScreenText.entriesFooter(visible.size, found.size, doc?.dropped ?: 0),
            ) {
                if (doc == null) {
                    SettingsRow(title = "This list could not be read", subtitle = "Refresh the marketplace", showDivider = false)
                } else if (visible.isEmpty()) {
                    SettingsRow(title = if (all.isEmpty()) "This marketplace lists no plugins" else "Nothing matches", showDivider = false)
                }
                visible.forEachIndexed { index, e ->
                    val installed = records.any { it.marketId == openMarket.id && it.marketEntry == e.name }
                    SettingsRow(
                        title = e.name,
                        subtitle = PluginsScreenText.entrySubtitle(e.version, e.description, installed, e.target == null),
                        onClick = { entryShown = e },
                        showDivider = index < visible.size - 1,
                        minHeight = 72.dp,
                    )
                }
            }
        }
    } else if (selected == null) {
        SettingsScaffold(title = "Plugins", onBack = onBack) {
            if (busy != null) BusyLine(busy.orEmpty())
            SettingsSection(
                footer = "A plugin is a folder of skills, slash commands, sub-agents, MCP servers and hooks made by someone else. " +
                    "Installing one only unpacks and reads its files. Skills and commands work as soon as the plugin is on; " +
                    "anything that can run a program or reach the network stays off until you allow it on the plugin's page.",
            ) {
                SettingsRow(
                    title = "Install a plugin",
                    subtitle = "From a zip file, a sandbox folder, a repository link, npm or a marketplace",
                    onClick = { showInstall = true },
                )
                SettingsRow(
                    title = "Marketplaces",
                    subtitle = if (markets.isEmpty()) "Lists of plugins you can add and browse" else PluginsScreenText.count(markets.size, "marketplace") + " added",
                    onClick = { marketPage = "" },
                    showDivider = false,
                )
            }
            SettingsSection(
                header = "Updates",
                footer = "Checking only asks each plugin's source whether it changed; it never installs anything. " +
                    "Updating always shows what will change first. If an update changes a plugin's MCP servers, hooks or " +
                    "sub-agents, that part is switched off until you review and allow it again.",
            ) {
                SettingsRow(
                    title = "Check all for updates",
                    subtitle = PluginsScreenText.checkedSummary(records.map { it.id }, updates),
                    onClick = if (busy != null || records.isEmpty()) null else {
                        { report("Checking for updates…", "Update check") { PluginUpdates.summary(Plugins.checkAll(appContext)) } }
                    },
                    showChevron = false,
                )
                SettingsRow(
                    title = "Update all",
                    subtitle = "Fetches every plugin that changed and asks once before installing",
                    onClick = if (busy != null || records.isEmpty()) null else {
                        { updateAll() }
                    },
                    showChevron = false,
                )
                SettingsSwitchRow(
                    title = "Check when this screen opens",
                    subtitle = "At most once a day. Only checks; never installs",
                    checked = prefs.autoCheck,
                    onCheckedChange = { on ->
                        run("Saving…") {
                            val p = Plugins.prefs(appContext)
                            p.saveSettings(p.settings().copy(autoCheck = on))
                            emptyList()
                        }
                    },
                    enabled = busy == null,
                )
                SettingsRow(
                    title = "npm registry",
                    subtitle = prefs.npmRegistry.ifEmpty { "Default (registry.npmjs.org)" },
                    onClick = { askRegistry = true },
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
                        subtitle = PluginsScreenText.withUpdate(listSubtitle(r), updates[r.id]),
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
                if (c.lsp.isNotEmpty()) {
                    // [batch3-lsp] Same gate as MCP: a language server starts
                    // a program in the sandbox, even though the app only ever
                    // asks it read-only questions.
                    GatedSection(
                        header = "Language servers (${c.lsp.size})",
                        what = "These start a program in the sandbox when the agent asks for a definition, " +
                            "references, hover or diagnostics. The app only asks read-only questions, " +
                            "but the program itself can read the files the sandbox can reach.",
                        lines = c.lsp.map { it.name + ":  " + it.summary() },
                        allowedFingerprint = r.lspAllowed,
                        currentFingerprint = c.lspFingerprint(),
                        pluginEnabled = r.enabled,
                        busy = busy != null,
                        onAllow = { allowKind = Plugins.KIND_LSP },
                        onStop = { run("Switching the language servers off…") { Plugins.allow(appContext, r.id, Plugins.KIND_LSP, false) } },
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
                if (PluginUpdates.hasSource(r.sourceKind)) {
                    SettingsRow(
                        title = "Check for updates",
                        subtitle = PluginsScreenText.checkSubtitle(updates[r.id]),
                        onClick = if (busy != null) null else {
                            {
                                val id = r.id
                                report("Checking for updates…", "Update check") {
                                    PluginsScreenText.checkResult(Plugins.checkUpdate(appContext, id))
                                }
                            }
                        },
                        showChevron = false,
                    )
                    SettingsRow(
                        title = "Update",
                        subtitle = "Fetches the source again and shows what would change before anything is replaced",
                        onClick = {
                            prepare("Fetching…") { Plugins.prepareUpdate(appContext, r) }
                        },
                        showChevron = false,
                    )
                } else {
                    SettingsRow(
                        title = "Update",
                        subtitle = PluginUpdates.NO_SOURCE_TEXT,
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
                    )
                    SettingsRow(
                        title = "npm package",
                        subtitle = "name, name@version or @scope/name. Downloaded and unpacked only; npm is never run",
                        onClick = {
                            showInstall = false
                            askNpm = true
                        },
                        showChevron = false,
                    )
                    SettingsRow(
                        title = "From a marketplace",
                        subtitle = "Browse the lists you added",
                        onClick = {
                            showInstall = false
                            marketPage = ""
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

    if (askNpm) {
        InputDialog(
            title = "npm package",
            hint = "@scope/name",
            help = "The package's archive is downloaded over HTTPS from the registry, checked against the registry's checksum and " +
                "unpacked. npm is never run and no install script of the package is run. Its dependencies are NOT installed, " +
                "so a package that needs them for an MCP server or hook will not work as is. " +
                "Add @version, @tag or a range such as @^1.2.0 to choose a version; the default is the latest tag.",
            confirm = "Fetch",
            onDismiss = { askNpm = false },
            onConfirm = { text ->
                askNpm = false
                prepare("Downloading…") { Plugins.prepareFromNpm(appContext, text) }
            },
        )
    }

    if (askMarket) {
        InputDialog(
            title = "Add a marketplace",
            hint = "owner/repo",
            help = "A public GitHub repository that holds .claude-plugin/marketplace.json (add @branch-or-tag for a version), " +
                "or an https link to a marketplace.json. Only the list is downloaded. A marketplace added as a link to one " +
                "file cannot offer plugins that live in folders next to that file.",
            confirm = "Add",
            onDismiss = { askMarket = false },
            onConfirm = { text ->
                askMarket = false
                addMarket(text)
            },
        )
    }

    if (askRegistry) {
        InputDialog(
            title = "npm registry",
            hint = "https://registry.npmjs.org",
            help = "An https address of a public npm registry. Leave empty for the default. Registries that need a login are not supported.",
            confirm = "Save",
            initial = prefs.npmRegistry,
            allowEmpty = true,
            onDismiss = { askRegistry = false },
            onConfirm = { text ->
                askRegistry = false
                run("Saving…") {
                    val value = if (text.isBlank()) "" else com.openminis.app.plugins.PluginNpm.registryOrDefault(text)
                    val p = Plugins.prefs(appContext)
                    p.saveSettings(p.settings().copy(npmRegistry = if (value == com.openminis.app.plugins.PluginNpm.DEFAULT_REGISTRY) "" else value))
                    emptyList()
                }
            },
        )
    }

    val entry = entryShown
    if (entry != null && openMarket != null) {
        val target = entry.target
        AlertDialog(
            onDismissRequest = { entryShown = null },
            title = { Text(entry.name) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(PluginsScreenText.entryFacts(entry.version, entry.author, entry.category), style = MaterialTheme.typography.bodySmall)
                    if (entry.description.isNotEmpty()) Text(entry.description, modifier = Modifier.padding(top = 8.dp))
                    Text("Source", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                    SelectionContainer {
                        Text(
                            target?.shown ?: entry.problem,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (target == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (entry.homepage.isNotEmpty()) {
                        Text("Homepage: " + entry.homepage, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                    }
                    Text(
                        "Fetching downloads and reads it, then shows what it holds before anything is installed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = target != null && busy == null,
                    onClick = {
                        entryShown = null
                        val marketId = openMarket.id
                        val name = entry.name
                        prepare("Downloading…") { Plugins.prepareFromMarket(appContext, marketId, name) }
                    },
                ) { Text("Fetch") }
            },
            dismissButton = { TextButton(onClick = { entryShown = null }) { Text("Close") } },
        )
    }

    if (confirmRemoveMarket && openMarket != null) {
        AlertDialog(
            onDismissRequest = { confirmRemoveMarket = false },
            title = { Text("Remove \"${openMarket.name}\"?") },
            text = {
                Text(
                    "Only the list is removed. Plugins you installed from it stay installed and keep updating from their own source.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoveMarket = false
                    val id = openMarket.id
                    marketPage = ""
                    run("Removing…") {
                        Plugins.removeMarket(appContext, id)
                        emptyList()
                    }
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRemoveMarket = false }) { Text("Cancel") } },
        )
    }

    val many = batch
    if (many != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(if (many.ready.size == 1) "Update 1 plugin?" else "Update ${many.ready.size} plugins?") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    many.ready.forEachIndexed { index, p ->
                        Text(
                            p.contents.manifest.name + ":  " + p.change,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(top = if (index == 0) 0.dp else 12.dp),
                        )
                        Text(
                            "From: " + p.sourceLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (p.surface.isNotEmpty()) {
                            Text(
                                p.surface.joinToString("\n") { "• $it" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (p.remarks.isNotEmpty()) {
                            Text(
                                p.remarks.joinToString("\n") { "• $it" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val rest = PluginsScreenText.batchSummary(0, many.upToDate, many.skipped, many.problems)
                    if (rest.isNotEmpty()) {
                        Text(
                            rest,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    Text(
                        "Open one plugin and use Update there to see everything a single update holds.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    batch = null
                    run("Updating…") {
                        val notes = ArrayList<String>()
                        for (p in many.ready) {
                            val name = p.contents.manifest.name
                            try {
                                for (n in Plugins.install(appContext, p).second) notes.add("$name: $n")
                            } catch (e: Exception) {
                                Plugins.discard(p)
                                notes.add(name + " was not updated: " + (e.message ?: e.javaClass.simpleName))
                            }
                        }
                        notes
                    }
                }) { Text("Update all") }
            },
            dismissButton = {
                TextButton(onClick = {
                    batch = null
                    scope.launch(Dispatchers.IO) { for (p in many.ready) Plugins.discard(p) }
                }) { Text("Cancel") }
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
                    if (shown.surface.isNotEmpty()) {
                        Text(
                            "What this update does to the parts that can run something",
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        Text(
                            shown.surface.joinToString("\n") { "• $it" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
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
                    if (shown.remarks.isNotEmpty()) {
                        Text(
                            shown.remarks.joinToString("\n") { "• $it" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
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
            Plugins.KIND_LSP -> {
                title = "Allow these language servers?"
                warning = "Each one below starts a program inside the sandbox when the agent asks for a definition, " +
                    "references, hover or diagnostics. The app only asks read-only questions and refuses edits, " +
                    "but the program itself can read and change the files the sandbox can reach and use the network. " +
                    "Values of environment variables are not shown; only their names."
                lines = c.lsp.map { it.name + ":\n  " + it.summary() }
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
    initial: String = "",
    allowEmpty: Boolean = false,
) {
    var text by remember { mutableStateOf(initial) }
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
            TextButton(enabled = allowEmpty || text.isNotBlank(), onClick = { onConfirm(text.trim()) }) { Text(confirm) }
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
        PluginSources.KIND_NPM -> "npm"
        PluginSources.KIND_ARCHIVE -> "Zip link"
        else -> "Link"
    }
    return PluginsScreenText.sourceText(
        kind, r.sourceLabel, r.sourceSubdir, r.sourceWanted, r.sourceRegistry, r.sourceRevision, r.marketId, r.marketEntry,
    )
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
    for (l in c.lsp) parts.add("Language server " + l.name + ": " + l.summary())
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

    // ---- [T-coding-m15-plugins]

    /** How many marketplace entries one page shows; the rest is reached by searching. */
    const val MAX_ENTRIES_SHOWN = 60

    fun count(n: Int, noun: String): String = if (n == 1) "1 $noun" else "$n ${noun}s"

    /** The installed-list line, with the last update check's finding when it is worth a glance. */
    fun withUpdate(subtitle: String, state: PluginUpdates.State?): String {
        if (state == null || state.status != PluginUpdates.AVAILABLE) return subtitle
        return subtitle + "\n" + PluginUpdates.line(state)
    }

    fun checkSubtitle(state: PluginUpdates.State?): String {
        val line = PluginUpdates.line(state)
        if (state == null || line.isEmpty()) return "Asks the source whether it changed. Installs nothing"
        return line + " · checked " + whenText(state.checkedAt)
    }

    /** What the dialog says after one plugin was checked. */
    fun checkResult(state: PluginUpdates.State): String {
        val line = PluginUpdates.line(state)
        val more = if (state.status == PluginUpdates.FAILED || state.detail.isEmpty()) "" else "\n\n" + state.detail
        val next = if (state.status == PluginUpdates.AVAILABLE) "\n\nNothing was installed. Use Update to see the change and install it." else ""
        return line + more + next
    }

    /** The "Check all" row: what the stored results of the installed plugins add up to. */
    fun checkedSummary(ids: List<String>, states: Map<String, PluginUpdates.State>): String {
        val known = ids.mapNotNull { states[it] }
        if (known.isEmpty()) return "Asks every source whether it changed. Installs nothing"
        return PluginUpdates.summary(known) + " · checked " + whenText(known.maxOf { it.checkedAt })
    }

    /** What "Update all" found besides the plugins it is about to show. */
    fun batchSummary(ready: Int, upToDate: Int, skipped: Int, problems: List<String>): String {
        val parts = ArrayList<String>()
        if (ready > 0) parts.add(count(ready, "update") + " ready")
        if (upToDate > 0) parts.add("$upToDate up to date")
        if (skipped > 0) parts.add("$skipped without an update source")
        val head = parts.joinToString(" · ")
        if (problems.isEmpty()) return head
        return (if (head.isEmpty()) "" else head + "\n\n") + "Could not be fetched:\n" + problems.joinToString("\n") { "• $it" }
    }

    fun entrySubtitle(version: String, description: String, installed: Boolean, unavailable: Boolean): String {
        val parts = ArrayList<String>()
        if (version.isNotEmpty()) parts.add("v$version")
        if (installed) parts.add("Installed")
        if (unavailable) parts.add("Cannot be installed here")
        val head = parts.joinToString(" · ")
        return if (description.isEmpty()) head.ifEmpty { "No description" } else if (head.isEmpty()) description else "$head · $description"
    }

    fun entryFacts(version: String, author: String, category: String): String {
        val parts = ArrayList<String>()
        parts.add(if (version.isEmpty()) "No version given" else "Version $version")
        if (author.isNotEmpty()) parts.add("by $author")
        if (category.isNotEmpty()) parts.add(category)
        return parts.joinToString(" · ")
    }

    fun entriesFooter(visible: Int, found: Int, dropped: Int): String? {
        val parts = ArrayList<String>()
        if (found > visible) parts.add("Showing the first $visible of $found. Search to narrow the list.")
        if (dropped == 1) parts.add("1 entry in this list could not be read and is left out.")
        if (dropped > 1) parts.add("$dropped entries in this list could not be read and are left out.")
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    fun sourceText(
        kind: String, label: String, subdir: String, wanted: String, registry: String, revision: String, marketId: String, marketEntry: String,
    ): String {
        val out = StringBuilder(kind).append(": ").append(label)
        if (wanted.isNotEmpty()) out.append("@").append(wanted)
        if (subdir.isNotEmpty()) out.append("  (folder ").append(subdir).append(")")
        if (registry.isNotEmpty()) out.append("\nRegistry: ").append(registry)
        if (revision.isNotEmpty()) out.append("\nRevision: ").append(if (revision.length == 40) revision.take(12) else revision)
        if (marketId.isNotEmpty()) out.append("\nMarketplace: ").append(marketId).append(" › ").append(marketEntry)
        return out.toString()
    }

    /** A short local date and time, or "never". */
    fun whenText(millis: Long): String {
        if (millis <= 0L) return "never"
        return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(millis))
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
