package com.openminis.app.ui.sandbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.ui.components.MinisTextButton

/*
 * [fork: files-m16] The file browser's search bar and the dialogs of its file
 * operations (new, rename, delete, copy / move, import, details). Kept out of
 * FileBrowserScreen.kt so that file stays about the list.
 */

/** One row of a menu: the row ⋯ menu, the top ⋯ menu and the selection ⋯ menu share it. */
internal class MenuAction(
    val label: String,
    val icon: ImageVector,
    val danger: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
internal fun MenuActionItems(actions: List<MenuAction>, onDismiss: () -> Unit) {
    for (action in actions) {
        val color = if (action.danger) MaterialTheme.colorScheme.error else Color.Unspecified
        DropdownMenuItem(
            text = { Text(action.label, color = color) },
            leadingIcon = {
                if (action.danger) {
                    Icon(action.icon, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                } else {
                    Icon(action.icon, contentDescription = null)
                }
            },
            onClick = {
                onDismiss()
                action.onClick()
            },
        )
    }
}

/** The ⋯ at the end of the selection bar: what does not fit as an icon. */
@Composable
internal fun SelectionMoreMenu(actions: List<MenuAction>, enabled: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.filebrowser_more_action))
        }
        com.openminis.app.ui.components.MinisMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            MenuActionItems(actions) { expanded = false }
        }
    }
}

/** The search field that takes the title's place in the top bar. */
@Composable
internal fun FileSearchField(query: String, onQueryChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        try {
            focus.requestFocus()
        } catch (_: Exception) {
            // Not laid out yet on a slow first frame: the field is still one tap away.
        }
    }
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focus),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge,
        placeholder = { Text("Search files", style = MaterialTheme.typography.bodyLarge) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Filled.Close, contentDescription = "Clear search")
                }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}

/** Under the path bar while searching: how many results, and the "Subfolders" switch. */
@Composable
internal fun FileSearchStatusRow(search: FileSearchUiState, onToggleSubfolders: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (search.searching) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = if (search.filtering) {
                SearchText.status(search.results.size, search.searching, search.stop, search.subfolders)
            } else {
                "Type a name. * and ? work as wildcards, e.g. *.kt"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        FilterChip(
            selected = search.subfolders,
            onClick = onToggleSubfolders,
            label = { Text("Subfolders") },
            leadingIcon = if (search.subfolders) {
                { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
            } else {
                null
            },
        )
    }
}

/** What a name is being asked for. */
internal sealed interface NameRequest {
    data object NewFolder : NameRequest
    data object NewFile : NameRequest
    data class Rename(val item: FileItem) : NameRequest
}

/** Asks for a name; the confirm button stays off while the name cannot be used. */
@Composable
internal fun FileNameDialog(request: NameRequest, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    val initial = if (request is NameRequest.Rename) request.item.name else ""
    var value by remember(request) {
        // A rename starts with the name selected up to its extension, so typing replaces it.
        val stem = if (request is NameRequest.Rename && !request.item.isDirectory) {
            ExportNames.splitExtension(initial).first.length
        } else {
            initial.length
        }
        mutableStateOf(TextFieldValue(initial, TextRange(0, stem)))
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(request) {
        try {
            focus.requestFocus()
        } catch (_: Exception) {
        }
    }
    val name = value.text
    val problem = if (name.isEmpty()) null else FileNameRules.problem(name)
    val usable = name.isNotEmpty() && problem == null && name != initial
    val submit = { if (usable) onConfirm(name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when (request) {
                    NameRequest.NewFolder -> "New folder"
                    NameRequest.NewFile -> "New file"
                    is NameRequest.Rename -> "Rename"
                },
            )
        },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus),
                singleLine = true,
                label = { Text("Name") },
                isError = problem != null,
                supportingText = if (problem != null) {
                    { Text(problem) }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        },
        confirmButton = {
            MinisTextButton(onClick = submit, enabled = usable) {
                Text(if (request is NameRequest.Rename) "Rename" else "Create")
            }
        },
        dismissButton = {
            MinisTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * Confirms a delete that includes folders (or several rows): says how many
 * files and folders go with it, counted while the dialog is open, and names
 * the rows that are left alone.
 */
@Composable
internal fun DeleteConfirmDialog(preview: DeletePreview, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val nothing = preview.targets.isEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(FileOpsText.deleteTitle(preview.fileCount, preview.folderCount)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!nothing) {
                    val single = preview.targets.singleOrNull()
                    if (single != null) {
                        Text(single.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (preview.folderCount > 0) {
                        val count = preview.count
                        if (count == null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Counting what is inside", style = MaterialTheme.typography.bodyMedium)
                            }
                        } else {
                            Text(FileOpsText.deleteCount(count), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Text(stringResource(R.string.filebrowser_delete_message), style = MaterialTheme.typography.bodyMedium)
                }
                FileOpsText.keptLine(preview.kept)?.let { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            if (nothing) {
                MinisTextButton(onClick = onDismiss) { Text("OK") }
            } else {
                MinisTextButton(onClick = onConfirm) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            if (!nothing) MinisTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** A copy, move, import or delete while it runs, then its problem report if there is one. */
@Composable
internal fun FileOpDialog(state: FileOpUiState, onCancel: () -> Unit, onDismiss: () -> Unit) {
    when (state) {
        is FileOpUiState.Running -> AlertDialog(
            onDismissRequest = {},
            title = { Text(state.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    val line = if (state.cancelling) "Cancelling" else state.detail
                    if (line.isNotEmpty()) {
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                MinisTextButton(onClick = onCancel, enabled = !state.cancelling) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )

        is FileOpUiState.Finished -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(state.title) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(state.message, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                MinisTextButton(onClick = onDismiss) { Text("OK") }
            },
        )
    }
}

@Composable
internal fun FileDetailsDialog(ui: FileDetailsUi, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ui.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DetailLine("Path", ui.path)
                    val d = ui.details
                    if (d == null) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        DetailLine("Type", d.kind)
                        d.linkTarget?.let { DetailLine("Points to", it) }
                        d.size?.let { DetailLine("Size", ExportText.bytes(it) + " ($it bytes)") }
                        d.childCount?.let { DetailLine("Contains", FileOpsText.items(it)) }
                        DetailLine("Modified", FileBrowserViewModel.formatDate(d.modifiedMs))
                        d.permissions?.let { DetailLine("Permissions", it) }
                    }
                }
            }
        },
        confirmButton = {
            MinisTextButton(onClick = onDismiss) { Text("OK") }
        },
    )
}

@Composable
private fun DetailLine(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** At the bottom while rows wait to be pasted: go to the destination, then "Move here" / "Paste here". */
@Composable
internal fun PasteBar(clipboard: FileClipboard, onPaste: () -> Unit, onCancel: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 3.dp) {
        Column(modifier = Modifier.navigationBarsPadding()) {
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        (if (clipboard.move) "Moving " else "Copying ") + FileOpsText.items(clipboard.files.size),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Open the destination folder",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                MinisTextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                MinisTextButton(onClick = onPaste) { Text(if (clipboard.move) "Move here" else "Paste here") }
            }
        }
    }
}
