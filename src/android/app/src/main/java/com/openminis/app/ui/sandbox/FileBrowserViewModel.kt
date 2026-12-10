package com.openminis.app.ui.sandbox

import android.text.format.Formatter
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Mirrors iOS FileSortKey. */
enum class FileSortKey { NAME, MODIFIED, SIZE, KIND }

/**
 * File item model — corresponds to iOS FileItem.
 */
@Immutable
data class FileItem(
    val file: File,
    val name: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val size: Long,
    /** lastModified() in epoch ms, 0 when unavailable. */
    val modifiedMs: Long = 0L,
) {
    val iconRes: String
        get() {
            if (isDirectory) return "folder"
            val ext = file.extension.lowercase()
            return when (ext) {
                "txt", "md", "json", "xml", "yaml", "yml", "conf", "cfg", "ini",
                "log", "csv" -> "text"

                "sh", "bash", "zsh", "fish" -> "terminal"
                "py", "js", "ts", "kt", "java", "c", "cpp", "h", "m", "swift",
                "rs", "go", "rb", "php", "lua", "pl" -> "code"

                "png", "jpg", "jpeg", "gif", "bmp", "svg", "webp", "ico" -> "image"
                "mp3", "wav", "aac", "flac", "ogg", "m4a" -> "audio"
                "mp4", "mov", "avi", "mkv", "webm" -> "video"
                "zip", "tar", "gz", "bz2", "xz", "7z", "rar" -> "archive"
                "pdf" -> "pdf"
                "apk", "deb", "rpm" -> "package"
                "db", "sqlite", "sqlite3" -> "database"
                "so", "dylib", "a" -> "library"
                else -> "file"
            }
        }

    val formattedSize: String
        get() = Formatter.formatFileSize(null, size)

    /** Whether this file can be previewed inline (text, image, etc.) */
    val isPreviewable: Boolean
        get() = isTextFile || isImageFile

    val isTextFile: Boolean
        get() {
            val ext = file.extension.lowercase()
            return ext in setOf(
                "txt", "md", "json", "xml", "yaml", "yml", "conf", "cfg", "ini",
                "log", "csv", "sh", "bash", "zsh", "fish",
                "py", "js", "ts", "kt", "java", "c", "cpp", "h", "m", "swift",
                "rs", "go", "rb", "php", "lua", "pl", "html", "css", "scss",
                "toml", "env", "gitignore", "dockerfile", "makefile",
            ) || ext.isEmpty() // extensionless files treated as text
        }

    val isImageFile: Boolean
        get() {
            val ext = file.extension.lowercase()
            return ext in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "ico")
        }

    val isMarkdownFile: Boolean
        get() = file.extension.lowercase() in setOf("md", "markdown", "mdown", "mkd")

    val isHtmlFile: Boolean
        get() = file.extension.lowercase() in setOf("html", "htm", "xhtml")

    val isAudioFile: Boolean
        get() = file.extension.lowercase() in setOf("mp3", "wav", "aac", "flac", "ogg", "m4a")

    val isVideoFile: Boolean
        get() = file.extension.lowercase() in setOf("mp4", "mov", "avi", "mkv", "webm")

    val isPdfFile: Boolean
        get() = file.extension.lowercase() == "pdf"

    // T144 — file-type flags driving FilePreviewScreen renderers.
    val isCsvFile: Boolean
        get() = file.extension.lowercase() in setOf("csv", "tsv")

    val isJsonFile: Boolean
        get() = file.extension.lowercase() == "json"

    /**
     * [T-android-apk-preview] An APK is technically a ZIP, but listing its 282
     * internal entries answers a question nobody asked. What someone who taps
     * an APK wants is the package it represents — and a way to install or
     * hand it to another app. Checked BEFORE [isArchiveFile] at the call site.
     */
    val isApkFile: Boolean
        get() = file.extension.lowercase() in setOf("apk", "apks", "xapk")

    val isArchiveFile: Boolean
        get() = file.extension.lowercase() in setOf("zip", "jar", "apk", "aar")

    val isOfficeFile: Boolean
        get() = file.extension.lowercase() in setOf(
            "xlsx", "xls", "docx", "doc", "pptx", "ppt", "odt", "ods", "odp",
        )

    /** Mirrors iOS FileItem.formattedDate: today=time, yesterday="Yesterday", <7d=weekday, else short date. */
    val formattedDate: String
        get() {
            if (modifiedMs <= 0L) return ""
            val date = Date(modifiedMs)
            val now = Calendar.getInstance()
            val then = Calendar.getInstance().apply { time = date }
            val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
            if (sameDay) return timeFormatter.format(date)
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            val isYesterday = yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
                yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
            if (isYesterday) return "Yesterday"
            val daysAgo = (now.timeInMillis - then.timeInMillis) / (24L * 60 * 60 * 1000)
            if (daysAgo in 0..6) return weekdayFormatter.format(date)
            return shortDateFormatter.format(date)
        }

    companion object {
        private val timeFormatter = SimpleDateFormat("h:mm a", Locale.getDefault())
        private val weekdayFormatter = SimpleDateFormat("EEEE", Locale.getDefault())
        private val shortDateFormatter = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())

        fun from(file: File): FileItem? {
            if (!file.exists()) return null
            val isSymlink = Files.isSymbolicLink(file.toPath())
            val resolved = if (isSymlink) {
                try {
                    Files.readSymbolicLink(file.toPath()).toFile().let { target ->
                        if (target.isAbsolute) target else File(file.parentFile, target.path)
                    }
                } catch (_: Exception) {
                    file
                }
            } else file

            return FileItem(
                file = file,
                name = file.name,
                isDirectory = resolved.isDirectory,
                isSymlink = isSymlink,
                size = if (resolved.isDirectory) 0L else resolved.length(),
                modifiedMs = resolved.lastModified(),
            )
        }
    }
}

/** [fork: files-download] Multi-select in the file list; [keys] are `File.absolutePath`s. */
data class FileSelectionState(
    val active: Boolean = false,
    val keys: Set<String> = emptySet(),
)

/** [fork: files-download] A download waiting for the user to pick where it goes. */
internal sealed interface PendingExport {
    data class SingleFile(val file: File, val name: String) : PendingExport
    data class Zip(val roots: List<ExportRoot>) : PendingExport
    data class Folder(val roots: List<ExportRoot>) : PendingExport
}

/** [fork: files-download] What the download dialog shows. */
internal sealed interface FileExportUiState {
    /** Listing what the download contains. */
    data class Preparing(val kind: ExportKind, val cancelling: Boolean = false) : FileExportUiState

    data class Running(
        val kind: ExportKind,
        val progress: ExportProgress,
        val current: String,
        val cancelling: Boolean = false,
    ) : FileExportUiState

    /** [shareZip] is the zip to hand to the share sheet, when that was the point. */
    data class Finished(val result: ExportResult, val shareZip: File? = null) : FileExportUiState
}

data class FileBrowserUiState(
    val items: List<FileItem> = emptyList(),
    val pathComponents: List<String> = emptyList(),
    val isLoading: Boolean = false,
    val isEmpty: Boolean = false,
    val canGoBack: Boolean = false,
    val currentPath: String = "",
    val errorMessage: String? = null,
    val sortKey: FileSortKey = FileSortKey.NAME,
    val sortAscending: Boolean = true,
    val foldersFirst: Boolean = true,
    /**
     * Show files whose name starts with `.` (Unix dotfiles). Off by
     * default so the listing matches typical `ls` behaviour. Persisted
     * across app launches via SharedPreferences (see
     * [FileBrowserViewModel.PREFS_NAME]). T-hidden-files a3e7f1d0.
     */
    val showHidden: Boolean = false,
    /**
     * [T-android-file-context-copy-abs-path] Linux-side (PRoot) absolute path
     * of the directory currently shown, e.g. "/var/minis/workspace/foo". Null
     * when this browser isn't rooted under a Linux bind mount (a raw host-path
     * browser). The file context menu's "Copy Absolute Path" joins this with
     * the item name so the user copies the path the agent / shell sees
     * (/var/minis/…), not the opaque Android host path.
     */
    val currentLinuxPath: String? = null,
    /**
     * [T-filebrowser-delete-symlink-target] Name of a row whose delete was
     * refused because PRoot binds a folder there; the screen explains it.
     */
    val refusedMountPointName: String? = null,
)

class FileBrowserViewModel(
    private val rootPath: File,
    initialPath: File? = null,
    private val rootLabel: String = rootPath.name,
    // linuxRootPath: when set, directory listings route through PRootKernel
    // bind mounts so subdirs like /var/minis/{skills,memory,shared} list their
    // real content (filesDir/minis-global/*) instead of the empty placeholder
    // dirs shipped inside the Alpine rootfs tarball.
    private val linuxRootPath: String? = null,
    // T147: when set together with [appContext], `/var/minis/{attachments,
    // workspace,offloads,browser}` resolves against THIS session's per-session
    // host dir (filesDir/minis-sessions/<sessionId>/<subdir>) instead of
    // PRootKernel's last-writer-wins global bindMounts map. Lets the Chat
    // Files browser show files generated by the agent in this session even
    // when another session was the most recent shell to boot.
    private val sessionId: String? = null,
    private val appContext: android.content.Context? = null,
    // [T-android-copy-abs-path-fullpath] Linux (PRoot) path of [rootPath] used
    // ONLY to compute the "Copy Absolute Path" value, decoupled from
    // [linuxRootPath] (which also re-routes directory listings). The session
    // storage browser roots its host listing directly at the per-session dir
    // (filesDir/minis-sessions/<sid>) — that listing already resolves correctly
    // host-side, so we must NOT route it through the PRoot resolver (which would
    // redirect /var/minis to the global/empty placeholder dir). Instead this
    // prefix just lets the copy menu emit /var/minis/workspace/foo.py instead of
    // the opaque /data/user/0/.../minis-sessions/<sid>/workspace/foo.py host
    // path. When null, [linuxRootPath] (if any) drives the copy path as before.
    private val displayLinuxPrefix: String? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(FileBrowserUiState())
    val uiState: StateFlow<FileBrowserUiState> = _uiState.asStateFlow()

    // [fork: files-download] Selection, and the one download that can run at a time.
    private val _selection = MutableStateFlow(FileSelectionState())
    val selection: StateFlow<FileSelectionState> = _selection.asStateFlow()

    private val _exportState = MutableStateFlow<FileExportUiState?>(null)
    internal val exportState: StateFlow<FileExportUiState?> = _exportState.asStateFlow()

    private var pendingExport: PendingExport? = null
    private var exportJob: Job? = null

    @Volatile
    private var exportCancelled = false

    @Volatile
    private var lastProgressNanos = 0L

    /** Cached unsorted listing so re-sort doesn't need to re-stat the dir. */
    private var rawItems: List<FileItem> = emptyList()

    /** Path relative to [rootPath] (e.g. "skills/skill-creator"); empty = at root. */
    private var relativePath: String = initialPath?.let { init ->
        if (init.absolutePath.startsWith(rootPath.absolutePath)) {
            init.absolutePath.removePrefix(rootPath.absolutePath).trim('/')
        } else ""
    }.orEmpty()

    /**
     * T145: snapshot of [relativePath] at construction time — the
     * directory the screen was opened at. Back navigation stops here
     * (and `goBack()` returns false to signal the caller to pop the
     * screen) instead of crawling further up toward [rootPath]. Mirrors
     * iOS FileBrowserView's behaviour where the initial directory is
     * the effective root for the back-stack of this screen.
     */
    private val initialRelativePath: String = relativePath

    /** Current resolved host-side File (accounts for PRoot bind mounts). */
    private val currentHostPath: File
        get() = resolveCurrentHostPath()

    private fun resolveCurrentHostPath(): File {
        val linuxRoot = linuxRootPath
        if (linuxRoot != null) {
            val linuxPath = if (relativePath.isEmpty()) linuxRoot
                            else "${linuxRoot.trimEnd('/')}/$relativePath"
            // T147: prefer the session-scoped resolver when we know which
            // session's view we're rendering — global bindMounts is
            // last-writer-wins and points at whichever session's PRoot
            // booted most recently.
            val sid = sessionId
            val ctx = appContext
            if (sid != null && ctx != null) {
                com.openminis.app.sandbox.PRootKernel
                    .resolveSessionHostPath(sid, linuxPath, ctx)
                    ?.let { return it }
            }
            com.openminis.app.sandbox.PRootKernel.resolveHostPath(linuxPath)?.let { return it }
        }
        return if (relativePath.isEmpty()) rootPath else File(rootPath, relativePath)
    }

    init {
        // Restore persisted showHidden preference (T-hidden-files
        // a3e7f1d0). Persisted lazily via SharedPreferences when the user
        // toggles the menu item; if [appContext] is null (e.g. test
        // harness) we fall back to the default false.
        val persisted = appContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.getBoolean(PREF_KEY_SHOW_HIDDEN, false)
            ?: false
        if (persisted) {
            _uiState.value = _uiState.value.copy(showHidden = true)
        }
        updatePathComponents()
        loadItems()
    }

    /**
     * Toggle the "show hidden files" preference and re-load the current
     * directory listing so newly-included / newly-excluded dotfiles
     * surface immediately. Persisted via SharedPreferences so the choice
     * sticks across app restarts. T-hidden-files a3e7f1d0.
     */
    fun setShowHidden(value: Boolean) {
        if (_uiState.value.showHidden == value) return
        _uiState.value = _uiState.value.copy(showHidden = value)
        appContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(PREF_KEY_SHOW_HIDDEN, value)
            ?.apply()
        loadItems()
    }

    fun navigateTo(item: FileItem) {
        if (!item.isDirectory) return
        clearSelection()
        relativePath = if (relativePath.isEmpty()) item.name else "$relativePath/${item.name}"
        updatePathComponents()
        loadItems()
    }

    /**
     * T145: pop one directory level. Returns `true` when the navigation
     * was consumed in-place (the screen stays open), `false` when we're
     * already at the initial entry directory — caller should treat this
     * as "exit the screen" (popBackStack).
     *
     * Without the floor at [initialRelativePath] the user would crawl
     * up past the directory they entered (e.g. into `/var/`, `/`),
     * which makes Chat Files feel like a generic file manager rather
     * than a session-scoped browser.
     */
    fun goBack(): Boolean {
        if (relativePath == initialRelativePath) return false
        clearSelection()
        // We're somewhere below the initial dir. Pop one segment, but
        // don't pop past the initial dir even if the user navigated
        // sideways (e.g. via breadcrumb tap to a deeper sibling) —
        // clamp the resulting path to start with initialRelativePath.
        val parent = relativePath.substringBeforeLast('/', "")
        val initial = initialRelativePath
        relativePath = when {
            initial.isEmpty() -> parent
            parent.isEmpty() -> initial
            parent == initial || parent.startsWith("$initial/") -> parent
            else -> initial
        }
        updatePathComponents()
        loadItems()
        return true
    }

    fun navigateToPathComponent(index: Int) {
        clearSelection()
        val components = _uiState.value.pathComponents
        val candidate = if (index <= 0) "" else {
            components.drop(1).take(index).joinToString("/")
        }
        // T145: clamp breadcrumb taps to the initial entry directory
        // so the user can't escape "above" Chat Files via the path bar
        // either. Anything that would resolve above the entry dir snaps
        // back to it.
        val initial = initialRelativePath
        relativePath = when {
            initial.isEmpty() -> candidate
            candidate == initial || candidate.startsWith("$initial/") -> candidate
            else -> initial
        }
        updatePathComponents()
        loadItems()
    }

    fun deleteItem(item: FileItem) {
        // [T-filebrowser-delete-symlink-target] A link to a folder used to be
        // deleteRecursively()'d, which follows links and so deleted the
        // folder's contents. A link now loses only the link, a folder never
        // follows the links inside it, and PRoot's bind targets are refused.
        val action = FileBrowserDeletePolicy.action(
            linuxPath = FileBrowserDeletePolicy.rowLinuxPath(_uiState.value.currentLinuxPath, item.name),
            isSymlink = Files.isSymbolicLink(item.file.toPath()),
        )
        if (action == FileBrowserDeletePolicy.Action.REFUSE_MOUNT_POINT) {
            _uiState.value = _uiState.value.copy(refusedMountPointName = item.name)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                FileBrowserDeletePolicy.delete(item.file, action)
                loadItems()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(errorMessage = e.message)
            }
        }
    }

    fun dismissError() {
        _uiState.value = _uiState.value.copy(errorMessage = null, refusedMountPointName = null)
    }

    fun setSort(
        key: FileSortKey = _uiState.value.sortKey,
        ascending: Boolean = _uiState.value.sortAscending,
        foldersFirst: Boolean = _uiState.value.foldersFirst,
    ) {
        val newState = _uiState.value.copy(
            sortKey = key,
            sortAscending = ascending,
            foldersFirst = foldersFirst,
        )
        val sorted = applySort(rawItems, newState)
        _uiState.value = newState.copy(items = sorted, isEmpty = sorted.isEmpty())
    }

    private fun applySort(
        items: List<FileItem>,
        state: FileBrowserUiState,
    ): List<FileItem> {
        val nameAsc = Comparator<FileItem> { a, b ->
            a.name.compareTo(b.name, ignoreCase = true)
        }
        val keyComparator: Comparator<FileItem> = when (state.sortKey) {
            FileSortKey.NAME -> nameAsc
            FileSortKey.MODIFIED -> Comparator { a, b ->
                val cmp = a.modifiedMs.compareTo(b.modifiedMs)
                if (cmp != 0) cmp else nameAsc.compare(a, b)
            }
            FileSortKey.SIZE -> Comparator { a, b ->
                val cmp = a.size.compareTo(b.size)
                if (cmp != 0) cmp else nameAsc.compare(a, b)
            }
            FileSortKey.KIND -> Comparator { a, b ->
                val ea = if (a.isDirectory) "" else a.file.extension.lowercase()
                val eb = if (b.isDirectory) "" else b.file.extension.lowercase()
                val cmp = ea.compareTo(eb)
                if (cmp != 0) cmp else nameAsc.compare(a, b)
            }
        }
        val directional = if (state.sortAscending) keyComparator else keyComparator.reversed()
        val final: Comparator<FileItem> = if (state.foldersFirst) {
            // Directories first regardless of sort direction.
            Comparator<FileItem> { a, b ->
                when {
                    a.isDirectory && !b.isDirectory -> -1
                    !a.isDirectory && b.isDirectory -> 1
                    else -> 0
                }
            }.then(directional)
        } else {
            directional
        }
        return items.sortedWith(final)
    }

    // ------------------------------------------------------------------
    // [fork: files-download] Selection, bulk delete, download.
    // ------------------------------------------------------------------

    /** Enter selection mode, with [item] ticked when given. */
    fun startSelection(item: FileItem? = null) {
        val keys = _selection.value.keys
        _selection.value = FileSelectionState(
            active = true,
            keys = if (item == null) keys else keys + item.file.absolutePath,
        )
    }

    fun toggleSelected(item: FileItem) {
        val current = _selection.value
        _selection.value = current.copy(
            active = true,
            keys = FileSelection.toggle(current.keys, item.file.absolutePath),
        )
    }

    /** Select every listed row, or none when all are selected already. */
    fun toggleSelectAll() {
        val current = _selection.value
        val visible = _uiState.value.items.map { it.file.absolutePath }
        _selection.value = current.copy(active = true, keys = FileSelection.toggleAll(current.keys, visible))
    }

    fun clearSelection() {
        if (_selection.value.active || _selection.value.keys.isNotEmpty()) {
            _selection.value = FileSelectionState()
        }
    }

    /** The selected rows, in list order. */
    fun selectedItems(): List<FileItem> {
        val keys = _selection.value.keys
        if (keys.isEmpty()) return emptyList()
        return _uiState.value.items.filter { it.file.absolutePath in keys }
    }

    /**
     * Delete the selected FILES (and links, as links). Folders are left alone:
     * this screen has never offered to delete a folder, and a folder in the
     * Linux view can hold the placeholders PRoot binds over. Mount points and
     * anything inside a read-only mounted folder are kept and named.
     */
    fun deleteItems(items: List<FileItem>) {
        val dirLinuxPath = _uiState.value.currentLinuxPath
        val targets = items.filter { !it.isDirectory }
        clearSelection()
        if (targets.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val kept = ArrayList<String>()
            val failed = ArrayList<String>()
            for (item in targets) {
                val linuxPath = FileBrowserDeletePolicy.rowLinuxPath(dirLinuxPath, item.name)
                val action = FileBrowserDeletePolicy.action(
                    linuxPath = linuxPath,
                    isSymlink = Files.isSymbolicLink(item.file.toPath()),
                )
                if (action == FileBrowserDeletePolicy.Action.REFUSE_MOUNT_POINT || isInReadOnlyMount(linuxPath)) {
                    kept.add(item.name)
                    continue
                }
                val ok = try {
                    FileBrowserDeletePolicy.delete(item.file, action)
                } catch (_: Exception) {
                    false
                }
                if (!ok) failed.add(item.name)
            }
            loadItems()
            ExportText.deleteProblems(kept, failed)?.let { msg ->
                _uiState.value = _uiState.value.copy(errorMessage = msg)
            }
        }
    }

    private fun isInReadOnlyMount(linuxPath: String?): Boolean {
        if (linuxPath == null) return false
        return try {
            com.openminis.app.sandbox.PRootKernel.isLinuxPathUnderReadOnlyMount(linuxPath)
        } catch (_: Throwable) {
            false
        }
    }

    /** Linux path of the folder shown, when listings go through PRoot's binds. */
    private fun listedLinuxDir(): String? {
        val linuxRoot = linuxRootPath ?: return null
        return if (relativePath.isEmpty()) linuxRoot else "${linuxRoot.trimEnd('/')}/$relativePath"
    }

    /** The same Linux-path -> host-folder lookup [resolveCurrentHostPath] does. */
    private fun bindResolver(): ((String) -> File?)? {
        if (linuxRootPath == null) return null
        val sid = sessionId
        val ctx = appContext
        return { linuxPath ->
            val bySession = if (sid != null && ctx != null) {
                com.openminis.app.sandbox.PRootKernel.resolveSessionHostPath(sid, linuxPath, ctx)
            } else {
                null
            }
            bySession ?: com.openminis.app.sandbox.PRootKernel.resolveHostPath(linuxPath)
        }
    }

    /** [items] as download roots, each with its Linux path when the listing has one. */
    internal fun exportRoots(items: List<FileItem>): List<ExportRoot> {
        val dir = listedLinuxDir()
        return items.map { item ->
            ExportRoot(
                name = item.name,
                file = item.file,
                linuxPath = dir?.let { "${it.trimEnd('/')}/${item.name}" },
            )
        }
    }

    /** The folder being shown, as one download root. */
    internal fun currentFolderRoot(): ExportRoot {
        val label = _uiState.value.pathComponents.lastOrNull().orEmpty().trim('/', ' ')
        return ExportRoot(
            name = if (label.isEmpty()) "files" else label,
            file = currentHostPath,
            linuxPath = listedLinuxDir(),
        )
    }

    /** Name of the folder shown, for a zip of several items. */
    internal fun currentFolderName(): String = _uiState.value.pathComponents.lastOrNull().orEmpty()

    /** Remember what to download while the system picker is open. */
    internal fun setPendingExport(request: PendingExport) {
        pendingExport = request
    }

    internal fun dropPendingExport() {
        pendingExport = null
    }

    /**
     * The picker came back. [uri] is the created document ("Save as") or the
     * chosen folder ([isTree]); null means the user backed out.
     */
    internal fun onExportDestination(resolver: android.content.ContentResolver, uri: android.net.Uri?, isTree: Boolean) {
        val request = pendingExport
        pendingExport = null
        if (uri == null) return
        if (request == null || exportJob?.isActive == true) {
            // Nothing to write into it (the process was restarted while the
            // picker was open): do not leave an empty document behind.
            if (!isTree) viewModelScope.launch(Dispatchers.IO) { FileExporter.discard(resolver, uri) }
            return
        }
        val kind = when (request) {
            is PendingExport.SingleFile -> ExportKind.FILE
            is PendingExport.Zip -> ExportKind.ZIP
            is PendingExport.Folder -> ExportKind.FOLDER
        }
        startExportJob(kind) {
            when (request) {
                is PendingExport.SingleFile ->
                    FileExporter.saveFile(resolver, request.file, uri, { exportCancelled }, progressSink(kind))
                is PendingExport.Zip -> {
                    val plan = try {
                        FileExportPlanner.plan(request.roots, bindResolver()) { exportCancelled }
                    } catch (e: ExportCancelledException) {
                        null
                    }
                    if (plan == null) {
                        ExportResult(kind, cancelled = true, leftover = !FileExporter.discard(resolver, uri))
                    } else {
                        FileExporter.saveZip(resolver, plan, uri, { exportCancelled }, progressSink(kind))
                    }
                }
                is PendingExport.Folder -> {
                    val plan = try {
                        FileExportPlanner.plan(request.roots, bindResolver()) { exportCancelled }
                    } catch (e: ExportCancelledException) {
                        null
                    }
                    if (plan == null) {
                        ExportResult(kind, cancelled = true)
                    } else {
                        FileExporter.saveTree(resolver, plan, uri, { exportCancelled }, progressSink(kind))
                    }
                }
            }
        }
    }

    /** Zip [roots] into the app's share cache; the screen then opens the share sheet. */
    internal fun shareAsZip(cacheDir: File, roots: List<ExportRoot>, zipName: String) {
        if (exportJob?.isActive == true) return
        val kind = ExportKind.SHARE_ZIP
        var zip: File? = null
        startExportJob(kind, shareZip = { zip }) {
            val plan = try {
                FileExportPlanner.plan(roots, bindResolver()) { exportCancelled }
            } catch (e: ExportCancelledException) {
                null
            }
            if (plan == null) {
                ExportResult(kind, cancelled = true)
            } else {
                val dir = FileExporter.shareZipDir(cacheDir)
                // Only the newest shared zip is kept.
                dir.listFiles()?.forEach { it.delete() }
                val target = File(dir, ExportNames.safeName(zipName))
                val result = FileExporter.zipToFile(plan, target, { exportCancelled }, progressSink(kind))
                if (!result.cancelled && result.fatal == null && result.filesSaved > 0) zip = target
                result
            }
        }
    }

    private fun startExportJob(kind: ExportKind, shareZip: () -> File? = { null }, work: () -> ExportResult) {
        if (exportJob?.isActive == true) return
        exportCancelled = false
        lastProgressNanos = 0L
        _exportState.value = FileExportUiState.Preparing(kind)
        exportJob = viewModelScope.launch(Dispatchers.IO) {
            val result = try {
                work()
            } catch (e: Throwable) {
                com.openminis.app.logging.AppLogger.warning("FileExport", "download failed: ${e.message}")
                ExportResult(kind, fatal = e.message ?: e.javaClass.simpleName, cancelled = exportCancelled)
            }
            // A finished download ends the selection it came from.
            if (!result.cancelled && result.fatal == null) clearSelection()
            _exportState.value = FileExportUiState.Finished(result, shareZip())
        }
    }

    /** Progress into the dialog, at most ten times a second. */
    private fun progressSink(kind: ExportKind): (ExportProgress, String) -> Unit = { progress, current ->
        val now = System.nanoTime()
        if (now - lastProgressNanos >= PROGRESS_INTERVAL_NANOS || lastProgressNanos == 0L) {
            lastProgressNanos = now
            val next = FileExportUiState.Running(kind, progress, current, cancelling = exportCancelled)
            _exportState.update { state -> if (state is FileExportUiState.Finished) state else next }
        }
    }

    /** Ask the running download to stop; the dialog closes once it has cleaned up. */
    fun cancelExport() {
        exportCancelled = true
        // update(), not a plain write: the worker may publish the result at
        // the same moment, and a stale "running" must not replace it.
        _exportState.update { state ->
            when (state) {
                is FileExportUiState.Running -> state.copy(cancelling = true)
                is FileExportUiState.Preparing -> state.copy(cancelling = true)
                else -> state
            }
        }
    }

    /** Close the result dialog. */
    fun dismissExport() {
        if (exportJob?.isActive == true) return
        _exportState.value = null
    }

    private fun loadItems() {
        _uiState.value = _uiState.value.copy(isLoading = true)
        val hostPath = currentHostPath
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Resolve symlinks for listing but keep logical path for breadcrumbs
                val resolvedPath = try {
                    hostPath.toPath().toRealPath().toFile()
                } catch (_: Exception) {
                    hostPath
                }

                // Dotfile filter is gated on the user-facing "Show Hidden
                // Files" preference (T-hidden-files a3e7f1d0). Snapshot
                // showHidden here so we don't see a torn read if the
                // setter races with this background load.
                val showHidden = _uiState.value.showHidden
                val files = resolvedPath.listFiles()
                    ?.filter { showHidden || !it.name.startsWith(".") }
                    ?.mapNotNull { FileItem.from(it) }
                    ?: emptyList()

                rawItems = files
                val sorted = applySort(files, _uiState.value)
                _uiState.value = _uiState.value.copy(
                    items = sorted,
                    isLoading = false,
                    isEmpty = sorted.isEmpty(),
                )
                // [fork: files-download] A row that is gone cannot stay selected.
                val listed = sorted.map { it.file.absolutePath }
                _selection.update { it.copy(keys = FileSelection.prune(it.keys, listed)) }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    items = emptyList(),
                    isLoading = false,
                    isEmpty = true,
                    errorMessage = e.message,
                )
            }
        }
    }

    private fun updatePathComponents() {
        val components = mutableListOf(rootLabel)
        if (relativePath.isNotEmpty()) {
            components += relativePath.split("/").filter { it.isNotEmpty() }
        }

        _uiState.value = _uiState.value.copy(
            pathComponents = components,
            // T145: only "can go back" when we're below the entry
            // directory; at the initial root the back button should
            // exit the screen instead of trying to ascend into the
            // wrapping rootfs.
            canGoBack = relativePath != initialRelativePath,
            currentPath = currentHostPath.absolutePath,
            // [T-android-file-context-copy-abs-path] Linux dir path for the
            // "Copy Absolute Path" menu item — derived from the VM's own
            // linuxRootPath + relativePath (the same mapping directory
            // listings route through), not host-path string-fiddling.
            // [T-android-copy-abs-path-fullpath] Prefer the dedicated
            // displayLinuxPrefix when supplied (session storage browser), else
            // fall back to linuxRootPath (Chat Files / shared folders).
            currentLinuxPath = (displayLinuxPrefix ?: linuxRootPath)?.let { root ->
                if (relativePath.isEmpty()) root.trimEnd('/')
                else "${root.trimEnd('/')}/$relativePath"
            },
        )
    }

    companion object {
        val dateFormatter = SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault())

        /** SharedPreferences file for FileBrowser display options. */
        const val PREFS_NAME = "file_browser_prefs"
        /** [fork: files-download] Minimum gap between two progress updates. */
        private const val PROGRESS_INTERVAL_NANOS = 100_000_000L

        /** Key for the "show hidden files" toggle. Persists across app launches. */
        const val PREF_KEY_SHOW_HIDDEN = "file_browser_show_hidden"

        fun formatDate(timestamp: Long): String {
            return if (timestamp > 0) dateFormatter.format(Date(timestamp)) else "—"
        }
    }
}
