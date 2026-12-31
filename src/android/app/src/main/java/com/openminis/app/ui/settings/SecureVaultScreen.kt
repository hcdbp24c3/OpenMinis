package com.openminis.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.openminis.app.R
import com.openminis.app.agent.vault.VaultRequestCenter
import com.openminis.app.data.vault.SecureVault
import com.openminis.app.data.vault.SecureVaultStore
import com.openminis.app.data.vault.VaultApprovalMode
import com.openminis.app.data.vault.VaultAuditEvent
import com.openminis.app.data.vault.VaultEntry
import com.openminis.app.data.vault.VaultKind
import com.openminis.app.data.vault.VaultSecret
import com.openminis.app.ui.components.DialogTextField
import com.openminis.app.ui.components.SecretKeyboardOptions
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [T-secure-vault] Settings › Secure vault + the agent's entry dialog.
 *
 * A stored value is never displayed — not masked-with-length, not behind a
 * reveal button. The editor's secret field starts empty; typing replaces,
 * leaving it empty keeps. There is no app-lock/biometric infrastructure in
 * the app to gate this screen with, so it relies on the device lock like
 * every other credential screen here (Git vault, provider keys); the entry
 * dialog itself is FLAG_SECURE so the typed value stays out of screenshots
 * and the recents thumbnail.
 */
@Composable
fun SecureVaultScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { SecureVault.store(context) }
    var entries by remember { mutableStateOf(store.entries()) }
    // Corrupt metadata reads as an empty list; it must never LOOK like
    // an empty vault (that is how a user ends up tapping Rotate to
    // "fix" it). Shown as its own state, Rotate/Add disabled.
    var metadataCorrupt by remember { mutableStateOf(store.metadataCorrupt()) }
    var orphanQuarantine by remember { mutableStateOf(store.quarantinedOrphanCount()) }
    var approvalMode by remember { mutableStateOf(store.approvalMode) }
    var shellAllowed by remember { mutableStateOf(store.shellAllowed) }
    var audit by remember { mutableStateOf(store.auditEvents(limit = 100)) }
    var confirmRotate by remember { mutableStateOf(false) }
    var rotateResult by remember { mutableStateOf<String?>(null) }
    var rotating by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // null = list; "" = adding; otherwise the id being edited.
    var editingId by remember { mutableStateOf<String?>(null) }
    val editing = entries.firstOrNull { it.id == editingId }

    BackHandler(enabled = editingId != null) { editingId = null }

    if (editingId != null) {
        SecureVaultEditor(
            entry = editing,
            onCancel = { editingId = null },
            onSave = { name, kind, host, username, secret, useOnce ->
                // A binding that does not parse is refused here instead of
                // being stored in a form that never matches. Adding under
                // an existing name is refused too — never a silent
                // overwrite of the stored credential.
                if (SecureVaultStore.normalizeBinding(host) == null) {
                    "binding"
                } else if (editing == null) {
                    val duplicate = store.entries()
                        .any { it.name.equals(name, ignoreCase = true) }
                    if (duplicate) {
                        "duplicate"
                    } else {
                        runCatching {
                            store.put(
                                name, kind, host,
                                VaultSecret(username, secret.orEmpty()), useOnce,
                            )
                        }.fold(
                            onSuccess = {
                                entries = store.entries()
                                audit = store.auditEvents(limit = 100)
                                editingId = null
                                null
                            },
                            onFailure = {
                                if (it is IllegalArgumentException) "limit" else "keystore"
                            },
                        )
                    }
                } else {
                    // Edit in place: the id (and the agent's reference)
                    // survives a rename, a typed secret replaces, an empty
                    // field keeps the sealed value, and renaming onto
                    // another entry's name is refused.
                    // A typed username with an empty secret still edits
                    // the login (the store keeps the stored password);
                    // a typed secret with an empty username keeps the
                    // stored username.
                    val payload = when {
                        secret != null -> VaultSecret(username, secret)
                        kind == VaultKind.LOGIN && username.isNotEmpty() ->
                            VaultSecret(username, "")
                        else -> null
                    }
                    val updateResult = runCatching {
                        store.update(
                            id = editing.id,
                            name = name,
                            kind = kind,
                            host = host,
                            secret = payload,
                            useOnce = useOnce,
                        )
                    }
                    val updated = updateResult.getOrNull()
                    if (updateResult.isFailure) {
                        if (updateResult.exceptionOrNull() is IllegalArgumentException) {
                            "limit"
                        } else {
                            "keystore"
                        }
                    } else if (updated != null) {
                        entries = store.entries()
                        audit = store.auditEvents(limit = 100)
                        editingId = null
                        null
                    } else if (payload != null && store.claimActive(editing)) {
                        "claimed"
                    } else {
                        "duplicate"
                    }
                }
            },
            onDelete = editing?.let {
                {
                    store.delete(it.id)
                    entries = store.entries()
                    editingId = null
                }
            },
        )
        return
    }

    SettingsScaffold(
        title = stringResource(R.string.settings_secure_vault),
        onBack = onBack,
    ) {
        // Use policy. It persists in the vault store and is read fresh
        // at every use, so changing it applies to the next use —
        // including over approvals already given in a conversation.
        // Boundaries that are not approval (origin binding, scrubbing,
        // audit, sub-agent block, use-once) hold in every mode.
        SettingsSection(
            header = stringResource(R.string.secure_vault_protection_header),
            footer = stringResource(R.string.secure_vault_protection_footer),
        ) {
            VaultApprovalMode.entries.forEach { mode ->
                SettingsRow(
                    title = stringResource(
                        when (mode) {
                            VaultApprovalMode.NEVER ->
                                R.string.secure_vault_approval_never_title
                            VaultApprovalMode.FIRST_USE ->
                                R.string.secure_vault_approval_first_title
                            VaultApprovalMode.STRICT ->
                                R.string.secure_vault_approval_strict_title
                        },
                    ),
                    subtitle = stringResource(
                        when (mode) {
                            VaultApprovalMode.NEVER ->
                                R.string.secure_vault_approval_never_subtitle
                            VaultApprovalMode.FIRST_USE ->
                                R.string.secure_vault_approval_first_subtitle
                            VaultApprovalMode.STRICT ->
                                R.string.secure_vault_approval_strict_subtitle
                        },
                    ),
                    onClick = {
                        approvalMode = mode
                        store.approvalMode = mode
                        audit = store.auditEvents(limit = 100)
                    },
                    showChevron = false,
                    trailing = {
                        RadioButton(
                            selected = approvalMode == mode,
                            onClick = {
                                approvalMode = mode
                                store.approvalMode = mode
                                audit = store.auditEvents(limit = 100)
                            },
                        )
                    },
                )
            }
            SettingsSwitchRow(
                title = stringResource(R.string.secure_vault_allow_shell_title),
                subtitle = stringResource(R.string.secure_vault_allow_shell_subtitle),
                checked = shellAllowed,
                onCheckedChange = {
                    shellAllowed = it
                    store.shellAllowed = it
                    audit = store.auditEvents(limit = 100)
                },
            )
            SettingsRow(
                title = stringResource(R.string.secure_vault_rotate_title),
                subtitle = when {
                    metadataCorrupt ->
                        stringResource(R.string.secure_vault_corrupt_subtitle)
                    else -> rotateResult
                        ?: stringResource(R.string.secure_vault_rotate_subtitle)
                },
                // Disabled while corrupt: rotating on an empty-looking
                // list would delete the key every secret is sealed under.
                onClick = if (metadataCorrupt) null else ({ confirmRotate = true }),
                showChevron = false,
                showDivider = false,
            )
        }
        SettingsSection(
            header = stringResource(R.string.secure_vault_header),
            footer = stringResource(R.string.secure_vault_footer),
        ) {
            if (metadataCorrupt) {
                SettingsRow(
                    title = stringResource(R.string.secure_vault_corrupt_title),
                    subtitle = stringResource(R.string.secure_vault_corrupt_subtitle),
                    icon = Icons.Outlined.Lock,
                    iconColor = MaterialTheme.colorScheme.error,
                    showDivider = false,
                    minHeight = 72.dp,
                )
            } else if (entries.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.secure_vault_empty),
                    icon = Icons.Outlined.Lock,
                    onClick = { editingId = "" },
                    showDivider = false,
                    minHeight = 72.dp,
                )
            } else {
                entries.forEach { entry ->
                    SettingsRow(
                        title = entry.name,
                        subtitle = vaultSubtitle(entry),
                        icon = Icons.Outlined.Lock,
                        onClick = { editingId = entry.id },
                    )
                }
                SettingsRow(
                    title = stringResource(R.string.secure_vault_add),
                    icon = Icons.Outlined.Add,
                    iconColor = MaterialTheme.colorScheme.primary,
                    onClick = { editingId = "" },
                    showDivider = false,
                )
            }
        }
        if (!metadataCorrupt && orphanQuarantine > 0) {
            SettingsSection(
                header = stringResource(R.string.secure_vault_header),
            ) {
                SettingsRow(
                    title = stringResource(
                        R.string.secure_vault_orphan_quarantine, orphanQuarantine,
                    ),
                    subtitle = stringResource(
                        R.string.secure_vault_orphan_quarantine_subtitle,
                    ),
                    icon = Icons.Outlined.Lock,
                    iconColor = MaterialTheme.colorScheme.error,
                    showDivider = false,
                    minHeight = 72.dp,
                )
            }
        }
        // Audit ledger: time, entry, scope and result — never values.
        SettingsSection(
            header = stringResource(R.string.secure_vault_audit_header),
        ) {
            if (audit.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.secure_vault_audit_empty),
                    showDivider = false,
                    minHeight = 72.dp,
                )
            } else {
                audit.forEachIndexed { index, event ->
                    SettingsRow(
                        title = auditTitle(event),
                        subtitle = auditSubtitle(event),
                        showDivider = index < audit.size - 1,
                    )
                }
            }
        }
    }

    if (confirmRotate) {
        AlertDialog(
            onDismissRequest = { confirmRotate = false },
            text = { Text(stringResource(R.string.secure_vault_rotate_confirm)) },
            confirmButton = {
                TextButton(
                    enabled = !rotating,
                    onClick = {
                        confirmRotate = false
                        rotating = true
                        // Re-sealing every entry is Keystore + disk work:
                        // off the main thread, so a large vault cannot
                        // jank or ANR the settings screen.
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { store.rotateKey() }.getOrElse {
                                    SecureVaultStore.RotateResult(
                                        0,
                                        context.getString(
                                            R.string.secure_vault_keystore_error,
                                        ),
                                    )
                                }
                            }
                            rotateResult = result.error
                                ?: context.getString(
                                    R.string.secure_vault_rotate_done, result.rotated,
                                )
                            entries = store.entries()
                            metadataCorrupt = store.metadataCorrupt()
                            orphanQuarantine = store.quarantinedOrphanCount()
                            audit = store.auditEvents(limit = 100)
                            rotating = false
                        }
                    },
                ) {
                    Text(stringResource(R.string.secure_vault_rotate_title))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRotate = false }) {
                    Text(stringResource(R.string.secure_vault_cancel))
                }
            },
        )
    }
}

private fun auditTitle(event: VaultAuditEvent): String =
    if (event.entryName.isEmpty()) event.event else "${event.event} · ${event.entryName}"

private fun auditSubtitle(event: VaultAuditEvent): String {
    val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        .format(Date(event.atMs))
    val parts = listOf(
        time, event.scope, event.result, event.approvalMode, event.target,
    ).filter { it.isNotEmpty() }
    return parts.joinToString(" · ")
}

@Composable
private fun vaultSubtitle(entry: VaultEntry): String {
    val kind = stringResource(
        when (entry.kind) {
            VaultKind.API_KEY -> R.string.secure_vault_kind_api_key
            VaultKind.PASSWORD -> R.string.secure_vault_kind_password
            VaultKind.LOGIN -> R.string.secure_vault_kind_login
            VaultKind.TOKEN -> R.string.secure_vault_kind_token
        },
    )
    val host = when {
        entry.host.isEmpty() ->
            " · " + stringResource(R.string.secure_vault_unbound)
        !entry.host.contains("://") ->
            " · ${entry.host} · " + stringResource(R.string.secure_vault_legacy_binding)
        else -> " · ${entry.host}"
    }
    val used = if (entry.lastUsedAtMs > 0) {
        stringResource(
            R.string.secure_vault_last_used,
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(entry.lastUsedAtMs)),
        )
    } else {
        stringResource(R.string.secure_vault_never_used)
    }
    val once = if (entry.useOnce) " · ${stringResource(R.string.secure_vault_use_once)}" else ""
    return "$kind$host$once · $used"
}

@Composable
private fun SecureVaultEditor(
    entry: VaultEntry?,
    onCancel: () -> Unit,
    // Returns an error kind ("binding"/"duplicate"/"claimed"/"limit"/"keystore") or null.
    onSave: (name: String, kind: VaultKind, host: String, username: String, secret: String?, useOnce: Boolean) -> String?,
    onDelete: (() -> Unit)?,
) {
    var name by remember { mutableStateOf(entry?.name.orEmpty()) }
    var kind by remember { mutableStateOf(entry?.kind ?: VaultKind.API_KEY) }
    var host by remember { mutableStateOf(entry?.host.orEmpty()) }
    var username by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var useOnce by remember { mutableStateOf(entry?.useOnce ?: false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val duplicateError = stringResource(R.string.secure_vault_duplicate_name)
    val bindingError = stringResource(R.string.secure_vault_invalid_binding)
    val claimedError = stringResource(R.string.secure_vault_claimed)
    val keystoreError = stringResource(R.string.secure_vault_keystore_error)
    val limitError = stringResource(R.string.secure_vault_limit_error)
    // FLAG_SECURE while the editor is open, like the request dialog: a
    // typed secret (even masked) stays out of screenshots/recents.
    val editorView = LocalView.current
    DisposableEffect(editorView) {
        val window = (editorView.context as? android.app.Activity)?.window
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    SettingsScaffold(
        title = stringResource(
            if (entry == null) R.string.secure_vault_add else R.string.settings_secure_vault,
        ),
        onBack = onCancel,
    ) {
        Column(
            // SettingsScaffold already scrolls; nesting another vertical
            // scroll here would measure with infinite height.
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            VaultEntryFields(
                name = name, onName = { name = it },
                kind = kind, onKind = { kind = it },
                host = host, onHost = { host = it },
                username = username, onUsername = { username = it },
                secret = secret, onSecret = { secret = it },
                secretLabel = stringResource(
                    if (entry == null) R.string.secure_vault_secret
                    else R.string.secure_vault_secret_replace,
                ),
                useOnce = useOnce, onUseOnce = { useOnce = it },
            )
            saveError?.let { error ->
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (entry != null) {
                Text(
                    stringResource(R.string.secure_vault_masked),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (onDelete != null) {
                    TextButton(onClick = { confirmDelete = true }) {
                        Text(
                            stringResource(R.string.secure_vault_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.secure_vault_cancel))
                }
                TextButton(
                    onClick = {
                        saveError = when (
                            onSave(
                                name.trim(), kind, host, username.trim(),
                                secret.takeIf { it.isNotEmpty() }, useOnce,
                            )
                        ) {
                            null -> null
                            "binding" -> bindingError
                            "claimed" -> claimedError
                            "limit" -> limitError
                            "keystore" -> keystoreError
                            else -> duplicateError
                        }
                    },
                    enabled = name.isNotBlank() && (entry != null || secret.isNotEmpty()),
                ) {
                    Text(stringResource(R.string.secure_vault_save))
                }
            }
        }
    }

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            text = { Text(stringResource(R.string.secure_vault_delete_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete() }) {
                    Text(
                        stringResource(R.string.secure_vault_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.secure_vault_cancel))
                }
            },
        )
    }
}

/** The shared entry fields: Settings editor and the agent's request dialog. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VaultEntryFields(
    name: String, onName: (String) -> Unit,
    kind: VaultKind, onKind: (VaultKind) -> Unit,
    host: String, onHost: (String) -> Unit,
    username: String, onUsername: (String) -> Unit,
    secret: String, onSecret: (String) -> Unit,
    secretLabel: String,
    useOnce: Boolean, onUseOnce: (Boolean) -> Unit,
    kindEditable: Boolean = true,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column {
            Text(stringResource(R.string.secure_vault_name), style = MaterialTheme.typography.labelLarge)
            DialogTextField(value = name, onValueChange = onName, modifier = Modifier.fillMaxWidth())
        }
        if (kindEditable) {
            Column {
                Text(stringResource(R.string.secure_vault_kind), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VaultKind.entries.forEach { candidate ->
                        FilterChip(
                            selected = kind == candidate,
                            onClick = { onKind(candidate) },
                            label = {
                                Text(
                                    stringResource(
                                        when (candidate) {
                                            VaultKind.API_KEY -> R.string.secure_vault_kind_api_key
                                            VaultKind.PASSWORD -> R.string.secure_vault_kind_password
                                            VaultKind.LOGIN -> R.string.secure_vault_kind_login
                                            VaultKind.TOKEN -> R.string.secure_vault_kind_token
                                        },
                                    ),
                                )
                            },
                        )
                    }
                }
            }
        }
        Column {
            Text(stringResource(R.string.secure_vault_host), style = MaterialTheme.typography.labelLarge)
            DialogTextField(
                value = host, onValueChange = onHost,
                placeholder = stringResource(R.string.secure_vault_host_hint),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (kind == VaultKind.LOGIN) {
            Column {
                Text(stringResource(R.string.secure_vault_username), style = MaterialTheme.typography.labelLarge)
                DialogTextField(value = username, onValueChange = onUsername, modifier = Modifier.fillMaxWidth())
            }
        }
        Column {
            Text(secretLabel, style = MaterialTheme.typography.labelLarge)
            DialogTextField(
                value = secret, onValueChange = onSecret,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = SecretKeyboardOptions,
                visualTransformation = PasswordVisualTransformation(),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = useOnce, onCheckedChange = onUseOnce)
            Text(stringResource(R.string.secure_vault_use_once))
        }
    }
}

/**
 * [T-secure-vault] The agent's credential request, over every screen (the
 * tool call may belong to a chat that is not on screen). FLAG_SECURE: the
 * typed value stays out of screenshots and the recents thumbnail.
 */
@Composable
fun VaultRequestHost() {
    val context = LocalContext.current
    val request by VaultRequestCenter.pending.collectAsState()
    val current = request ?: return

    key(current.id) {
        var name by remember { mutableStateOf(current.suggestedName) }
        var host by remember { mutableStateOf(current.host) }
        var username by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        var useOnce by remember { mutableStateOf(false) }
        var saveError by remember { mutableStateOf<String?>(null) }
        val duplicateError = stringResource(R.string.secure_vault_duplicate_name)
        val keystoreError = stringResource(R.string.secure_vault_keystore_error)
        val limitError = stringResource(R.string.secure_vault_limit_error)

        Dialog(
            onDismissRequest = { VaultRequestCenter.cancel(current.id) },
            properties = DialogProperties(dismissOnClickOutside = false),
        ) {
            // FLAG_SECURE on the dialog window: no screenshots, no recents
            // thumbnail of the typed value. (This Compose version's
            // DialogProperties has no secureFlag parameter.)
            val view = LocalView.current
            androidx.compose.runtime.SideEffect {
                (view.parent as? DialogWindowProvider)?.window?.setFlags(
                    android.view.WindowManager.LayoutParams.FLAG_SECURE,
                    android.view.WindowManager.LayoutParams.FLAG_SECURE,
                )
            }
            androidx.compose.material3.Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        androidx.compose.material3.Icon(
                            Icons.Outlined.Lock,
                            contentDescription = null,
                        )
                        Text(
                            stringResource(R.string.vault_request_title),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                    }
                    Text(current.purpose, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.vault_request_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    VaultEntryFields(
                        name = name, onName = { name = it },
                        kind = current.kind, onKind = {},
                        host = host, onHost = { host = it },
                        username = username, onUsername = { username = it },
                        secret = secret, onSecret = { secret = it },
                        secretLabel = stringResource(R.string.secure_vault_secret),
                        useOnce = useOnce, onUseOnce = { useOnce = it },
                        kindEditable = false,
                    )
                    saveError?.let { error ->
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { VaultRequestCenter.cancel(current.id) }) {
                            Text(stringResource(R.string.secure_vault_cancel))
                        }
                        TextButton(
                            onClick = {
                                // A name that already exists is refused,
                                // never overwritten; the dialog stays open
                                // so the user can rename.
                                val store = SecureVault.store(context)
                                val saved = VaultRequestCenter.submit(
                                    store = store,
                                    requestId = current.id,
                                    name = name,
                                    username = username,
                                    secret = secret,
                                    host = host,
                                    useOnce = useOnce,
                                )
                                if (!saved) {
                                    saveError = if (
                                        secret.toByteArray(Charsets.UTF_8).size >
                                        SecureVaultStore.MAX_SECRET_BYTES ||
                                        username.toByteArray(Charsets.UTF_8).size >
                                        SecureVaultStore.MAX_USERNAME_BYTES ||
                                        name.trim().length > SecureVaultStore.MAX_NAME_CHARS ||
                                        store.entries().size >= SecureVaultStore.MAX_ENTRIES
                                    ) {
                                        limitError
                                    } else if (
                                        store.entries().any {
                                            it.name.equals(name.trim(), ignoreCase = true)
                                        }
                                    ) {
                                        duplicateError
                                    } else {
                                        keystoreError
                                    }
                                }
                            },
                            enabled = name.isNotBlank() && secret.isNotEmpty() &&
                                SecureVaultStore.normalizeBinding(host) != null,
                        ) {
                            Text(
                                stringResource(
                                    if (useOnce) R.string.vault_request_use_once
                                    else R.string.vault_request_save,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}
