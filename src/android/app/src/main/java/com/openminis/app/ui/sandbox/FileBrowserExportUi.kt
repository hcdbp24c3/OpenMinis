package com.openminis.app.ui.sandbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.ui.components.MinisTextButton
import java.io.File

/*
 * [fork: files-download] The file browser's selection bar and the dialogs of a
 * download: "zip or folder?", progress with Cancel, the result. Wording is
 * hardcoded English, like the fork's other screens.
 */

/** Top-bar actions while rows are being selected. */
@Composable
internal fun FileSelectionActions(
    selectedCount: Int,
    fileCount: Int,
    allSelected: Boolean,
    onToggleAll: () -> Unit,
    onDownload: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    IconButton(onClick = onToggleAll) {
        Icon(
            if (allSelected) Icons.Filled.Deselect else Icons.Filled.SelectAll,
            contentDescription = if (allSelected) "Select none" else "Select all",
        )
    }
    IconButton(onClick = onDownload, enabled = selectedCount > 0) {
        Icon(Icons.Filled.Download, contentDescription = "Download")
    }
    IconButton(onClick = onShare, enabled = selectedCount > 0) {
        Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.filepreview_share))
    }
    // Only files are deleted from here, so a folders-only selection has nothing to delete.
    IconButton(onClick = onDelete, enabled = fileCount > 0) {
        Icon(
            Icons.Filled.Delete,
            contentDescription = stringResource(R.string.delete),
            tint = if (fileCount > 0) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        )
    }
}

/** A folder or several items: one zip, or the files as they are in a folder? */
@Composable
internal fun DownloadChoiceDialog(
    itemCount: Int,
    onZip: () -> Unit,
    onFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (itemCount == 1) "Download folder" else "Download $itemCount items") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DownloadChoiceRow(
                    icon = Icons.Filled.FolderZip,
                    title = "Save as zip",
                    detail = "One .zip file, wherever you choose. Fastest, and keeps the folder structure.",
                    onClick = onZip,
                )
                DownloadChoiceRow(
                    icon = Icons.Filled.Folder,
                    title = "Save to a folder",
                    detail = "Copies the files as they are into a folder you pick. Slower with many small files.",
                    onClick = onFolder,
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            MinisTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun DownloadChoiceRow(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(modifier = Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Confirms deleting the selected files; says so when folders will be kept. */
@Composable
internal fun BulkDeleteDialog(
    fileCount: Int,
    folderCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete ${ExportText.files(fileCount)}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.filebrowser_delete_message))
                if (folderCount > 0) {
                    Text(
                        if (folderCount == 1) "The selected folder is kept: only files are deleted from here."
                        else "The $folderCount selected folders are kept: only files are deleted from here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            MinisTextButton(onClick = onConfirm) {
                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            MinisTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * A download in progress (not dismissable: only Cancel, which waits for the
 * unfinished file to be removed) and then its result.
 */
@Composable
internal fun FileExportDialog(
    state: FileExportUiState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onShareZip: (File) -> Unit,
) {
    when (state) {
        is FileExportUiState.Preparing -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Preparing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        if (state.cancelling) "Cancelling" else "Listing the files",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {},
            dismissButton = {
                MinisTextButton(onClick = onCancel, enabled = !state.cancelling) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )

        is FileExportUiState.Running -> AlertDialog(
            onDismissRequest = {},
            title = {
                Text(
                    when (state.kind) {
                        ExportKind.FILE -> "Saving the file"
                        ExportKind.ZIP, ExportKind.SHARE_ZIP -> "Creating the zip"
                        ExportKind.FOLDER -> "Copying to the folder"
                    },
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val fraction = state.progress.fraction()
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    Text(
                        if (state.cancelling) "Cancelling" else ExportText.progressLine(state.progress),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (state.current.isNotEmpty()) {
                        Text(
                            state.current,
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

        is FileExportUiState.Finished -> {
            val result = state.result
            val zip = state.shareZip
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (zip != null && result.clean) "Zip ready" else ExportText.title(result)) },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(ExportText.summary(result), style = MaterialTheme.typography.bodyMedium)
                        for (line in ExportText.failureLines(result.failures, MAX_FAILURE_LINES)) {
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
                confirmButton = {
                    if (zip != null) {
                        MinisTextButton(onClick = { onShareZip(zip) }) { Text(stringResource(R.string.filepreview_share)) }
                    } else {
                        MinisTextButton(onClick = onDismiss) { Text("OK") }
                    }
                },
                dismissButton = {
                    if (zip != null) {
                        MinisTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    }
                },
            )
        }
    }
}

private const val MAX_FAILURE_LINES = 8
