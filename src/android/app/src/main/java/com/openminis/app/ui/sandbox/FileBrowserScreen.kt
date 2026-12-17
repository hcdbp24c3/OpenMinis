package com.openminis.app.ui.sandbox

import com.openminis.app.R
import androidx.compose.ui.res.stringResource
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.AppShortcut
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Share
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.openminis.app.ui.components.MinisTextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import com.openminis.app.ui.components.safeLaunchPicker
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.UploadFile
import com.openminis.app.ui.components.MenuSymbols
import com.openminis.app.ui.components.MenuItemIcon
import com.openminis.app.ui.components.MenuItemIconSize

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileBrowserScreen(
    viewModel: FileBrowserViewModel,
    onBack: () -> Unit,
    onPreviewFile: (FileItem) -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    // [FIX-261116-B-Android] The folder is read again when the page comes back
    // to the front (from a preview, from the chat, from another app) and when
    // a tool that can write files finishes - not only when it is opened.
    com.openminis.app.sandbox.OnSandboxFilesMayHaveChanged { viewModel.refresh() }
    var deleteTarget by remember { mutableStateOf<FileItem?>(null) }
    // T-pwa-3: long-press → "Add to Home Screen" sheet, hosted at screen
    // scope so the dropdown can dismiss before the bottom-sheet appears.
    var webAppSheetSource by remember { mutableStateOf<com.openminis.app.webapp.WebAppSource.HostFile?>(null) }

    // [fork: files-download] Multi-select and download to the phone's storage.
    val context = LocalContext.current
    val selection by viewModel.selection.collectAsState()
    val exportState by viewModel.exportState.collectAsState()
    // [fork: files-m16] While a search query is typed the list shows its
    // results (which may sit in subfolders) instead of the folder.
    val search by viewModel.search.collectAsState()
    val opState by viewModel.opState.collectAsState()
    val deletePreview by viewModel.deletePreview.collectAsState()
    val clipboard by viewModel.clipboard.collectAsState()
    val details by viewModel.details.collectAsState()
    val shownItems = if (search.filtering) search.results else state.items
    var nameRequest by remember { mutableStateOf<NameRequest?>(null) }
    val selectedItems = remember(selection.keys, shownItems) {
        shownItems.filter { it.file.absolutePath in selection.keys }
    }
    // What the "zip or folder?" question is about, and the bulk-delete confirmation.
    var downloadChoice by remember { mutableStateOf<DownloadRequest?>(null) }
    // "Save as" for one file or one zip; the folder picker for a file-by-file copy.
    val saveDocumentLauncher = rememberLauncherForActivityResult(SaveDocumentContract()) { uri ->
        viewModel.onExportDestination(context.contentResolver, uri, isTree = false)
    }
    val saveFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        viewModel.onExportDestination(context.contentResolver, uri, isTree = true)
    }
    // One plain file goes straight to "Save as"; a folder or several items ask
    // "zip or folder?" first.
    // [fork: files-m16] Files picked on the phone are copied into the folder shown.
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.importDocuments(context.contentResolver, uris)
    }
    val saveAs: (FileItem) -> Unit = { single ->
        viewModel.setPendingExport(PendingExport.SingleFile(single.file, single.name))
        val request = SaveDocumentRequest(FileExporter.mimeOf(single.name), ExportNames.safeName(single.name))
        if (!saveDocumentLauncher.safeLaunchPicker(request, context, "FileBrowser")) viewModel.dropPendingExport()
    }
    // One plain file: "Save to Downloads" or "Save as" (before Android 10 there
    // is only "Save as", so the picker opens at once as it always did).
    // Folders or several rows: Downloads, a zip, or a folder to pick.
    val startDownload: (List<FileItem>) -> Unit = { items ->
        val single = items.singleOrNull()?.takeIf { !it.isDirectory }
        if (single != null && !FileExporter.canSaveToDownloads) {
            saveAs(single)
        } else if (items.isNotEmpty()) {
            downloadChoice = DownloadRequest(viewModel.exportRoots(items), single, items.any { it.isDirectory })
        }
    }
    val saveToDownloads: (List<FileItem>) -> Unit = { items ->
        viewModel.rememberDownloadMode(DownloadMode.DOWNLOADS)
        viewModel.saveToDownloads(context.contentResolver, viewModel.exportRoots(items))
    }
    val requestDelete: (FileItem) -> Unit = { item ->
        // A folder goes through the counted confirmation; a file or a link keeps the simple one.
        if (item.isDirectory && !item.isSymlink) viewModel.requestDelete(listOf(item)) else deleteTarget = item
    }
    val shareSelected: () -> Unit = {
        val files = selectedItems.filter { !it.isDirectory }
        when (ShareRoute.of(files.size, selectedItems.size - files.size)) {
            ShareRoute.NONE -> Unit
            ShareRoute.SINGLE -> shareFile(context, files[0])
            ShareRoute.MULTIPLE -> FileExporter.shareFiles(context, files.map { it.file })
            ShareRoute.ZIP -> viewModel.shareAsZip(
                context.cacheDir,
                viewModel.exportRoots(selectedItems),
                ExportNames.zipFileName(selectedItems.map { it.name }, viewModel.currentFolderName()),
            )
        }
    }

    // When navigated into a subdirectory, the top-bar back button and the
    // system back gesture both pop one directory level first. The
    // ViewModel's `goBack()` returns `false` when we're already at the
    // initial entry directory (T145) — at that point we exit the screen
    // entirely rather than crawling further up toward the rootfs root,
    // mirroring iOS FileBrowserView. The state.canGoBack pre-check is
    // kept for the same shortcut and to flip the back button into a
    // pure "close" affordance once the user is back at the entry dir.
    val handleBack = {
        if (!state.canGoBack || !viewModel.goBack()) onBack()
    }

    BackHandler(enabled = true, onBack = handleBack)
    // [fork: files-m16] Back leaves search before it leaves the folder (and a
    // selection, registered below, before either).
    BackHandler(enabled = search.active) { viewModel.closeSearch() }
    // [fork: files-download] Registered after the handler above, so while a
    // selection is open the system back closes the selection first.
    BackHandler(enabled = selection.active) { viewModel.clearSelection() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (search.active && !selection.active) {
                        FileSearchField(query = search.query, onQueryChange = { viewModel.setSearchQuery(it) })
                    } else {
                        Text(
                            if (selection.active) FileSelection.title(selectedItems.size)
                            else stringResource(R.string.filebrowser_title),
                        )
                    }
                },
                navigationIcon = {
                    if (selection.active) {
                        IconButton(onClick = { viewModel.clearSelection() }) {
                            Icon(Icons.Filled.Close, contentDescription = "Cancel selection")
                        }
                    } else if (search.active) {
                        IconButton(onClick = { viewModel.closeSearch() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close search")
                        }
                    } else {
                        IconButton(onClick = handleBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                        }
                    }
                },
                actions = {
                    if (selection.active) {
                        // [fork: files-download] Select all, download, share, delete.
                        FileSelectionActions(
                            selectedCount = selectedItems.size,
                            // [fork: files-m16] Folders can be deleted too now.
                            fileCount = selectedItems.size,
                            allSelected = FileSelection.allSelected(
                                selection.keys,
                                shownItems.map { it.file.absolutePath },
                            ),
                            onToggleAll = { viewModel.toggleSelectAll() },
                            onDownload = { startDownload(selectedItems) },
                            onShare = shareSelected,
                            onDelete = { viewModel.requestDelete(selectedItems) },
                            more = {
                                val one = selectedItems.singleOrNull()
                                SelectionMoreMenu(
                                    enabled = selectedItems.isNotEmpty(),
                                    actions = buildList {
                                        add(MenuAction("Move to\u2026", Icons.AutoMirrored.Filled.DriveFileMove) { viewModel.cutOrCopy(selectedItems, move = true) })
                                        add(MenuAction("Copy to\u2026", Icons.Filled.FileCopy) { viewModel.cutOrCopy(selectedItems, move = false) })
                                        if (one != null) {
                                            add(MenuAction("Rename", Icons.Filled.DriveFileRenameOutline) { nameRequest = NameRequest.Rename(one) })
                                            add(MenuAction("Details", Icons.Filled.Info) { viewModel.showDetails(one) })
                                        }
                                    },
                                )
                            },
                        )
                    } else if (search.active) {
                        // The search field has the bar; the list's own menus stay on the rows.
                    } else {
                    IconButton(onClick = { viewModel.openSearch() }) {
                        Icon(Icons.Filled.Search, contentDescription = "Search files")
                    }
                    // [T-filebrowser-quick-exit] One tap out from any depth.
                    // The back arrow still pops one folder at a time; this
                    // only appears once the user is below the entry folder
                    // (at the entry folder the arrow already closes).
                    if (state.canGoBack) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.Filled.Close, contentDescription = "Close file browser")
                        }
                    }
                    // T-hidden-files a3e7f1d0: trailing toolbar collapsed
                    // to a single ⋯ menu (was a Sort-only IconButton). All
                    // functional actions now live under one entry point.
                    MoreMenu(
                        sortKey = state.sortKey,
                        ascending = state.sortAscending,
                        foldersFirst = state.foldersFirst,
                        showHidden = state.showHidden,
                        onSelectKey = { viewModel.setSort(key = it) },
                        onToggleDirection = { viewModel.setSort(ascending = !state.sortAscending) },
                        onToggleFoldersFirst = { viewModel.setSort(foldersFirst = !state.foldersFirst) },
                        onToggleShowHidden = { viewModel.setShowHidden(!state.showHidden) },
                        onSelect = { viewModel.startSelection() },
                        onDownloadFolder = {
                            downloadChoice = DownloadRequest(listOf(viewModel.currentFolderRoot()), null, true)
                        },
                        extra = listOf(
                            MenuAction("New folder", Icons.Filled.CreateNewFolder) { nameRequest = NameRequest.NewFolder },
                            MenuAction("New file", Icons.Filled.NoteAdd) { nameRequest = NameRequest.NewFile },
                            MenuAction("Import files", Icons.Filled.UploadFile) {
                                importLauncher.safeLaunchPicker(arrayOf("*/*"), context, "FileBrowser")
                            },
                            MenuAction("Refresh", Icons.Filled.Refresh) { viewModel.refresh() },
                            MenuAction(stringResource(R.string.filebrowser_copy_abs_path), Icons.Filled.ContentCopy) {
                                copyPathToClipboard(context, state.currentLinuxPath ?: state.currentPath)
                            },
                        ),
                    )
                    }
                },
            )
        },
        // [fork: files-m16] Rows cut or copied wait here until they are pasted.
        bottomBar = {
            clipboard?.let { clip ->
                PasteBar(clipboard = clip, onPaste = { viewModel.paste() }, onCancel = { viewModel.clearClipboard() })
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Breadcrumb bar
            BreadcrumbBar(
                pathComponents = state.pathComponents,
                onNavigate = { index -> viewModel.navigateToPathComponent(index) },
            )

            if (search.active) {
                FileSearchStatusRow(search = search, onToggleSubfolders = { viewModel.setSearchSubfolders(!search.subfolders) })
            }

            HorizontalDivider()

            // Content
            // [FIX-261116-B-Android] Pull to read the folder again. The empty
            // and loading states scroll too, or there would be nothing to pull.
            androidx.compose.material3.pulltorefresh.PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = { viewModel.refresh(byUser = true) },
                modifier = Modifier.fillMaxSize(),
            ) {
            when {
                search.filtering && shownItems.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
                        Text(
                            if (search.searching) "Searching" else "No file or folder matches",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                state.isLoading && !search.filtering -> {
                    Box(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                state.isEmpty && !search.filtering -> {
                    Box(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.Filled.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                stringResource(R.string.filebrowser_empty_folder),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(shownItems, key = { it.file.absolutePath }) { item ->
                            val relDir = if (search.filtering) search.relDirs[item.file.absolutePath].orEmpty() else ""
                            FileItemRow(
                                item = item,
                                // A search hit's own folder, so "Copy Absolute Path" is right for it.
                                currentLinuxPath = if (relDir.isEmpty()) state.currentLinuxPath else viewModel.displayLinuxDirOf(item),
                                location = SearchText.location(relDir),
                                extraActions = buildList {
                                    if (FileExporter.canSaveToDownloads) {
                                        add(MenuAction("Save to Downloads", Icons.Filled.Download) { saveToDownloads(listOf(item)) })
                                    }
                                    if (relDir.isNotEmpty()) {
                                        add(MenuAction("Show in folder", Icons.Filled.FolderOpen) { viewModel.showInFolder(item) })
                                    }
                                    add(MenuAction("Rename", Icons.Filled.DriveFileRenameOutline) { nameRequest = NameRequest.Rename(item) })
                                    add(MenuAction("Move to\u2026", Icons.AutoMirrored.Filled.DriveFileMove) { viewModel.cutOrCopy(listOf(item), move = true) })
                                    add(MenuAction("Copy to\u2026", Icons.Filled.FileCopy) { viewModel.cutOrCopy(listOf(item), move = false) })
                                    add(MenuAction("Details", Icons.Filled.Info) { viewModel.showDetails(item) })
                                },
                                selecting = selection.active,
                                selected = item.file.absolutePath in selection.keys,
                                onClick = {
                                    if (selection.active) {
                                        viewModel.toggleSelected(item)
                                    } else if (item.isDirectory) {
                                        viewModel.navigateTo(item)
                                    } else {
                                        onPreviewFile(item)
                                    }
                                },
                                // [fork: files-download] Long-press starts a
                                // selection; the row's menu is on its "More" button.
                                onLongClick = { viewModel.toggleSelected(item) },
                                onSelect = { viewModel.startSelection(item) },
                                onDownload = { startDownload(listOf(item)) },
                                onDelete = { requestDelete(item) },
                                onAddToHome = { source -> webAppSheetSource = source },
                            )
                            // [T-file-row-polish] The separator starts under the name.
                            HorizontalDivider(modifier = Modifier.padding(start = ROW_TEXT_START))
                        }
                    }
                }
            }
            }
        }
    }

    // Delete confirmation
    deleteTarget?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.filebrowser_delete_title, item.name)) },
            text = { Text(stringResource(R.string.filebrowser_delete_message)) },
            confirmButton = {
                MinisTextButton(onClick = {
                    viewModel.deleteItem(item)
                    deleteTarget = null
                }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    // [fork: files-download] "Zip or folder?", the bulk-delete confirmation and
    // the download's progress / result.
    downloadChoice?.let { request ->
        val roots = request.roots
        val modes = buildList {
            if (FileExporter.canSaveToDownloads) add(DownloadMode.DOWNLOADS)
            if (request.single != null) {
                add(DownloadMode.SAVE_AS)
            } else {
                add(DownloadMode.ZIP)
                add(DownloadMode.FOLDER)
            }
        }
        DownloadChoiceDialog(
            title = when {
                request.single != null -> "Download file"
                roots.size == 1 -> "Download folder"
                else -> "Download ${roots.size} items"
            },
            modes = modes,
            lastMode = viewModel.lastDownloadMode(),
            hasFolders = request.hasFolders,
            onPick = { mode ->
                downloadChoice = null
                viewModel.rememberDownloadMode(mode)
                when (mode) {
                    DownloadMode.DOWNLOADS -> viewModel.saveToDownloads(context.contentResolver, roots)
                    DownloadMode.SAVE_AS -> request.single?.let { saveAs(it) }
                    DownloadMode.ZIP -> {
                        viewModel.setPendingExport(PendingExport.Zip(roots))
                        val zipRequest = SaveDocumentRequest(
                            FileExporter.ZIP_MIME,
                            ExportNames.zipFileName(roots.map { it.name }, viewModel.currentFolderName()),
                        )
                        if (!saveDocumentLauncher.safeLaunchPicker(zipRequest, context, "FileBrowser")) viewModel.dropPendingExport()
                    }
                    DownloadMode.FOLDER -> {
                        viewModel.setPendingExport(PendingExport.Folder(roots))
                        if (!saveFolderLauncher.safeLaunchPicker(null, context, "FileBrowser")) viewModel.dropPendingExport()
                    }
                }
            },
            onDismiss = { downloadChoice = null },
        )
    }
    // [fork: files-m16] File operations: names, the counted delete, progress, details.
    nameRequest?.let { request ->
        FileNameDialog(
            request = request,
            onConfirm = { name ->
                nameRequest = null
                when (request) {
                    NameRequest.NewFolder -> viewModel.createEntry(name, folder = true)
                    NameRequest.NewFile -> viewModel.createEntry(name, folder = false)
                    is NameRequest.Rename -> viewModel.renameItem(request.item, name)
                }
            },
            onDismiss = { nameRequest = null },
        )
    }
    deletePreview?.let { preview ->
        DeleteConfirmDialog(
            preview = preview,
            onConfirm = { viewModel.confirmDelete() },
            onDismiss = { viewModel.dismissDelete() },
        )
    }
    opState?.let { op ->
        FileOpDialog(state = op, onCancel = { viewModel.cancelOp() }, onDismiss = { viewModel.dismissOp() })
    }
    details?.let { ui ->
        FileDetailsDialog(ui = ui, onDismiss = { viewModel.dismissDetails() })
    }
    // A zip made for sharing that came out whole goes straight to the share
    // sheet; one with exceptions shows its result first.
    val readyZip = (exportState as? FileExportUiState.Finished)
        ?.takeIf { it.result.clean }
        ?.shareZip
    LaunchedEffect(readyZip) {
        if (readyZip != null) {
            viewModel.dismissExport()
            FileExporter.shareZip(context, readyZip)
        }
    }
    exportState?.takeIf { readyZip == null }?.let { export ->
        FileExportDialog(
            state = export,
            onCancel = { viewModel.cancelExport() },
            onDismiss = { viewModel.dismissExport() },
            onShareZip = { zip ->
                viewModel.dismissExport()
                FileExporter.shareZip(context, zip)
            },
        )
    }

    // T-pwa-3: Add-to-Home-Screen sheet, hosted at screen scope so it
    // outlives the row that triggered it (rows scroll out of composition
    // and the menu dismisses before the sheet animates in).
    webAppSheetSource?.let { src ->
        com.openminis.app.webapp.AddToHomeSheet(
            source = src,
            onDismiss = { webAppSheetSource = null },
        )
    }

    // Error dialog
    (state.errorMessage ?: state.refusedMountPointName?.let {
        stringResource(R.string.filebrowser_delete_mount_point_refused, it)
    })?.let { msg ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissError() },
            title = { Text(stringResource(R.string.filebrowser_error_title)) },
            text = { Text(msg) },
            confirmButton = {
                MinisTextButton(onClick = { viewModel.dismissError() }) {
                    Text("OK")  // OK is locale-neutral
                }
            },
        )
    }
}

/** [fork: files-m16] What the download dialog was opened for. */
internal class DownloadRequest(
    val roots: List<ExportRoot>,
    /** Set when it is one plain file, which can also go through "Save as". */
    val single: FileItem?,
    val hasFolders: Boolean,
)

private fun copyPathToClipboard(context: android.content.Context, path: String) {
    val clip = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
        as android.content.ClipboardManager
    clip.setPrimaryClip(android.content.ClipData.newPlainText("path", path))
    android.widget.Toast.makeText(
        context,
        context.getString(R.string.filebrowser_copy_abs_path_toast),
        android.widget.Toast.LENGTH_SHORT,
    ).show()
}

/**
 * [#451] The path as a row of capsules, each at least 48 × 48 dp to tap (the
 * bare 12 sp labels were about 16 dp tall). The current folder is the last
 * capsule, highlighted and not clickable; the row scrolls to it whenever the
 * path changes, so a deep path shows where you are rather than its root.
 */
@Composable
private fun BreadcrumbBar(
    pathComponents: List<String>,
    onNavigate: (Int) -> Unit,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(pathComponents) {
        // maxValue belongs to the new path only once it has been laid out:
        // wait for that frame, then scroll to the end.
        withFrameNanos { }
        scrollState.animateScrollTo(scrollState.maxValue)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val slots = breadcrumbSlots(pathComponents.size)
        slots.forEachIndexed { slotIndex, slot ->
            when (slot) {
                is BreadcrumbSlot.Component -> BreadcrumbCapsule(
                    label = pathComponents[slot.index],
                    isCurrent = slot.index == pathComponents.lastIndex,
                    onClick = { onNavigate(slot.index) },
                )
                is BreadcrumbSlot.Collapsed -> CollapsedBreadcrumbCapsule(
                    hidden = slot.indices.map { it to pathComponents[it] },
                    onNavigate = onNavigate,
                )
            }
            if (slotIndex < slots.lastIndex) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** What one place in the path bar shows. */
internal sealed interface BreadcrumbSlot {
    /** A path component, by its index in the path. */
    data class Component(val index: Int) : BreadcrumbSlot

    /** The middle components, folded into one `···` capsule. */
    data class Collapsed(val indices: IntRange) : BreadcrumbSlot
}

/** Paths up to this deep show every component. */
internal const val BREADCRUMB_FULL_MAX = 4

/**
 * [path-ellipsis] A path deeper than [BREADCRUMB_FULL_MAX] keeps its root
 * (one tap back to the start), its parent and the current folder, and
 * folds everything between into a `···` capsule whose menu lists those
 * folders in order. Shallower paths show in full.
 */
internal fun breadcrumbSlots(count: Int): List<BreadcrumbSlot> {
    if (count <= BREADCRUMB_FULL_MAX) return List(count) { BreadcrumbSlot.Component(it) }
    return listOf(
        BreadcrumbSlot.Component(0),
        BreadcrumbSlot.Collapsed(1 until count - 2),
        BreadcrumbSlot.Component(count - 2),
        BreadcrumbSlot.Component(count - 1),
    )
}

/**
 * [path-ellipsis] The folded middle of a deep path: a `···` capsule with the
 * same 48 dp touch target as the others; its menu lists the hidden folders
 * root-side first, and picking one goes there.
 */
@Composable
private fun CollapsedBreadcrumbCapsule(
    hidden: List<Pair<Int, String>>,
    onNavigate: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val more = stringResource(R.string.filebrowser_more_action)
    Box {
        BreadcrumbCapsule(
            label = "···",
            isCurrent = false,
            onClick = { expanded = true },
            contentDescription = more,
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            hidden.forEach { (index, name) ->
                DropdownMenuItem(
                    text = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { MenuItemIcon(MenuSymbols.Folder) },
                    onClick = {
                        expanded = false
                        onNavigate(index)
                    },
                )
            }
        }
    }
}

/** One path component: a 48 dp touch target around a rounded capsule. */
@Composable
private fun BreadcrumbCapsule(
    label: String,
    isCurrent: Boolean,
    onClick: () -> Unit,
    /** Spoken instead of [label] (the `···` capsule). */
    contentDescription: String? = null,
) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .clip(shape)
            .then(
                if (isCurrent) Modifier.semantics { heading() }
                else Modifier.clickable(role = Role.Button, onClick = onClick),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
            color = if (isCurrent) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.primary
            },
            modifier = Modifier
                .then(
                    if (contentDescription != null) {
                        Modifier.semantics { this.contentDescription = contentDescription }
                    } else {
                        Modifier
                    },
                )
                .widthIn(max = 180.dp)
                .background(
                    if (isCurrent) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    shape,
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** [T-file-row-polish] Row geometry: padding + icon tile + gap = where the name starts. */
private val ROW_PADDING_H = 16.dp
private val ROW_TILE = 36.dp
private val ROW_TILE_GAP = 12.dp
private val ROW_TEXT_START = ROW_PADDING_H + ROW_TILE + ROW_TILE_GAP

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileItemRow(
    item: FileItem,
    currentLinuxPath: String?,
    location: String,
    extraActions: List<MenuAction>,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onAddToHome: (com.openminis.app.webapp.WebAppSource.HostFile) -> Unit,
) {
    // T-pwa-3: long-press menu for .html / .htm files whose host path
    // sits under a recognised PRoot bind mount (`/var/minis/shared` or
    // `/var/minis/mounts/<n>`). Computed lazily because the bindMounts
    // map can change while the screen is open (mount add/remove).
    val ext = item.file.extension.lowercase()
    val isHtml = !item.isDirectory && (ext == "html" || ext == "htm")
    // [T-file-row-polish] One menu state for the long-press and the row's
    // "More" button (iOS feeds .contextMenu and the More menu from one list).
    var menuExpanded by remember(item.file.absolutePath) { mutableStateOf(false) }
    val context = LocalContext.current
    // [T-android-file-context-copy-abs-path] The file's Linux (PRoot) absolute
    // path = current dir's linux path + name. Falls back to the host absolute
    // path when this browser isn't rooted under a bind mount (raw host view).
    val absolutePath = currentLinuxPath?.let { "${it.trimEnd('/')}/${item.name}" }
        ?: item.file.absolutePath

    // [fork: files-download] The row's menu, for the More button of a file or a folder.
    val rowMenu: @Composable () -> Unit = {
        FileRowMenu(
            expanded = menuExpanded,
            onDismiss = { menuExpanded = false },
            item = item,
            absolutePath = absolutePath,
            isHtml = isHtml,
            onSelect = onSelect,
            onDownload = onDownload,
            onDelete = onDelete,
            onAddToHome = onAddToHome,
            extraActions = extraActions,
        )
    }

    Box {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
                else Modifier,
            )
            .combinedClickable(
                onClick = onClick,
                // [fork: files-download] Long-press ticks the row (starting a
                // selection); the context menu stays on the "More" button.
                onLongClick = onLongClick,
            )
            .padding(start = ROW_PADDING_H, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIconTile(kind = FileIconKind.of(ext, item.isDirectory), isSymlink = item.isSymlink)

        Spacer(modifier = Modifier.width(ROW_TILE_GAP))

        // Name, then "size · date" (size omitted for folders, date when stat = 0).
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val mtime = item.formattedDate
            if (!item.isDirectory || mtime.isNotEmpty()) {
                val sizeText = if (item.isDirectory) "" else item.formattedSize(androidx.compose.ui.platform.LocalContext.current)
                val parts = buildList {
                    if (!item.isDirectory && sizeText.isNotEmpty()) add(sizeText)
                    if (mtime.isNotEmpty()) add(mtime)
                }
                Text(
                    text = parts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            // [fork: files-m16] A search hit says which subfolder it is in.
            if (location.isNotEmpty()) {
                Text(
                    text = location,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }

        if (selecting) {
            // [fork: files-download] While selecting, the row shows only its tick.
            Icon(
                if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                contentDescription = if (selected) "Selected" else "Not selected",
                modifier = Modifier.padding(end = 12.dp).size(24.dp),
                tint = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        } else if (item.isDirectory) {
            // [fork: files-download] Folders get the "More" button too: their
            // menu used to open on long-press, which now starts a selection.
            Box {
                RowActionButton(
                    icon = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.filebrowser_more_action),
                    onClick = { menuExpanded = true },
                )
                rowMenu()
            }
            // A softer chevron than the name's color (iOS: tertiary, semibold).
            // The chevron sits in the same 44 dp slot as a file row's Share
            // button, so the "More" buttons line up down the whole list.
            Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
            }
        } else {
            // [T-file-row-polish] "More" (the long-press actions) and Export:
            // 32 dp circles in 44 dp touch targets.
            Box {
                RowActionButton(
                    icon = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.filebrowser_more_action),
                    onClick = { menuExpanded = true },
                )
                rowMenu()
            }
            RowActionButton(
                icon = Icons.Filled.Share,
                contentDescription = stringResource(R.string.filepreview_share),
                onClick = { shareFile(context, item) },
            )
        }
    }
    } // anchoring Box
}

/**
 * [T-file-row-polish] The type's glyph on a rounded tile of its color at 15 %
 * (the sidebar's group-icon look, iOS `FileItemRow`). A symlink gets a small
 * orange badge on the tile's corner.
 */
@Composable
private fun FileIconTile(kind: FileIconKind, isSymlink: Boolean) {
    val tint = kind.tint()
    Box(modifier = Modifier.size(ROW_TILE)) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(RoundedCornerShape(8.dp))
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(kind.icon(), contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
        }
        if (isSymlink) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 3.dp, y = 3.dp)
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(SYMLINK_BADGE)
                    .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(9.dp), tint = Color.White)
            }
        }
    }
}

/** A 32 dp round button on a light fill, in a 44 dp touch target. */
@Composable
private fun RowActionButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The file's actions - the long-press menu and the More button show this one
 * list (iOS `FileBrowserRow.actions`): Copy Absolute Path, Add to Home Screen
 * (HTML, still hidden), Delete (files only, in the error color).
 */
@Composable
private fun FileRowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    item: FileItem,
    absolutePath: String,
    isHtml: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onAddToHome: (com.openminis.app.webapp.WebAppSource.HostFile) -> Unit,
    extraActions: List<MenuAction>,
) {
    val context = LocalContext.current
    com.openminis.app.ui.components.MinisMenu(expanded = expanded, onDismissRequest = onDismiss) {
        // [fork: files-download] Save to the phone; start a selection from this row.
        DropdownMenuItem(
            text = { Text("Download") },
            leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
            onClick = {
                onDismiss()
                onDownload()
            },
        )
        DropdownMenuItem(
            text = { Text("Select") },
            leadingIcon = { Icon(Icons.Filled.Checklist, contentDescription = null) },
            onClick = {
                onDismiss()
                onSelect()
            },
        )
        // [fork: files-m16] Save to Downloads, rename, move, copy, details.
        MenuActionItems(extraActions, onDismiss)
        DropdownMenuItem(
            text = { Text(stringResource(R.string.filebrowser_copy_abs_path)) },
            leadingIcon = { MenuItemIcon(MenuSymbols.ContentCopy) },
            onClick = {
                onDismiss()
                val clip = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clip.setPrimaryClip(android.content.ClipData.newPlainText("path", absolutePath))
                // Android 13+ shows its own clipboard confirmation chip;
                // add a Toast for < 13 and as explicit feedback.
                android.widget.Toast.makeText(
                    context,
                    context.getString(R.string.filebrowser_copy_abs_path_toast),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            },
        )
        // TODO(webapp-hidden): WebApp / "Add to Home Screen" item temporarily
        // hidden — feature not yet validated/complete. Re-enable by removing
        // `false &&` from the guard below.
        if (false && isHtml) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.webapp_add_to_home)) },
                leadingIcon = { MenuItemIcon(MenuSymbols.AppShortcut) },
                onClick = {
                    onDismiss()
                    val triple = com.openminis.app.webapp.WebAppPathResolver.inferScope(item.file)
                    if (triple != null) {
                        val (scope, ctx, linuxPath) = triple
                        onAddToHome(
                            com.openminis.app.webapp.WebAppSource.HostFile(
                                file = item.file,
                                fileName = item.name,
                                pathScope = scope,
                                scopeContext = ctx,
                                linuxPath = linuxPath,
                            ),
                        )
                    }
                },
            )
        }
        // [fork: files-m16] Folders can be deleted as well (behind a counted confirmation).
        run {
            val danger = MaterialTheme.colorScheme.error
            DropdownMenuItem(
                text = { Text(stringResource(R.string.delete), color = danger) },
                leadingIcon = { MenuItemIcon(MenuSymbols.Delete, tint = danger) },
                onClick = {
                    onDismiss()
                    onDelete()
                },
            )
        }
    }
}

/** iOS's symlink badge: a small orange circle on the tile. */
private val SYMLINK_BADGE = Color(0xFFFF9800)

/**
 * [T-file-row-polish] What a row's icon tile shows, by extension (any case);
 * folders win. The extension lists are iOS `FileIconKind` (0340fd920), plus
 * doc / docx with the text documents.
 */
internal enum class FileIconKind {
    FOLDER, CODE, SHELL, IMAGE, AUDIO, VIDEO, TEXT, PDF, ARCHIVE, OTHER;

    companion object {
        fun of(extension: String, isDirectory: Boolean): FileIconKind {
            if (isDirectory) return FOLDER
            return when (extension.lowercase()) {
                "swift", "py", "js", "mjs", "ts", "tsx", "jsx", "c", "cc", "cpp", "h", "hpp", "m", "mm",
                "go", "rs", "java", "kt", "rb", "php", "lua", "html", "htm", "css",
                "json", "xml", "yaml", "yml", "toml" -> CODE
                "sh", "bash", "zsh", "fish" -> SHELL
                "png", "jpg", "jpeg", "gif", "bmp", "svg", "webp", "heic", "tiff", "ico" -> IMAGE
                "mp3", "wav", "aac", "flac", "m4a", "ogg", "opus" -> AUDIO
                "mp4", "mov", "avi", "mkv", "webm", "m4v" -> VIDEO
                "txt", "md", "markdown", "log", "csv", "rtf", "doc", "docx" -> TEXT
                "pdf" -> PDF
                "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "zst" -> ARCHIVE
                else -> OTHER
            }
        }
    }
}

private fun FileIconKind.icon(): ImageVector = when (this) {
    FileIconKind.FOLDER -> Icons.Filled.Folder
    FileIconKind.CODE -> Icons.Filled.Code
    FileIconKind.SHELL -> Icons.Filled.Terminal
    FileIconKind.IMAGE -> Icons.Filled.Image
    FileIconKind.AUDIO -> Icons.Filled.MusicNote
    FileIconKind.VIDEO -> Icons.Filled.Movie
    FileIconKind.TEXT -> Icons.Filled.Description
    FileIconKind.PDF -> Icons.Filled.PictureAsPdf
    FileIconKind.ARCHIVE -> Icons.Filled.FolderZip
    FileIconKind.OTHER -> Icons.AutoMirrored.Filled.InsertDriveFile
}

/** Folders take the app accent; files a fixed color per type (iOS tints). */
@Composable
private fun FileIconKind.tint(): Color = when (this) {
    FileIconKind.FOLDER -> MaterialTheme.colorScheme.primary
    FileIconKind.CODE -> Color(0xFF9C27B0)
    FileIconKind.SHELL -> Color(0xFF4CAF50)
    FileIconKind.IMAGE -> Color(0xFFFF9800)
    FileIconKind.AUDIO -> Color(0xFFE91E63)
    FileIconKind.VIDEO -> Color(0xFFF44336)
    FileIconKind.TEXT, FileIconKind.PDF -> Color(0xFF2196F3)
    FileIconKind.ARCHIVE -> Color(0xFF795548)
    FileIconKind.OTHER -> Color(0xFF757575)
}

@Composable
private fun MoreMenu(
    sortKey: FileSortKey,
    ascending: Boolean,
    foldersFirst: Boolean,
    showHidden: Boolean,
    onSelectKey: (FileSortKey) -> Unit,
    onToggleDirection: () -> Unit,
    onToggleFoldersFirst: () -> Unit,
    onToggleShowHidden: () -> Unit,
    onSelect: () -> Unit,
    onDownloadFolder: () -> Unit,
    extra: List<MenuAction>,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.filebrowser_more_action))
        }
        com.openminis.app.ui.components.MinisMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            // [fork: files-download] Start a selection; download the folder shown.
            DropdownMenuItem(
                text = { Text("Select") },
                leadingIcon = { Icon(Icons.Filled.Checklist, contentDescription = null) },
                onClick = {
                    expanded = false
                    onSelect()
                },
            )
            DropdownMenuItem(
                text = { Text("Download this folder") },
                leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                onClick = {
                    expanded = false
                    onDownloadFolder()
                },
            )
            // [fork: files-m16] New folder / file, import, refresh, copy path.
            MenuActionItems(extra) { expanded = false }
            HorizontalDivider()
            // Display options — sort key choices first so the most
            // frequent toggle (sort) is the closest tap.
            for (key in FileSortKey.entries) {
                DropdownMenuItem(
                    text = { Text(stringResource(when (key) {
                        FileSortKey.NAME -> R.string.filebrowser_sort_name
                        FileSortKey.MODIFIED -> R.string.filebrowser_sort_modified
                        FileSortKey.SIZE -> R.string.filebrowser_sort_size
                        FileSortKey.KIND -> R.string.filebrowser_sort_kind
                    })) },
                    leadingIcon = {
                        if (key == sortKey) {
                            MenuItemIcon(MenuSymbols.Check)
                        } else {
                            Spacer(modifier = Modifier.size(MenuItemIconSize))
                        }
                    },
                    onClick = {
                        onSelectKey(key)
                        expanded = false
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(if (ascending) R.string.filebrowser_sort_ascending else R.string.filebrowser_sort_descending)) },
                leadingIcon = {
                    MenuItemIcon(if (ascending) MenuSymbols.ArrowUpward else MenuSymbols.ArrowDownward)
                },
                onClick = {
                    onToggleDirection()
                    expanded = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.filebrowser_sort_folders_first)) },
                leadingIcon = {
                    if (foldersFirst) {
                        MenuItemIcon(MenuSymbols.Check)
                    } else {
                        Spacer(modifier = Modifier.size(MenuItemIconSize))
                    }
                },
                onClick = {
                    onToggleFoldersFirst()
                    expanded = false
                },
            )
            DropdownMenuItem(
                text = {
                    Text(stringResource(
                        if (showHidden) R.string.filebrowser_hide_hidden
                        else R.string.filebrowser_show_hidden
                    ))
                },
                leadingIcon = {
                    MenuItemIcon(if (showHidden) MenuSymbols.VisibilityOff else MenuSymbols.Visibility)
                },
                onClick = {
                    onToggleShowHidden()
                    expanded = false
                },
            )
        }
    }
}

