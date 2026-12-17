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
import kotlinx.coroutines.isActive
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

    /**
     * [FIX-261121-04] (OpenMinis/OpenMinis#593) The size as the system
     * writes it ("1.50 MB", units in the user's language). It needs a
     * context: this was a property that called the system formatter with
     * none, and Android answers a null context with an empty string - on a
     * device every size in the file browser and the file preview was blank
     * (Robolectric and the previews gave the same empty string, nothing
     * crashed, so it went unseen). The fork fixed the same blank size with
     * a hand-rolled formatter; the system's, with a context, supersedes it
     * (localized units, one place for every screen).
     */
    fun formattedSize(context: android.content.Context): String = FileSizeText.format(context, size)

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

/** [fork: files-m16] Search in the file browser. */
internal data class FileSearchUiState(
    val active: Boolean = false,
    val query: String = "",
    /** Also look in the subfolders of the folder shown. */
    val subfolders: Boolean = true,
    val results: List<FileItem> = emptyList(),
    /** absolute path -> folder relative to the folder shown, for hits in subfolders. */
    val relDirs: Map<String, String> = emptyMap(),
    val searching: Boolean = false,
    val stop: SearchStop = SearchStop.NONE,
) {
    /** A query is typed: the list shows results, not the folder. */
    val filtering: Boolean get() = active && query.isNotBlank()
}

/** [fork: files-m16] A delete waiting for its confirmation. */
internal data class DeletePreview(
    val targets: List<FileItem>,
    val fileCount: Int,
    val folderCount: Int,
    /** Rows that will not be deleted (mount points, read-only). */
    val kept: List<String>,
    /** What is inside the targets; null while it is being counted. */
    val count: TreeCount?,
)

/** [fork: files-m16] Rows waiting to be pasted into another folder. */
internal data class FileClipboard(val files: List<File>, val move: Boolean)

/** [fork: files-m16] A copy, move, import or delete in progress, or its problem report. */
internal sealed interface FileOpUiState {
    data class Running(val title: String, val detail: String, val cancelling: Boolean = false) : FileOpUiState
    data class Finished(val title: String, val message: String) : FileOpUiState
}

/** [fork: files-m16] The details dialog; [details] is null while they are read. */
internal data class FileDetailsUi(val name: String, val path: String, val details: FileDetails?)

data class FileBrowserUiState(
    val items: List<FileItem> = emptyList(),
    val pathComponents: List<String> = emptyList(),
    val isLoading: Boolean = false,
    /** [FIX-261116-B-Android] A pull to refresh is reading the folder. */
    val isRefreshing: Boolean = false,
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

    // [fork: files-m16] Declared up here: the init block and the first listing read them.
    private val _search = MutableStateFlow(FileSearchUiState())
    internal val search: StateFlow<FileSearchUiState> = _search.asStateFlow()

    private val searchGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var searchJob: Job? = null

    private val _opState = MutableStateFlow<FileOpUiState?>(null)
    internal val opState: StateFlow<FileOpUiState?> = _opState.asStateFlow()

    private val _deletePreview = MutableStateFlow<DeletePreview?>(null)
    internal val deletePreview: StateFlow<DeletePreview?> = _deletePreview.asStateFlow()

    private val _clipboard = MutableStateFlow<FileClipboard?>(null)
    internal val clipboard: StateFlow<FileClipboard?> = _clipboard.asStateFlow()

    private val _details = MutableStateFlow<FileDetailsUi?>(null)
    internal val details: StateFlow<FileDetailsUi?> = _details.asStateFlow()

    private var opJob: Job? = null
    private var previewJob: Job? = null

    @Volatile
    private var opCancelled = false

    @Volatile
    private var lastOpProgressNanos = 0L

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
        // [fork: files-m16] The sort order and the search scope are remembered too.
        prefs()?.let { p ->
            val key = FileSortKey.entries.firstOrNull { it.name == p.getString(PREF_KEY_SORT_KEY, null) }
            _uiState.value = _uiState.value.copy(
                sortKey = key ?: _uiState.value.sortKey,
                sortAscending = p.getBoolean(PREF_KEY_SORT_ASCENDING, true),
                foldersFirst = p.getBoolean(PREF_KEY_FOLDERS_FIRST, true),
            )
            _search.value = _search.value.copy(subfolders = p.getBoolean(PREF_KEY_SEARCH_SUBFOLDERS, true))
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
        // [fork: files-m16] A search hit may sit in a subfolder: go through it.
        val below = relDirOf(item).let { if (it.isEmpty()) item.name else "$it/${item.name}" }
        closeSearch()
        clearSelection()
        relativePath = if (relativePath.isEmpty()) below else "$relativePath/$below"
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
        closeSearch()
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
        closeSearch()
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
            linuxPath = FileBrowserDeletePolicy.rowLinuxPath(displayLinuxDirOf(item), item.name),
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
        // [fork: files-m16] Remembered for the next time the browser opens.
        prefs()?.edit()
            ?.putString(PREF_KEY_SORT_KEY, key.name)
            ?.putBoolean(PREF_KEY_SORT_ASCENDING, ascending)
            ?.putBoolean(PREF_KEY_FOLDERS_FIRST, foldersFirst)
            ?.apply()
        if (_search.value.filtering) runSearch(debounce = false)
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
        val visible = shownItems().map { it.file.absolutePath }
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
        return shownItems().filter { it.file.absolutePath in keys }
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
        return items.map { item ->
            ExportRoot(
                name = item.name,
                file = item.file,
                linuxPath = listedLinuxDirOf(item)?.let { "${it.trimEnd('/')}/${item.name}" },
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
    // ── [fork: files-m16] Search ─────────────────────────────────────────

    /** The rows on screen: the search results while a query is typed, else the folder. */
    private fun shownItems(): List<FileItem> {
        val s = _search.value
        return if (s.filtering) s.results else _uiState.value.items
    }

    /** A search hit's folder relative to the folder shown; "" for a normal row. */
    private fun relDirOf(item: FileItem): String {
        val s = _search.value
        return if (s.filtering) s.relDirs[item.file.absolutePath].orEmpty() else ""
    }

    private fun joinLinux(dir: String?, relDir: String): String? {
        if (dir == null) return null
        return if (relDir.isEmpty()) dir else "${dir.trimEnd('/')}/$relDir"
    }

    /** The folder of [item] as the path bar would show it (search hits live in subfolders). */
    internal fun displayLinuxDirOf(item: FileItem): String? = joinLinux(_uiState.value.currentLinuxPath, relDirOf(item))

    /** The folder of [item] as PRoot sees it, for bind lookups. */
    private fun listedLinuxDirOf(item: FileItem): String? = joinLinux(listedLinuxDir(), relDirOf(item))

    fun openSearch() {
        clearSelection()
        _search.update { it.copy(active = true) }
    }

    fun closeSearch() {
        if (!_search.value.active) return
        searchGeneration.incrementAndGet()
        searchJob?.cancel()
        clearSelection()
        _search.update { FileSearchUiState(subfolders = it.subfolders) }
    }

    fun setSearchQuery(query: String) {
        if (_search.value.query == query) return
        clearSelection()
        _search.update { it.copy(active = true, query = query) }
        runSearch(debounce = true)
    }

    fun setSearchSubfolders(value: Boolean) {
        if (_search.value.subfolders == value) return
        _search.update { it.copy(subfolders = value) }
        prefs()?.edit()?.putBoolean(PREF_KEY_SEARCH_SUBFOLDERS, value)?.apply()
        runSearch(debounce = false)
    }

    /**
     * Matches in the folder shown appear at once (that listing is in memory);
     * the subfolders are walked on the IO dispatcher after a short pause, and
     * a newer query or leaving search abandons the walk.
     */
    private fun runSearch(debounce: Boolean) {
        val generation = searchGeneration.incrementAndGet()
        searchJob?.cancel()
        val current = _search.value
        val matcher = if (current.active) FileSearchMatch.compile(current.query) else null
        if (matcher == null) {
            _search.update { it.copy(results = emptyList(), relDirs = emptyMap(), searching = false, stop = SearchStop.NONE) }
            return
        }
        val state = _uiState.value
        val local = applySort(rawItems.filter { matcher.matches(it.name) }, state)
        val deep = current.subfolders
        _search.update {
            if (generation != searchGeneration.get()) it
            else it.copy(results = local, relDirs = emptyMap(), searching = deep, stop = SearchStop.NONE)
        }
        if (!deep) return
        val hostPath = currentHostPath
        val rootLinux = listedLinuxDir()
        val resolver = bindResolver()
        val showHidden = state.showHidden
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            if (debounce) kotlinx.coroutines.delay(SEARCH_DEBOUNCE_MS)
            val root = try {
                hostPath.toPath().toRealPath().toFile()
            } catch (_: Exception) {
                hostPath
            }
            val seen = HashSet<String>()
            local.forEach { seen.add(it.file.absolutePath) }
            val found = ArrayList<FileItem>()
            val relDirs = HashMap<String, String>()
            var lastPublish = System.nanoTime()
            fun publish(searching: Boolean, stop: SearchStop) {
                val results = local + found
                val dirs = HashMap(relDirs)
                _search.update {
                    if (generation != searchGeneration.get()) it
                    else it.copy(results = results, relDirs = dirs, searching = searching, stop = stop)
                }
            }
            val outcome = try {
                FileSearchWalker.walk(
                    root = root,
                    rootLinuxPath = rootLinux,
                    matcher = matcher,
                    showHidden = showHidden,
                    includeRoot = false,
                    resolveDir = resolver,
                    isCancelled = { generation != searchGeneration.get() },
                ) { hit ->
                    val item = FileItem.from(hit.file)
                    if (item != null && seen.add(item.file.absolutePath)) {
                        found.add(item)
                        relDirs[item.file.absolutePath] = hit.relDir
                        val now = System.nanoTime()
                        if (now - lastPublish >= SEARCH_PUBLISH_NANOS) {
                            lastPublish = now
                            publish(searching = true, stop = SearchStop.NONE)
                        }
                    }
                }
            } catch (e: Exception) {
                com.openminis.app.logging.AppLogger.warning("FileSearch", "search stopped: ${e.message}")
                null
            }
            if (outcome?.stop != SearchStop.CANCELLED) {
                publish(searching = false, stop = outcome?.stop ?: SearchStop.NONE)
            }
        }
    }

    /** Opens the folder a search hit is in. */
    fun showInFolder(item: FileItem) {
        val rel = relDirOf(item)
        closeSearch()
        if (rel.isNotEmpty()) {
            relativePath = if (relativePath.isEmpty()) rel else "$relativePath/$rel"
            updatePathComponents()
        }
        loadItems()
    }

    // ── [fork: files-m16] Download choices ───────────────────────────────

    private fun prefs(): android.content.SharedPreferences? =
        appContext?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)

    /** The way the last download was saved, to mark it in the dialog. */
    internal fun lastDownloadMode(): DownloadMode? = DownloadMode.parse(prefs()?.getString(PREF_KEY_DOWNLOAD_MODE, null))

    internal fun rememberDownloadMode(mode: DownloadMode) {
        prefs()?.edit()?.putString(PREF_KEY_DOWNLOAD_MODE, mode.name)?.apply()
    }

    /** Every file of [roots] as its own file in the phone's Downloads (Android 10+). */
    internal fun saveToDownloads(resolver: android.content.ContentResolver, roots: List<ExportRoot>) {
        if (exportJob?.isActive == true || roots.isEmpty()) return
        val kind = ExportKind.DOWNLOADS
        startExportJob(kind) {
            val plan = try {
                FileExportPlanner.plan(roots, bindResolver()) { exportCancelled }
            } catch (e: ExportCancelledException) {
                null
            }
            when {
                plan == null -> ExportResult(kind, cancelled = true)
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q ->
                    FileExporter.saveToDownloads(resolver, plan, { exportCancelled }, progressSink(kind))
                else -> ExportResult(kind, fatal = "Saving to Downloads needs Android 10 or later")
            }
        }
    }

    // ── [fork: files-m16] New, rename, delete, copy, move, import ────────

    private fun showError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    /** The folder shown, as a real folder on the host. */
    private fun currentRealDir(): File {
        val hostPath = currentHostPath
        return try {
            hostPath.toPath().toRealPath().toFile()
        } catch (_: Exception) {
            hostPath
        }
    }

    /** Why nothing can be written into the folder shown; null when it can. */
    private fun destinationProblem(): String? {
        val linux = _uiState.value.currentLinuxPath ?: return null
        return when {
            FileBrowserDeletePolicy.isPseudoFs(linux) -> "Nothing can be put into $linux."
            isInReadOnlyMount(linux) -> "This folder is read-only."
            else -> null
        }
    }

    /**
     * True for a row that is not deleted, moved or renamed as a whole: a
     * folder Minis mounts, a folder that holds one, or anything read-only.
     */
    private fun isProtected(item: FileItem): Boolean {
        val linux = FileBrowserDeletePolicy.rowLinuxPath(displayLinuxDirOf(item), item.name) ?: return false
        val isLink = Files.isSymbolicLink(item.file.toPath())
        if (FileBrowserDeletePolicy.action(linux, isLink) == FileBrowserDeletePolicy.Action.REFUSE_MOUNT_POINT) return true
        if (!isLink && item.isDirectory && FileBrowserDeletePolicy.holdsMountPoint(linux)) return true
        return FileBrowserDeletePolicy.isPseudoFs(linux) || isInReadOnlyMount(linux)
    }

    fun createEntry(name: String, folder: Boolean) {
        destinationProblem()?.let { showError(it); return }
        viewModelScope.launch(Dispatchers.IO) {
            val dir = currentRealDir()
            val problem = if (folder) FileOps.createFolder(dir, name) else FileOps.createFile(dir, name)
            if (problem != null) showError(problem)
            loadItems()
        }
    }

    fun renameItem(item: FileItem, newName: String) {
        if (isProtected(item)) {
            showError(FileOpsText.keptLine(listOf(item.name)).orEmpty())
            return
        }
        clearSelection()
        viewModelScope.launch(Dispatchers.IO) {
            val problem = FileOps.rename(item.file, newName)
            if (problem != null) showError(problem)
            loadItems()
        }
    }

    /** Raises the confirmation for deleting [items], folders included, and counts what is inside. */
    fun requestDelete(items: List<FileItem>) {
        if (items.isEmpty() || opJob?.isActive == true) return
        val kept = ArrayList<String>()
        val targets = ArrayList<FileItem>()
        for (item in items) if (isProtected(item)) kept.add(item.name) else targets.add(item)
        val preview = DeletePreview(
            targets = targets,
            fileCount = targets.count { !it.isDirectory || it.isSymlink },
            folderCount = targets.count { it.isDirectory && !it.isSymlink },
            kept = kept,
            count = null,
        )
        _deletePreview.value = preview
        previewJob?.cancel()
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            val count = FileOps.count(targets.map { it.file }) { !isActive }
            _deletePreview.update { if (it === preview) it.copy(count = count) else it }
        }
    }

    fun dismissDelete() {
        previewJob?.cancel()
        _deletePreview.value = null
    }

    fun confirmDelete() {
        val preview = _deletePreview.value ?: return
        dismissDelete()
        clearSelection()
        if (preview.targets.isEmpty()) return
        val title = "Deleting " + FileOpsText.items(preview.targets.size)
        startOp(title) {
            val failed = ArrayList<String>()
            for (item in preview.targets) {
                opProgress(title, item.name, force = true)
                val action = if (Files.isSymbolicLink(item.file.toPath())) {
                    FileBrowserDeletePolicy.Action.DELETE_LINK_ONLY
                } else {
                    FileBrowserDeletePolicy.Action.DELETE_ITEM
                }
                val ok = try {
                    FileBrowserDeletePolicy.delete(item.file, action)
                } catch (_: Exception) {
                    false
                }
                if (!ok) failed.add(item.name)
            }
            ExportText.deleteProblems(emptyList(), failed)
        }
    }

    /** Puts [items] on the browser's clipboard to be pasted into another folder. */
    fun cutOrCopy(items: List<FileItem>, move: Boolean) {
        if (items.isEmpty()) return
        val kept = ArrayList<String>()
        val files = ArrayList<File>()
        for (item in items) {
            val refused = if (move) {
                isProtected(item)
            } else {
                val linux = FileBrowserDeletePolicy.rowLinuxPath(displayLinuxDirOf(item), item.name)
                linux != null && FileBrowserDeletePolicy.isPseudoFs(linux)
            }
            if (refused) kept.add(item.name) else files.add(item.file)
        }
        closeSearch()
        clearSelection()
        _clipboard.value = if (files.isEmpty()) null else FileClipboard(files, move)
        FileOpsText.keptLine(kept)?.let { showError(it) }
    }

    fun clearClipboard() {
        _clipboard.value = null
    }

    fun paste() {
        val clip = _clipboard.value ?: return
        if (opJob?.isActive == true) return
        destinationProblem()?.let { showError(it); return }
        val title = FileOpsText.pasteTitle(clip.move, clip.files.size)
        startOp(title) {
            val report = FileOps.transfer(clip.files, currentRealDir(), clip.move, { opCancelled }) { name ->
                opProgress(title, name, force = false)
            }
            if (clip.move || (report.problems.isEmpty() && !report.cancelled)) _clipboard.value = null
            FileOpsText.transferProblems(report, clip.move)
        }
    }

    /** Copies documents picked on the phone into the folder shown. */
    fun importDocuments(resolver: android.content.ContentResolver, uris: List<android.net.Uri>) {
        if (uris.isEmpty() || opJob?.isActive == true) return
        destinationProblem()?.let { showError(it); return }
        val title = "Importing " + ExportText.files(uris.size)
        startOp(title) {
            val report = FileExporter.importDocuments(resolver, uris, currentRealDir(), { opCancelled }) { _, _, name ->
                opProgress(title, name, force = true)
            }
            FileOpsText.importProblems(report.done, report.problems, report.cancelled)
        }
    }

    /** Runs [work] off the main thread behind the progress dialog; its result is the problem report, if any. */
    private fun startOp(title: String, work: () -> String?) {
        if (opJob?.isActive == true) return
        opCancelled = false
        lastOpProgressNanos = 0L
        _opState.value = FileOpUiState.Running(title, "")
        opJob = viewModelScope.launch(Dispatchers.IO) {
            val message = try {
                work()
            } catch (e: Throwable) {
                e.message ?: e.javaClass.simpleName
            }
            _opState.value = if (message == null) null else FileOpUiState.Finished(title, message)
            loadItems()
        }
    }

    private fun opProgress(title: String, detail: String, force: Boolean) {
        val now = System.nanoTime()
        if (!force && lastOpProgressNanos != 0L && now - lastOpProgressNanos < PROGRESS_INTERVAL_NANOS) return
        lastOpProgressNanos = now
        _opState.update { state ->
            if (state is FileOpUiState.Running) FileOpUiState.Running(title, detail, cancelling = opCancelled) else state
        }
    }

    fun cancelOp() {
        opCancelled = true
        _opState.update { state -> if (state is FileOpUiState.Running) state.copy(cancelling = true) else state }
    }

    fun dismissOp() {
        if (opJob?.isActive == true) return
        _opState.value = null
    }

    fun showDetails(item: FileItem) {
        val path = FileBrowserDeletePolicy.rowLinuxPath(displayLinuxDirOf(item), item.name) ?: item.file.absolutePath
        val shown = FileDetailsUi(item.name, path, null)
        _details.value = shown
        viewModelScope.launch(Dispatchers.IO) {
            val facts = try {
                FileOps.details(item.file)
            } catch (_: Exception) {
                null
            }
            if (facts != null) _details.update { if (it === shown) it.copy(details = facts) else it }
        }
    }

    fun dismissDetails() {
        _details.value = null
    }

    /**
     * [FIX-261116-B-Android] Read the current folder again, in place.
     *
     * The listing was only read when the page opened, on moving between
     * folders and after the user's own delete: a page left open while the
     * agent wrote files, or one kept in memory and shown again
     * (FilePreviewHolder.fileBrowserViewModel), went on showing the old
     * folder. Called when the page returns to the front, when a tool that can
     * write files finishes, and by a pull ([byUser], which shows the
     * indicator). No full-page spinner, so rows do not blink away, and the
     * state changes only if the folder did.
     */
    fun refresh(byUser: Boolean = false) {
        if (_uiState.value.isLoading) return
        loadItems(inPlace = true, byUser = byUser)
    }

    private fun loadItems(inPlace: Boolean = false, byUser: Boolean = false) {
        _uiState.value = if (inPlace) _uiState.value.copy(isRefreshing = byUser) else _uiState.value.copy(isLoading = true)
        val hostPath = currentHostPath
        val startedAt = android.os.SystemClock.uptimeMillis()
        viewModelScope.launch(Dispatchers.IO) {
            // [FIX-261116-B-Android] A pull keeps its indicator for a moment.
            // A folder is read in a few milliseconds; with isRefreshing going
            // true and false inside one frame, PullToRefreshBox never saw the
            // true and left the indicator sitting on the list (seen on a
            // Pixel 6). Only for a pull: the automatic re-reads show nothing.
            suspend fun settlePull() {
                if (!byUser) return
                val left = MIN_PULL_INDICATOR_MS - (android.os.SystemClock.uptimeMillis() - startedAt)
                if (left > 0) kotlinx.coroutines.delay(left)
            }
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

                // The user moved to another folder while this one was read.
                if (inPlace && currentHostPath != hostPath) {
                    settlePull()
                    _uiState.value = _uiState.value.copy(isRefreshing = false)
                    return@launch
                }
                settlePull()
                rawItems = files
                val sorted = applySort(files, _uiState.value)
                _uiState.value = _uiState.value.copy(
                    items = sorted,
                    isLoading = false,
                    isRefreshing = false,
                    isEmpty = sorted.isEmpty(),
                )
                // [fork: files-download] A row that is gone cannot stay selected.
                if (_search.value.filtering) {
                    // [fork: files-m16] The list on screen is the search result: run it again
                    // over the fresh listing; the selection there is not tied to this folder.
                    runSearch(debounce = false)
                } else {
                    val listed = sorted.map { it.file.absolutePath }
                    _selection.update { it.copy(keys = FileSelection.prune(it.keys, listed)) }
                }
            } catch (e: Exception) {
                settlePull()
                _uiState.value = _uiState.value.copy(
                    items = emptyList(),
                    isLoading = false,
                    isRefreshing = false,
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
        /** [FIX-261116-B-Android] How long a pull shows its indicator at least. */
        const val MIN_PULL_INDICATOR_MS = 600L
        const val PREFS_NAME = "file_browser_prefs"
        /** [fork: files-download] Minimum gap between two progress updates. */
        private const val PROGRESS_INTERVAL_NANOS = 100_000_000L

        /** Key for the "show hidden files" toggle. Persists across app launches. */
        const val PREF_KEY_SHOW_HIDDEN = "file_browser_show_hidden"

        // [fork: files-m16]
        const val PREF_KEY_SORT_KEY = "file_browser_sort_key"
        const val PREF_KEY_SORT_ASCENDING = "file_browser_sort_ascending"
        const val PREF_KEY_FOLDERS_FIRST = "file_browser_folders_first"
        const val PREF_KEY_SEARCH_SUBFOLDERS = "file_browser_search_subfolders"
        const val PREF_KEY_DOWNLOAD_MODE = "file_browser_download_mode"
        private const val SEARCH_DEBOUNCE_MS = 250L
        private const val SEARCH_PUBLISH_NANOS = 150_000_000L

        fun formatDate(timestamp: Long): String {
            return if (timestamp > 0) dateFormatter.format(Date(timestamp)) else "—"
        }
    }
}

/**
 * [FIX-261121-04] A byte count for display. The one place the sandbox
 * screens format a size, so none of them can pass a null context again.
 */
internal object FileSizeText {
    fun format(context: android.content.Context, bytes: Long): String = Formatter.formatFileSize(context, bytes)
}
