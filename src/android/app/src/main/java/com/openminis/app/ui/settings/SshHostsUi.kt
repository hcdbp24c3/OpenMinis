package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openminis.app.agent.ssh.SshConfigImport
import com.openminis.app.agent.ssh.SshHostProfile
import com.openminis.app.agent.ssh.SshHostResolver
import com.openminis.app.agent.ssh.SshHostStore
import com.openminis.app.agent.ssh.SshJobs
import com.openminis.app.agent.ssh.SshKnownHosts
import com.openminis.app.agent.ssh.SshProfileRules
import com.openminis.app.agent.ssh.SshRunner
import com.openminis.app.agent.ssh.SshTestAll
import com.openminis.app.data.gitvault.GitVaultSshKeys
import com.openminis.app.tools.AgentToolSwitch
import com.openminis.app.ui.components.DialogTextField
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings › SSH, a top-level page beside Git vault / Secure vault (moved
 * out of Agent Tools 01/01/2027). The same content opens as a dialog from
 * the chat environment chip, so hosts are managed in exactly one place.
 * Strings are literals, like the fork sections beside it.
 */
@Composable
fun SshHostsScreen(onBack: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        SshHostsContent(onDone = onBack, screen = true)
    }
}

/** What the Test button last said about one profile. */
private class TestLine(val text: String, val ok: Boolean)

@Composable
internal fun SshHostsDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            SshHostsContent(onDone = onDismiss, screen = false)
        }
    }
}

@Composable
private fun SshHostsContent(onDone: () -> Unit, screen: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by SshHostStore.version.collectAsState()
    val pinsVersion by SshKnownHosts.version.collectAsState()
    val profiles = remember(version) { SshHostStore.profiles(context) }
    var reuse by remember(version) { mutableStateOf(SshHostStore.reuseConnections(context)) }

    // null = the list; otherwise the profile being added or edited.
    var editing by remember { mutableStateOf<SshHostProfile?>(null) }
    var testingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    // (done, total) while Test all runs; null otherwise.
    var testAllProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var results by remember { mutableStateOf<Map<String, TestLine>>(emptyMap()) }
    var trust by remember { mutableStateOf<Triple<SshHostProfile, SshHostProfile, SshKnownHosts.HostKey>?>(null) }
    var confirmDelete by remember { mutableStateOf<SshHostProfile?>(null) }
    var confirmForget by remember { mutableStateOf<SshHostProfile?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var showExport by remember { mutableStateOf(false) }
    var sshTools by remember { mutableStateOf(AgentToolSwitch.SSH.isEnabled(context)) }

    fun runTest(profile: SshHostProfile) {
        if (testingIds.isNotEmpty()) return
        testingIds = setOf(profile.id)
        results = results - profile.id
        scope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) { SshRunner.test(context, profile) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                SshRunner.TestOutcome.Failed("The test could not be run.")
            }
            testingIds = emptySet()
            when (outcome) {
                is SshRunner.TestOutcome.Ok ->
                    results = results + (profile.id to TestLine("Connected in ${outcome.millis} ms · ${outcome.system.ifEmpty { "unknown system" }}", true))
                is SshRunner.TestOutcome.NeedsTrust -> trust = Triple(profile, outcome.hop, outcome.key)
                is SshRunner.TestOutcome.Failed -> results = results + (profile.id to TestLine(outcome.message, false))
            }
        }
    }

    // Test every host, a few at a time with a total budget (S-T12). An
    // untrusted host is reported, never silently trusted: trusting stays
    // the one-host Test + fingerprint dialog.
    fun runTestAll() {
        if (testingIds.isNotEmpty()) return
        val queue = profiles
        if (queue.isEmpty()) return
        results = results - queue.map { it.id }.toSet()
        testAllProgress = 0 to queue.size
        scope.launch {
            var done = 0
            try {
                SshTestAll.run(
                    items = queue,
                    onDone = { profile, outcome ->
                        testingIds = testingIds - profile.id
                        done++
                        testAllProgress = done to queue.size
                        results = results + (profile.id to when (outcome) {
                            null -> TestLine(
                                "Not tested: Test all reached its " +
                                    "${SshTestAll.DEADLINE_MS / 60_000}-minute budget before this host started. " +
                                    "Test it on its own.",
                                false,
                            )
                            is SshRunner.TestOutcome.Ok ->
                                TestLine("Connected in ${outcome.millis} ms · ${outcome.system.ifEmpty { "unknown system" }}", true)
                            is SshRunner.TestOutcome.NeedsTrust ->
                                TestLine(
                                    "Host key of \"${outcome.hop.name}\" not trusted yet. Use Test connection on this host " +
                                        "to see and trust each hop's fingerprint in order.",
                                    false,
                                )
                            is SshRunner.TestOutcome.Failed -> TestLine(outcome.message, false)
                        })
                    },
                ) { profile ->
                    testingIds = testingIds + profile.id
                    try {
                        withContext(Dispatchers.IO) { SshRunner.test(context, profile) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        SshRunner.TestOutcome.Failed("The test could not be run.")
                    }
                }
            } finally {
                testingIds = emptySet()
                testAllProgress = null
            }
        }
    }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (screen) {
                        IconButton(onClick = onDone) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                    Text(
                        text = if (editing == null) "SSH" else "SSH host",
                        modifier = Modifier.weight(1f),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    if (editing == null) {
                        TextButton(
                            onClick = {
                                editing = SshHostProfile(id = UUID.randomUUID().toString(), name = "", host = "", user = "")
                            },
                            enabled = testingIds.isEmpty() && deleting == null,
                        ) { Text("Add host") }
                        if (!screen) TextButton(onClick = onDone) { Text("Done") }
                    }
                }
                val current = editing
                if (current != null) {
                    SshHostEditor(
                        initial = current,
                        isNew = profiles.none { it.id == current.id },
                        onCancel = { editing = null },
                        onSaved = { editing = null },
                    )
                } else {
                    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                        if (profiles.isEmpty()) {
                            SettingsSection(
                                footer = "Add a host to run a conversation on it. The app connects with the OpenSSH client " +
                                    "inside the sandbox. Log in with a key from Settings › Git vault, a private key pasted " +
                                    "directly for the host, or a password.",
                            ) {
                                SettingsRow(title = "No hosts yet", showDivider = false)
                            }
                        }
                        profiles.forEach { profile ->
                            val pinned = remember(pinsVersion, profile.host, profile.port) {
                                SshKnownHosts.pinned(context, profile.host, profile.port)
                            }
                            val lastTest = remember(version, profile.id) { SshHostStore.lastTest(context, profile.id) }
                            val jumpChain = (SshHostResolver.jumpChain(profiles, profile)
                                as? SshHostResolver.Chain.Ok)?.hops?.dropLast(1)
                            val jumpName = jumpChain?.joinToString(" then ") { "\"${it.name}\"" }
                                ?: if (profile.jumpHostId.isEmpty()) null else "a missing or broken jump chain"
                            val line = results[profile.id]
                            val testing = profile.id in testingIds
                            val locked = testingIds.isNotEmpty() || deleting != null
                            SettingsSection(topGap = 16.dp) {
                                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = profile.name,
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        when {
                                            testing -> StatusChip("Testing…", MaterialTheme.colorScheme.primary)
                                            line != null && line.ok -> StatusChip("Connected", MaterialTheme.colorScheme.primary)
                                            line != null -> StatusChip("Failed", MaterialTheme.colorScheme.error)
                                            pinned.isEmpty() -> StatusChip("Not trusted", MaterialTheme.colorScheme.error)
                                            lastTest?.ok == true -> StatusChip("Trusted", MaterialTheme.colorScheme.primary)
                                            lastTest != null -> StatusChip("Last test failed", MaterialTheme.colorScheme.error)
                                            else -> StatusChip("Trusted", MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = SshProfileRules.address(profile) + " · " + (when (profile.auth) {
                                            SshHostProfile.AUTH_KEY -> "SSH key"
                                            SshHostProfile.AUTH_PASTED_KEY -> "Pasted private key"
                                            else -> "Password"
                                        }) +
                                            (if (profile.defaultDir.isEmpty()) "" else " · " + profile.defaultDir) +
                                            (if (jumpName == null) "" else " · via $jumpName") +
                                            (if (profile.jumpNote.isEmpty()) "" else " · " + profile.jumpNote),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = when {
                                            testing -> "Testing the connection…"
                                            line != null -> line.text
                                            pinned.isEmpty() ->
                                                "Host key not trusted yet. Test the connection to see and trust its fingerprint."
                                            else -> pinned.joinToString(", ") {
                                                SshKnownHosts.typeLabel(it.type) + " " + SshKnownHosts.fingerprint(it)
                                            } + (lastTest?.let {
                                                "\nLast test: " + if (it.ok) {
                                                    "connected in ${it.millis} ms" +
                                                        if (it.system.isEmpty()) "" else " · ${it.system}"
                                                } else {
                                                    "failed"
                                                }
                                            } ?: "")
                                        },
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = when {
                                            line != null && !line.ok -> MaterialTheme.colorScheme.error
                                            pinned.isEmpty() && line == null -> MaterialTheme.colorScheme.error
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (pinned.isNotEmpty()) {
                                            TextButton(
                                                onClick = { confirmForget = profile },
                                                enabled = !locked,
                                            ) { Text("Forget key") }
                                        }
                                        TextButton(
                                            onClick = { confirmDelete = profile },
                                            enabled = !locked,
                                        ) {
                                            Text(
                                                if (deleting == profile.id) "Deleting…" else "Delete",
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                        TextButton(
                                            onClick = { editing = profile },
                                            enabled = !locked,
                                        ) { Text("Edit") }
                                        TextButton(
                                            onClick = { runTest(profile) },
                                            enabled = testingIds.isEmpty(),
                                        ) { Text(if (testing) "Testing…" else "Test") }
                                    }
                                }
                            }
                        }
                        SettingsSection(
                            footer = "Import pastes an OpenSSH client config (Host entries; only HostName, Port, User, " +
                                "IdentityFile name and ProxyJump are read, never a secret) or an exported hosts JSON. " +
                                "Export contains no password and no key material.",
                        ) {
                            if (profiles.isNotEmpty()) {
                                SettingsRow(
                                    title = testAllProgress?.let { "Testing… ${it.first}/${it.second}" }
                                        ?: if (testingIds.isEmpty()) "Test all hosts" else "Testing…",
                                    subtitle = if (testAllProgress != null) {
                                        "Up to ${SshTestAll.CONCURRENCY} hosts at a time; no new test starts after " +
                                            "${SshTestAll.DEADLINE_MS / 60_000} minutes."
                                    } else {
                                        null
                                    },
                                    onClick = if (testingIds.isEmpty()) ({ runTestAll() }) else null,
                                    showChevron = false,
                                    titleColor = MaterialTheme.colorScheme.primary,
                                )
                            }
                            SettingsRow(
                                title = "Import hosts…",
                                onClick = if (testingIds.isEmpty() && deleting == null) {
                                    ({ showImport = true })
                                } else {
                                    null
                                },
                                showChevron = false,
                            )
                            SettingsRow(
                                title = "Export hosts JSON…",
                                onClick = if (profiles.isEmpty() || testingIds.isNotEmpty() || deleting != null) null else ({ showExport = true }),
                                showChevron = false,
                                showDivider = false,
                            )
                        }
                        SettingsSection(
                            footer = "Lets the agent list these hosts, run short commands on them (ssh_exec) and " +
                                "offload long jobs that keep running on the host (ssh_job_start). Hosts whose key is " +
                                "not trusted yet are refused until you Test them here.",
                        ) {
                            SettingsSwitchRow(
                                title = "SSH tools for the agent",
                                checked = sshTools,
                                onCheckedChange = {
                                    sshTools = it
                                    AgentToolSwitch.SSH.setEnabled(context, it)
                                    // Off means off: no key material or pooled
                                    // connection stays reachable (S-T10).
                                    if (!it) SshRunner.purgeAllPrivate(context)
                                },
                                showDivider = false,
                            )
                        }
                        SettingsSection(
                            footer = stringResource(R.string.ssh_reuse_footer),
                        ) {
                            SettingsSwitchRow(
                                title = "Reuse connections (experimental)",
                                checked = reuse,
                                onCheckedChange = {
                                    reuse = it
                                    SshHostStore.setReuseConnections(context, it)
                                },
                                showDivider = false,
                            )
                        }
                    }
                }
            }

    trust?.let { (original, profile, key) ->
        AlertDialog(
            onDismissRequest = { trust = null },
            title = { Text("Trust this host key?") },
            text = {
                Column {
                    Text(
                        "First connection to \"${profile.name}\" (${SshProfileRules.address(profile)})" +
                            (if (original.id == profile.id) "" else
                                ", a jump hop on the way to \"${original.name}\"") +
                            ". The server presented this key:",
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        SshKnownHosts.typeLabel(key.type) + "\n" + SshKnownHosts.fingerprint(key),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Compare it with the server's own (on the server: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub). " +
                            "Trust it only if it matches. The key is then pinned: a different key is refused until you choose Forget host key.",
                        fontSize = 13.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    // Re-check the snapshot: the host may have been edited
                    // or deleted while this dialog was open.
                    val fresh = SshHostStore.profile(context, profile.id)
                    trust = null
                    if (fresh == null || fresh.host != profile.host || fresh.port != profile.port ||
                        fresh.user != profile.user
                    ) {
                        notice = "\"${profile.name}\" changed while the fingerprint dialog was open, " +
                            "so nothing was trusted. Test it again to see the current fingerprint."
                    } else {
                        SshKnownHosts.pin(context, fresh.host, fresh.port, key)
                        SshRunner.invalidateControlMasters(context, listOf(fresh, original))
                        SshRunner.purgeLegacySandboxFiles(context)
                        // Re-test the original host: the walk continues to
                        // the next untrusted hop, or connects through.
                        runTest(SshHostStore.profile(context, original.id) ?: fresh)
                    }
                }) { Text("Trust") }
            },
            dismissButton = { TextButton(onClick = { trust = null }) { Text("Cancel") } },
        )
    }

    confirmForget?.let { profile ->
        AlertDialog(
            onDismissRequest = { confirmForget = null },
            title = { Text("Forget host key?") },
            text = {
                val affected = profiles.filter {
                    it.host.equals(profile.host, ignoreCase = true) && it.port == profile.port
                }
                Column {
                    Text(
                        "Do this only if you know why the key of \"${profile.name}\" changed (for example the server was reinstalled). " +
                            "The next connection shows the new fingerprint and asks again.",
                    )
                    if (affected.size > 1) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(
                                R.string.ssh_forget_affected,
                                affected.joinToString(", ") { "\"" + it.name + "\"" },
                            ),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val affectedNames = SshHostStore.forgetHostKey(context, profile)
                    results = results.filterKeys { id ->
                        profiles.none { it.id == id && it.name in affectedNames }
                    }
                    confirmForget = null
                }) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { confirmForget = null }) { Text("Cancel") } },
        )
    }

    confirmDelete?.let { profile ->
        val dependents = SshHostResolver.dependents(profiles, profile.id).map { it.name }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete \"${profile.name}\"?") },
            text = {
                Text(
                    if (dependents.isNotEmpty()) {
                        "This host is the jump host of " + dependents.joinToString(", ") { "\"$it\"" } +
                            ". Change their jump host first, then delete it."
                    } else {
                        "Conversations that use this host go back to the local sandbox. Its saved password, " +
                            "trusted host key, approval grants, detached-job records and undo history are removed, " +
                            "and pooled connections are closed; a Git vault key is kept, a pasted private key is deleted with the host. Job directories on the " +
                            "host are removed best-effort first and the result is reported; a job still running " +
                            "there keeps running and its directory stays."
                    },
                )
            },
            confirmButton = {
                if (dependents.isEmpty()) {
                    TextButton(
                        onClick = {
                            confirmDelete = null
                            deleting = profile.id
                            scope.launch {
                                // Best-effort remote job-directory cleanup
                                // BEFORE the profile (and its credential)
                                // goes; whatever remains is reported.
                                val jobs = SshJobs.forHost(context, profile.id)
                                var dirsRemoved = 0
                                val dirsLeft = ArrayList<String>()
                                val chain = SshRunner.chainOrSelf(context, profile)
                                val reachable = SshRunner.chainRefusal(context, profile) == null &&
                                    chain.all { SshKnownHosts.isPinned(context, it.host, it.port) }
                                for ((index, job) in jobs.withIndex()) {
                                    var removed = false
                                    if (reachable && index < 10) {
                                        val r = try {
                                            withContext(Dispatchers.IO) {
                                                SshRunner.runScript(
                                                    context, null, profile,
                                                    SshJobs.removeScript(job.id), SshRunner.scaledTimeout(context, profile, 15_000L),
                                                )
                                            }
                                        } catch (_: Exception) {
                                            null
                                        }
                                        removed = r != null && r.exitCode == 0 &&
                                            SshJobs.parseKillState(r.output) == "removed"
                                    }
                                    if (removed) dirsRemoved++ else dirsLeft.add(job.id)
                                }
                                val result = SshHostStore.delete(context, profile.id)
                                deleting = null
                                results = results - profile.id
                                notice = when (result) {
                                    is SshHostStore.DeleteResult.Deleted ->
                                        "Deleted \"${profile.name}\". Removed ${result.jobRecordsRemoved} job " +
                                            "record(s), $dirsRemoved job director" +
                                            (if (dirsRemoved == 1) "y" else "ies") + " on the host, and " +
                                            "${result.grantKeysRemoved} approval-grant key(s); pooled " +
                                            "connections were closed." +
                                            if (dirsLeft.isEmpty()) {
                                                ""
                                            } else {
                                                " ${dirsLeft.size} job director" +
                                                    (if (dirsLeft.size == 1) "y" else "ies") +
                                                    " could not be removed on the host (" +
                                                    dirsLeft.joinToString(", ") +
                                                    ") and remain there under ~/.minis-ssh/jobs/."
                                            }
                                    is SshHostStore.DeleteResult.Blocked ->
                                        "\"${profile.name}\" was not deleted: it is the jump host of " +
                                            result.dependents.joinToString(", ") { "\"" + it + "\"" } + "."
                                    SshHostStore.DeleteResult.NotFound ->
                                        "\"${profile.name}\" was already gone."
                                }
                            }
                        },
                        enabled = deleting == null,
                    ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }

    notice?.let { message ->
        AlertDialog(
            onDismissRequest = { notice = null },
            title = { Text(stringResource(R.string.ssh_notice_title)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { notice = null }) { Text("OK") }
            },
        )
    }

    if (showExport) {
        val json = remember(profiles) { SshConfigImport.exportJson(profiles) }
        val orphanJumps = remember(profiles) { SshConfigImport.orphanJumpNames(profiles) }
        var copied by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showExport = false },
            title = { Text("Export hosts JSON") },
            text = {
                Column {
                    Text(
                        "Host definitions only: no password, no key material. It does contain addresses, " +
                            "users and directories, so treat the copied text as sensitive. Importing this on " +
                            "another phone asks you to finish each login there.",
                        fontSize = 13.sp,
                    )
                    if (orphanJumps.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(
                                R.string.ssh_export_orphan_warning,
                                orphanJumps.joinToString(", ") { "\"" + it + "\"" },
                            ),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    DialogTextField(
                        value = json,
                        onValueChange = {},
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false,
                        readOnly = true,
                        maxLines = 12,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copySensitive(context, json)
                    copied = true
                }) { Text(stringResource(if (copied) R.string.common_copied else R.string.common_copy)) }
            },
            dismissButton = { TextButton(onClick = { showExport = false }) { Text("Done") } },
        )
    }

    if (showImport) {
        var text by remember { mutableStateOf("") }
        var plan by remember { mutableStateOf<SshConfigImport.Plan?>(null) }
        var applied by remember { mutableStateOf<String?>(null) }
        var importBusy by remember { mutableStateOf(false) }
        // The field is capped on entry (capImportText), so this is
        // the at-the-cap notice rather than an over-limit refusal.
        val sizeError = if (text.length >= SshConfigImport.MAX_IMPORT_CHARS) {
            "The paste was truncated at the ${SshConfigImport.MAX_IMPORT_CHARS / 1024} KB import limit. " +
                "Paste only the Host entries you need."
        } else {
            SshConfigImport.importSizeError(text)
        }
        AlertDialog(
            onDismissRequest = { if (!importBusy) showImport = false },
            title = { Text("Import hosts") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Paste an OpenSSH client config (~/.ssh/config) or an exported hosts JSON. " +
                            "Hosts merge by name; an existing host keeps its saved login. Nothing secret is imported.",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    DialogTextField(
                        value = text,
                        onValueChange = { text = SshConfigImport.capImportText(it); plan = null; applied = null },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = "Host my-server\n  HostName example.com\n  User deploy",
                        singleLine = false,
                        maxLines = 10,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    sizeError?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.error)
                    }
                    plan?.let { p ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Will create ${p.created} host(s) and update ${p.updated}.",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (p.changes.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                stringResource(R.string.ssh_import_changes_header),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val (shownChanges, moreChanges) = SshConfigImport.previewLines(p.changes)
                            shownChanges.forEach { change ->
                                Text("• $change", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                            }
                            if (moreChanges > 0) {
                                Text(
                                    stringResource(R.string.ssh_import_and_more, moreChanges),
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                        val (shownWarnings, moreWarnings) = SshConfigImport.previewLines(p.warnings)
                        shownWarnings.forEach { warning ->
                            Text("• $warning", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                        }
                        if (moreWarnings > 0) {
                            Text(
                                stringResource(R.string.ssh_import_and_more, moreWarnings),
                                fontSize = 13.sp,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        // A new endpoint that another profile already
                        // pinned stays trusted: say so before Import.
                        val existingById = profiles.associateBy { it.id }
                        p.saves.forEach { save ->
                            val prior = existingById[save.id]
                            if (prior != null &&
                                (prior.host != save.host || prior.port != save.port) &&
                                SshKnownHosts.isPinned(context, save.host, save.port)
                            ) {
                                Text(
                                    "• \"${save.name}\": the new endpoint is already trusted " +
                                        "(pinned by another profile), so no fingerprint prompt will " +
                                        "appear for it. Verify that endpoint is really this host.",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                    applied?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            },
            confirmButton = {
                val current = plan
                if (current == null) {
                    TextButton(
                        onClick = {
                            // Parse and plan off the UI thread (S-N5): a
                            // large paste must not freeze the dialog.
                            importBusy = true
                            val pasted = text
                            scope.launch {
                                plan = withContext(Dispatchers.IO) {
                                    val parsed = SshConfigImport.parseAnyDetailed(pasted)
                                    SshConfigImport.planImport(
                                        existing = SshHostStore.profiles(context),
                                        entries = parsed.entries,
                                        vaultKeyIds = SshHostStore.vaultKeys(context).map { it.id }.toSet(),
                                        newId = { UUID.randomUUID().toString() },
                                        parseWarnings = parsed.warnings,
                                    )
                                }
                                importBusy = false
                            }
                        },
                        enabled = text.isNotBlank() && !importBusy,
                    ) { Text(if (importBusy) "Checking…" else "Preview") }
                } else {
                    TextButton(
                        onClick = {
                            importBusy = true
                            scope.launch {
                                val (saved, failed) = withContext(Dispatchers.IO) {
                                    var savedCount = 0
                                    val failures = ArrayList<String>()
                                    for (profile in current.saves) {
                                        // Name and reason per failure (S-N6),
                                        // never a bare count.
                                        val error = SshHostStore.saveError(context, profile)
                                        when {
                                            error != null ->
                                                failures.add("\"${profile.name}\": $error")
                                            SshHostStore.save(context, profile) -> savedCount++
                                            else ->
                                                failures.add("\"${profile.name}\": could not be saved")
                                        }
                                    }
                                    savedCount to failures
                                }
                                applied = "Imported $saved host(s). Test each one to trust its host key before use." +
                                    if (failed.isEmpty()) {
                                        ""
                                    } else {
                                        val (shown, more) = SshConfigImport.previewLines(failed, cap = 10)
                                        " Could not save: " + shown.joinToString("; ") +
                                            if (more > 0) "; and $more more." else "."
                                    }
                                plan = null
                                text = ""
                                importBusy = false
                            }
                        },
                        enabled = current.saves.isNotEmpty() && !importBusy,
                    ) { Text(if (importBusy) "Importing…" else "Import") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showImport = false }, enabled = !importBusy) { Text("Cancel") }
            },
        )
    }
}

/** Small status pill on a host card: Trusted / Not trusted / test outcome. */
@Composable
private fun StatusChip(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun EditorGroupLabel(text: String) {
    Text(
        text = text.uppercase(),
        modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 24.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
    )
}

@Composable
private fun FieldLabel(text: String, inset: Boolean = true) {
    Text(
        text = text,
        modifier = Modifier.padding(
            start = if (inset) 16.dp else 0.dp, end = if (inset) 16.dp else 0.dp,
            top = 14.dp, bottom = 4.dp,
        ),
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SshHostEditor(
    initial: SshHostProfile,
    isNew: Boolean,
    onCancel: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var host by remember(initial.id) { mutableStateOf(initial.host) }
    var port by remember(initial.id) { mutableStateOf(initial.port.toString()) }
    var user by remember(initial.id) { mutableStateOf(initial.user) }
    var auth by remember(initial.id) { mutableStateOf(initial.auth) }
    var keyId by remember(initial.id) { mutableStateOf(initial.vaultKeyId) }
    var dir by remember(initial.id) { mutableStateOf(initial.defaultDir) }
    var jumpHostId by remember(initial.id) { mutableStateOf(initial.jumpHostId) }
    val others = remember(initial.id) { SshHostStore.profiles(context).filter { it.id != initial.id } }
    // The saved password is never loaded into the field: empty = keep what is stored.
    var password by remember(initial.id) { mutableStateOf("") }
    val hadPassword = remember(initial.id) { !isNew && SshHostStore.hasPassword(context, initial.id) }
    // A pasted private key is never loaded back into the field either:
    // empty = keep the stored key, Remove = delete it on save.
    var pastedKey by remember(initial.id) { mutableStateOf("") }
    var keyPassphrase by remember(initial.id) { mutableStateOf("") }
    var removePastedKey by remember(initial.id) { mutableStateOf(false) }
    val hadPastedKey = remember(initial.id) { !isNew && SshHostStore.hasPastedKey(context, initial.id) }
    val keys = remember { SshHostStore.vaultKeys(context) }
    var error by remember { mutableStateOf<String?>(null) }
    val field = Modifier.fillMaxWidth().padding(horizontal = 16.dp)

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        EditorGroupLabel("Connection")
        FieldLabel("Name (what you and the agent see)")
        DialogTextField(value = name, onValueChange = { name = it; error = null }, modifier = field, placeholder = "My server")
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                FieldLabel("Host", inset = false)
                DialogTextField(
                    value = host, onValueChange = { host = it; error = null },
                    modifier = Modifier.fillMaxWidth(), placeholder = "example.com",
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.width(96.dp)) {
                FieldLabel("Port", inset = false)
                DialogTextField(
                    value = port, onValueChange = { v -> port = v.filter { it.isDigit() }.take(5); error = null },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "22", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        }
        FieldLabel("User")
        DialogTextField(
            value = user, onValueChange = { user = it; error = null }, modifier = field, placeholder = "user",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        )
        FieldLabel("Default directory on the host (optional)")
        DialogTextField(
            value = dir, onValueChange = { dir = it; error = null }, modifier = field, placeholder = "/home/user/project",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )

        if (others.isNotEmpty()) {
            SettingsSection(
                header = "Jump host (ProxyJump)",
                footer = stringResource(R.string.ssh_jump_footer),
            ) {
                SettingsRow(
                    title = "None (direct)",
                    onClick = { jumpHostId = ""; error = null },
                    showChevron = false,
                    trailing = { if (jumpHostId.isEmpty()) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp) },
                )
                others.forEachIndexed { index, other ->
                    SettingsRow(
                        title = other.name,
                        subtitle = SshProfileRules.address(other),
                        onClick = { jumpHostId = other.id; error = null },
                        showChevron = false,
                        showDivider = index < others.size - 1,
                        trailing = { if (jumpHostId == other.id) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp) },
                    )
                }
            }
        }

        EditorGroupLabel("Authentication")
        SettingsSection(header = "Log in with", topGap = 8.dp) {
            SettingsRow(
                title = "SSH key from the Git vault",
                onClick = { auth = SshHostProfile.AUTH_KEY; error = null },
                showChevron = false,
                trailing = { if (auth == SshHostProfile.AUTH_KEY) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp) },
            )
            SettingsRow(
                title = "Paste a private key",
                subtitle = "Stored encrypted for this host only",
                onClick = { auth = SshHostProfile.AUTH_PASTED_KEY; error = null },
                showChevron = false,
                trailing = { if (auth == SshHostProfile.AUTH_PASTED_KEY) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp) },
            )
            SettingsRow(
                title = "Password",
                onClick = { auth = SshHostProfile.AUTH_PASSWORD; error = null },
                showChevron = false,
                showDivider = false,
                trailing = { if (auth == SshHostProfile.AUTH_PASSWORD) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp) },
            )
        }
        if (auth == SshHostProfile.AUTH_KEY) {
            SettingsSection(
                header = "Key",
                footer = if (keys.isEmpty()) {
                    "No SSH key in the Git vault yet. Add or generate one in Settings › Git vault, put its public key in " +
                        "the server's ~/.ssh/authorized_keys, then come back."
                } else {
                    "The private key stays in the vault. For a connection it is copied to a private folder only that SSH process can see, and deleted when the connection ends."
                },
            ) {
                if (keys.isEmpty()) SettingsRow(title = "No keys", showDivider = false)
                keys.forEachIndexed { index, entry ->
                    SettingsRow(
                        title = entry.note.ifBlank { entry.host.ifBlank { "SSH key" } },
                        subtitle = if (entry.note.isBlank()) null else entry.host,
                        onClick = { keyId = entry.id; error = null },
                        showChevron = false,
                        showDivider = index < keys.size - 1,
                        trailing = { if (keyId == entry.id) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp) },
                    )
                }
            }
        } else if (auth == SshHostProfile.AUTH_PASTED_KEY) {
            val keyInfo = remember(pastedKey) {
                if (pastedKey.isBlank()) null else GitVaultSshKeys.inspect(pastedKey)
            }
            FieldLabel(
                when {
                    removePastedKey -> "Private key (will be removed on save)"
                    hadPastedKey -> "Private key (leave empty to keep the saved one)"
                    else -> "Private key"
                },
            )
            DialogTextField(
                value = pastedKey,
                onValueChange = { pastedKey = it; removePastedKey = false; error = null },
                modifier = field,
                placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----\n…",
                singleLine = false,
                maxLines = 8,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )
            keyInfo?.let { info ->
                Text(
                    if (info.ok) info.summary() else info.problem,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
                    fontSize = 12.sp,
                    color = if (info.ok) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error,
                )
            }
            FieldLabel("Key passphrase (only if the key has one)")
            DialogTextField(
                value = keyPassphrase, onValueChange = { keyPassphrase = it; error = null }, modifier = field,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Text(
                "OpenSSH and PEM (RSA/EC/Ed25519) private keys are accepted. The key is stored encrypted " +
                    "on this phone, never shown again, never exported, and copied to a private folder only " +
                    "that SSH process can see for each connection, then deleted.",
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (hadPastedKey && !removePastedKey) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { removePastedKey = true; pastedKey = ""; keyPassphrase = "" }) {
                        Text("Remove saved key", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        } else {
            FieldLabel(if (hadPassword) "Password (leave empty to keep the saved one)" else "Password")
            DialogTextField(
                value = password, onValueChange = { password = it; error = null }, modifier = field,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Text(
                "Stored encrypted on this phone. A key is safer: a password is handed to the SSH client through a " +
                    "one-time owner-only file inside the sandbox for each connection.",
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (!isNew && (SshProfileRules.normalizeHost(host) != initial.host ||
                (port.toIntOrNull() ?: 22) != initial.port || user.trim() != initial.user)
        ) {
            Text(
                stringResource(R.string.ssh_editor_endpoint_changed),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                color = MaterialTheme.colorScheme.error,
                fontSize = 13.sp,
            )
        }
        if (!isNew && (SshProfileRules.normalizeHost(host) != initial.host ||
                (port.toIntOrNull() ?: 22) != initial.port) &&
            SshKnownHosts.isPinned(
                context,
                SshProfileRules.normalizeHost(host),
                port.toIntOrNull() ?: 22,
            )
        ) {
            Text(
                "The new endpoint is already trusted (pinned by another profile), so no fingerprint " +
                    "prompt will appear for it. Verify that endpoint is really this host.",
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                color = MaterialTheme.colorScheme.error,
                fontSize = 13.sp,
            )
        }
        error?.let {
            Text(it, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            TextButton(onClick = {
                val profile = SshHostProfile(
                    id = initial.id,
                    name = name.trim(),
                    host = SshProfileRules.normalizeHost(host),
                    port = if (port.isEmpty()) 22 else (port.toIntOrNull() ?: 0),
                    user = user.trim(),
                    auth = auth,
                    vaultKeyId = if (auth == SshHostProfile.AUTH_KEY) keyId else "",
                    defaultDir = SshProfileRules.normalizeDir(dir),
                    jumpHostId = jumpHostId,
                    jumpNote = if (jumpHostId == initial.jumpHostId) initial.jumpNote else "",
                )
                val problems = SshProfileRules.errors(profile)
                val conflict = SshProfileRules.nameConflict(SshHostStore.profiles(context), profile)
                // A jump chain that loops or runs too deep is refused at save.
                val chainProblem = if (profile.jumpHostId.isEmpty()) {
                    null
                } else {
                    val all = SshHostStore.profiles(context).filter { it.id != profile.id } + profile
                    (SshHostResolver.jumpChain(all, profile) as? SshHostResolver.Chain.Bad)?.message
                }
                val pastedInfo = if (auth == SshHostProfile.AUTH_PASTED_KEY && pastedKey.isNotBlank()) {
                    GitVaultSshKeys.inspect(pastedKey)
                } else {
                    null
                }
                error = when {
                    problems.isNotEmpty() -> problems.first()
                    pastedInfo != null && !pastedInfo.ok -> pastedInfo.problem
                    pastedInfo != null && pastedInfo.encrypted && keyPassphrase.isEmpty() ->
                        "This key is passphrase-protected. Enter its passphrase."
                    pastedInfo != null && !pastedInfo.encrypted && keyPassphrase.isNotEmpty() ->
                        "This key has no passphrase. Clear the passphrase field."
                    auth == SshHostProfile.AUTH_PASTED_KEY && pastedKey.isBlank() &&
                        (!hadPastedKey || removePastedKey) ->
                        "Paste the private key, or choose another way to log in."
                    conflict != null -> "Another host already uses the name \"${conflict.name}\". Names must be unique."
                    chainProblem != null -> chainProblem.replaceFirstChar { it.uppercase() }
                    // An imported host may legitimately have no password yet;
                    // only a host created here must bring one.
                    auth == SshHostProfile.AUTH_PASSWORD && password.isEmpty() && !hadPassword && isNew -> "Enter the password."
                    !SshHostStore.save(context, profile) -> "Could not save (at most ${SshProfileRules.MAX_PROFILES} hosts)."
                    else -> null
                }
                if (error == null) {
                    if (auth == SshHostProfile.AUTH_PASSWORD) {
                        if (password.isNotEmpty()) SshHostStore.setPassword(context, profile.id, password)
                    } else {
                        SshHostStore.setPassword(context, profile.id, "")
                    }
                    when {
                        auth != SshHostProfile.AUTH_PASTED_KEY ->
                            if (hadPastedKey) SshHostStore.setPastedKey(context, profile.id, "", "")
                        pastedKey.isNotBlank() ->
                            SshHostStore.setPastedKey(
                                context, profile.id,
                                pastedKey.replace("\r\n", "\n").replace('\r', '\n').trim() + "\n",
                                keyPassphrase,
                            )
                        removePastedKey ->
                            SshHostStore.setPastedKey(context, profile.id, "", "")
                        keyPassphrase.isNotEmpty() ->
                            // Keep the stored key, replace only its passphrase.
                            SshHostStore.setPastedKey(context, profile.id, null, keyPassphrase)
                    }
                    onSaved()
                }
            }) { Text("Save") }
        }
    }
}


/**
 * Copy [text] marked sensitive (Android 13+ hides it from the clipboard
 * preview/history UI): an export contains addresses and users (S-T11).
 */
private fun copySensitive(context: android.content.Context, text: String) {
    val manager = context.getSystemService(android.content.ClipboardManager::class.java) ?: return
    val clip = android.content.ClipData.newPlainText("SSH hosts", text)
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    manager.setPrimaryClip(clip)
}
