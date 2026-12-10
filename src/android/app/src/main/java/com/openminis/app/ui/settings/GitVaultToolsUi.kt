package com.openminis.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openminis.app.data.gitvault.GitVault
import com.openminis.app.data.gitvault.GitVaultEntry
import com.openminis.app.data.gitvault.GitVaultHosts
import com.openminis.app.data.gitvault.GitVaultKind
import com.openminis.app.data.gitvault.GitVaultSshKeys
import com.openminis.app.data.gitvault.GitVaultStatus
import com.openminis.app.data.gitvault.GitVaultStatusStore
import com.openminis.app.data.gitvault.GitVaultTester
import com.openminis.app.data.gitvault.GitVaultTokenCheck
import com.openminis.app.ui.components.DialogTextField
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [T-coding-m13-vault] The pieces the Git vault screen gained in M13, kept out of
 * GitVaultScreen.kt so that file only carries small call sites:
 *  - host validation hint + one-tap hosts for the add flow,
 *  - "which entry would be used for host X" preview,
 *  - per-entry Test (token: live API call; SSH key: parse check) and its result,
 *  - in-app ed25519 key generation with a copyable public key,
 *  - the last-test line for the entry list.
 *
 * Strings are hardcoded English, as in the fork's other own UI files.
 *
 * Secret handling: a secret is read only at the moment the user taps Test (or is
 * the text they just typed), goes to [GitVaultTester] / [GitVaultSshKeys], and is
 * never placed in any text this file renders, stores or copies. The only thing
 * ever put on the clipboard is a PUBLIC key.
 */

/** Second subtitle line for an entry in the list: last test result, or that there is none. */
internal fun gitVaultStatusSuffix(context: Context, entry: GitVaultEntry): String {
    val status = GitVaultStatusStore.currentFor(context, entry) ?: return "\nNot tested yet"
    val now = System.currentTimeMillis()
    val mark = if (status.needsAttention(now)) "⚠ " else ""
    return "\n" + mark + "Test: " + status.line(now)
}

/**
 * Called by the editor right before it saves. A replaced secret retires the old
 * result; a result obtained for exactly the secret and host being saved is kept,
 * so "add, test, save" does not end on "Not tested yet".
 */
internal fun gitVaultCommitStatus(
    context: Context,
    id: String,
    secretReplaced: Boolean,
    pending: GitVaultStatus?,
) {
    if (secretReplaced) GitVaultStatusStore.clear(context, id)
    if (pending != null) GitVaultStatusStore.put(context, id, pending)
}

/** Under the host field: what blocks saving, what to be careful about, what will be stored. */
@Composable
internal fun GitVaultHostHint(rawHost: String, entryId: String, kind: GitVaultKind) {
    val context = LocalContext.current
    if (rawHost.isBlank()) return
    val check = GitVaultHosts.check(rawHost)
    val lines = mutableListOf<Pair<String, Boolean>>()
    val error = check.error
    if (error != null) {
        lines += error to true
    } else {
        if (check.normalized != rawHost.trim()) lines += "Will be saved as ${check.normalized}" to false
        val warning = check.warning
        if (warning != null) lines += warning to true
        val twin = GitVaultHosts.duplicateOf(GitVault.entries(context), entryId, check.normalized, kind)
        if (twin != null) {
            lines += "Another entry of this kind already uses ${twin.host}; only the first enabled one is used." to true
        }
    }
    if (lines.isEmpty()) return
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
        for ((text, strong) in lines) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (strong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** One-tap hosts for a new entry. */
@Composable
internal fun GitVaultHostSuggestions(onPick: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp),
    ) {
        for (host in GitVaultHosts.SUGGESTED_HOSTS) {
            TextButton(onClick = { onPick(host) }) { Text(host) }
        }
    }
}

/** List-screen section: type a host or paste a URL, see which token and key would be used. */
@Composable
internal fun GitVaultHostPreviewSection(entries: List<GitVaultEntry>) {
    val context = LocalContext.current
    var probe by remember { mutableStateOf("") }
    // Which entries hold a secret: read once per list change, not per keystroke.
    val filled = remember(entries) { entries.filter { GitVault.hasSecret(context, it.id) }.map { it.id }.toSet() }
    val preview = if (probe.isBlank()) null else GitVaultHosts.preview(entries, probe) { it in filled }
    val text = if (probe.isNotBlank() && preview == null) {
        "That does not contain a host name."
    } else {
        GitVaultHosts.previewText(preview)
    }
    SettingsSection(header = "Which entry is used", footer = text) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            DialogTextField(
                value = probe,
                onValueChange = { probe = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = "github.com or a repository URL",
            )
        }
    }
}

/**
 * Editor section: Test, key generation, and their results.
 *
 * [typedSecret] is what is in the editor's secret field right now ("" when the
 * user has not typed, in which case the stored secret of [entryId] is used).
 * [onGenerated] hands a new private key to the editor's secret field.
 * [onPendingStatus] reports a result obtained for [typedSecret], so the editor
 * can keep it if that exact secret is then saved; results for the stored secret
 * are written to [GitVaultStatusStore] here.
 */
@Composable
internal fun GitVaultCheckSection(
    entryId: String,
    isNew: Boolean,
    host: String,
    kind: GitVaultKind,
    username: String,
    typedSecret: String,
    hasStoredSecret: Boolean,
    onGenerated: (String) -> Unit,
    onPendingStatus: (GitVaultStatus?, String) -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val isSsh = kind == GitVaultKind.SSH_KEY

    var job by remember { mutableStateOf<Job?>(null) }
    var running by remember { mutableStateOf(false) }
    var resultText by remember(kind) { mutableStateOf<String?>(null) }
    var resultOk by remember(kind) { mutableStateOf(true) }
    var publicKey by remember(kind) { mutableStateOf("") }
    var copied by remember(kind) { mutableStateOf(false) }

    val canTest = typedSecret.isNotEmpty() || (!isNew && hasStoredSecret)
    val concreteHost = GitVaultHosts.concreteHost(host)

    fun record(status: GitVaultStatus, usedTyped: String) {
        if (usedTyped.isEmpty() && !isNew) GitVaultStatusStore.put(appContext, entryId, status)
        else onPendingStatus(status, usedTyped)
    }

    fun runTest() {
        val usedTyped = typedSecret
        copied = false
        running = true
        resultText = null
        job = scope.launch {
            try {
                val secret = if (usedTyped.isNotEmpty()) {
                    usedTyped
                } else {
                    withContext(Dispatchers.IO) { GitVault.secretFor(appContext, entryId) }
                }
                if (isSsh) {
                    val info = withContext(Dispatchers.Default) { GitVaultSshKeys.inspect(secret) }
                    resultOk = info.ok
                    publicKey = info.publicKeyLine
                    resultText = buildString {
                        append(info.summary())
                        if (info.ok && info.problem.isNotEmpty()) append("\n").append(info.problem)
                        if (info.ok && info.encrypted) {
                            append("\nPassphrase-protected: git in the terminal will ask for the passphrase.")
                        }
                        if (info.ok) append("\nThis checks the key itself, not whether the host accepts it.")
                    }
                    record(GitVaultStatus.ofKey(info, host, System.currentTimeMillis()), usedTyped)
                } else {
                    val result = GitVaultTester.testToken(concreteHost.orEmpty(), username, secret)
                    val now = System.currentTimeMillis()
                    resultOk = result.ok
                    resultText = GitVaultTokenCheck.details(result, now)
                    record(GitVaultStatus.ofToken(result, host, now), usedTyped)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Deliberately no exception text: it is not known to be free of the secret.
                resultOk = false
                resultText = "The test could not be run."
            } finally {
                running = false
            }
        }
    }

    SettingsSection(
        header = "Check",
        footer = if (isSsh) {
            "Check key reads the key's type, fingerprint and whether it is passphrase-protected. Nothing is sent anywhere."
        } else {
            "Test signs in to the host's API over HTTPS with this token and shows the account, scopes and expiry the host reports."
        },
    ) {
        val wildcardToken = !isSsh && concreteHost == null
        SettingsRow(
            title = when {
                running -> "Cancel test"
                isSsh -> "Check key"
                else -> "Test token"
            },
            subtitle = when {
                running -> "Testing…"
                wildcardToken -> "A wildcard entry has no single host to call"
                !canTest -> if (isSsh) "Paste or generate a key first" else "Paste a token first"
                typedSecret.isNotEmpty() -> "Uses what you typed (not saved yet)"
                else -> "Uses the stored secret"
            },
            onClick = when {
                running -> {
                    {
                        job?.cancel()
                        running = false
                        resultOk = false
                        resultText = "Test cancelled."
                    }
                }
                canTest && !wildcardToken -> {
                    { runTest() }
                }
                else -> null
            },
            showChevron = false,
            showDivider = isSsh,
        )
        if (isSsh) {
            SettingsRow(
                title = if (hasStoredSecret) "Generate a replacement key" else "Generate a new key",
                subtitle = when {
                    typedSecret.isNotEmpty() -> "Clear the key field to generate one"
                    hasStoredSecret -> "New ed25519 key; replaces the stored key when you save"
                    else -> "New ed25519 key, made on this device"
                },
                onClick = if (typedSecret.isNotEmpty() || running) {
                    null
                } else {
                    {
                        running = true
                        copied = false
                        job = scope.launch {
                            try {
                                val key = withContext(Dispatchers.Default) {
                                    GitVaultSshKeys.generateEd25519(SecureRandom(), "openminis")
                                }
                                onGenerated(key.privateKey)
                                publicKey = key.publicKeyLine
                                resultOk = true
                                resultText = "New ED25519 key · ${key.fingerprint}\n" +
                                    "Add the public key below to the host (SSH keys / deploy keys), then Save."
                                onPendingStatus(
                                    GitVaultStatus.ofKey(
                                        GitVaultSshKeys.inspect(key.privateKey),
                                        host,
                                        System.currentTimeMillis(),
                                    ),
                                    key.privateKey,
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                resultOk = false
                                resultText = "The key could not be generated."
                            } finally {
                                running = false
                            }
                        }
                    }
                },
                showChevron = false,
                showDivider = false,
            )
        }
        val shown = resultText
        if (shown != null) {
            Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)) {
                Text(
                    text = shown,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (resultOk) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                )
                if (isSsh && publicKey.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Public key",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(
                            text = publicKey,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    TextButton(
                        onClick = {
                            copied = copyPublicKey(context, publicKey)
                        },
                    ) {
                        Text(if (copied) "Key copied" else "Copy public key")
                    }
                }
            }
        }
    }
}

/** Puts a PUBLIC key on the clipboard. Returns false when the clipboard refused it. */
private fun copyPublicKey(context: Context, publicKey: String): Boolean {
    return try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        manager.setPrimaryClip(ClipData.newPlainText("SSH public key", publicKey))
        true
    } catch (_: Exception) {
        false
    }
}
