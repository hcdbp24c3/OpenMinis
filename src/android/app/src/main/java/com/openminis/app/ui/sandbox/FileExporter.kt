package com.openminis.app.ui.sandbox

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.openminis.app.R
import com.openminis.app.logging.AppLogger
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

/*
 * [fork: files-download] The Android half of "download from the sandbox to the
 * phone": writes through the Storage Access Framework, so no storage
 * permission is involved on any Android version. The user picks where each
 * download goes in the system picker:
 *
 *  - one file      -> ACTION_CREATE_DOCUMENT ("Save as")
 *  - as a zip      -> ACTION_CREATE_DOCUMENT with one .zip
 *  - to a folder   -> ACTION_OPEN_DOCUMENT_TREE, then one document per file
 *
 * [fork: files-m16] "Save to Downloads" needs no picker at all: on Android 10
 * and later an app may add its own files to the Downloads collection through
 * MediaStore without holding any permission. Older versions do not have that
 * collection, so the option is not offered there.
 *
 * Every copy is streamed (FileExportIo.copy). A document that could not be
 * finished is deleted again, never left half-written without saying so.
 */

/** What "Save as" should propose: a MIME type and a file name. */
internal data class SaveDocumentRequest(val mimeType: String, val name: String)

/**
 * ACTION_CREATE_DOCUMENT with a MIME type per launch. The stock
 * `CreateDocument` contract fixes the type when the launcher is created, and
 * one launcher here saves any kind of file as well as zips.
 */
internal class SaveDocumentContract : ActivityResultContract<SaveDocumentRequest, Uri?>() {
    override fun createIntent(context: Context, input: SaveDocumentRequest): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.mimeType)
            .putExtra(Intent.EXTRA_TITLE, input.name)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}

internal object FileExporter {
    private const val TAG = "FileExport"
    const val ZIP_MIME = "application/zip"
    private const val UNKNOWN_MIME = "application/octet-stream"

    /**
     * The MIME type a document is created with. It must be the one the
     * extension maps to (or the unknown type): given any other type the system
     * providers append that type's extension to the name (`a.kt` -> `a.kt.txt`).
     */
    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return UNKNOWN_MIME
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: UNKNOWN_MIME
    }

    /** Deletes a document this export created. True when it is gone. */
    fun discard(resolver: ContentResolver, uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(resolver, uri)
    } catch (e: Exception) {
        AppLogger.warning(TAG, "could not remove unfinished document: ${e.message}")
        false
    }

    /** One file into the document the user created with "Save as". */
    fun saveFile(
        resolver: ContentResolver,
        source: File,
        dest: Uri,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress, String) -> Unit,
    ): ExportResult {
        val total = source.length()
        var copied = 0L
        try {
            // A FIFO or a device node would block or never end.
            if (!Files.isRegularFile(source.toPath())) throw SourceReadException("not a regular file")
            val input = try {
                FileInputStream(source)
            } catch (e: Exception) {
                throw SourceReadException(e.message)
            }
            input.use { inp ->
                val out = resolver.openOutputStream(dest, "w") ?: throw IOException("the destination could not be opened")
                out.use { o ->
                    FileExportIo.copy(inp, o, ByteArray(FileExportIo.BUFFER_BYTES), isCancelled) { n ->
                        copied += n
                        onProgress(ExportProgress(0, 1, copied, total), source.name)
                    }
                }
            }
            return ExportResult(ExportKind.FILE, filesSaved = 1, bytesSaved = copied)
        } catch (e: ExportCancelledException) {
            return ExportResult(ExportKind.FILE, cancelled = true, leftover = !discard(resolver, dest))
        } catch (e: Exception) {
            val gone = discard(resolver, dest)
            if (isCancelled()) return ExportResult(ExportKind.FILE, cancelled = true, leftover = !gone)
            AppLogger.warning(TAG, "save file failed: ${e.message}")
            return ExportResult(ExportKind.FILE, fatal = e.message ?: e.javaClass.simpleName, leftover = !gone)
        }
    }

    /** The whole plan as one zip into the document the user created. */
    fun saveZip(
        resolver: ContentResolver,
        plan: ExportPlan,
        dest: Uri,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress, String) -> Unit,
    ): ExportResult {
        try {
            val out = resolver.openOutputStream(dest, "w") ?: throw IOException("the destination could not be opened")
            val outcome = out.use { o -> FileExportIo.writeZip(o, plan, isCancelled, onProgress) }
            return ExportResult(
                ExportKind.ZIP,
                filesSaved = outcome.filesWritten,
                bytesSaved = outcome.bytesWritten,
                failures = outcome.failures,
                skipped = plan.skipped,
            )
        } catch (e: ExportCancelledException) {
            return ExportResult(ExportKind.ZIP, cancelled = true, leftover = !discard(resolver, dest))
        } catch (e: Exception) {
            val gone = discard(resolver, dest)
            if (isCancelled()) return ExportResult(ExportKind.ZIP, cancelled = true, leftover = !gone)
            AppLogger.warning(TAG, "save zip failed: ${e.message}")
            return ExportResult(ExportKind.ZIP, fatal = e.message ?: e.javaClass.simpleName, leftover = !gone)
        }
    }

    /** The whole plan as one zip into [dest], a file of our own (share cache). */
    fun zipToFile(
        plan: ExportPlan,
        dest: File,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress, String) -> Unit,
    ): ExportResult {
        try {
            dest.parentFile?.mkdirs()
            val outcome = FileOutputStream(dest).use { o -> FileExportIo.writeZip(o, plan, isCancelled, onProgress) }
            return ExportResult(
                ExportKind.SHARE_ZIP,
                filesSaved = outcome.filesWritten,
                bytesSaved = outcome.bytesWritten,
                failures = outcome.failures,
                skipped = plan.skipped,
            )
        } catch (e: ExportCancelledException) {
            dest.delete()
            return ExportResult(ExportKind.SHARE_ZIP, cancelled = true, leftover = dest.exists())
        } catch (e: Exception) {
            dest.delete()
            if (isCancelled()) return ExportResult(ExportKind.SHARE_ZIP, cancelled = true, leftover = dest.exists())
            AppLogger.warning(TAG, "zip for sharing failed: ${e.message}")
            return ExportResult(ExportKind.SHARE_ZIP, fatal = e.message ?: e.javaClass.simpleName, leftover = dest.exists())
        }
    }

    /**
     * The plan copied file by file into the folder the user picked. Existing
     * files there are never overwritten: the provider gives a new document a
     * free name ("a (1).txt"). A file that cannot be read is skipped and
     * reported; a destination that stops accepting writes ends the copy.
     */
    fun saveTree(
        resolver: ContentResolver,
        plan: ExportPlan,
        tree: Uri,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress, String) -> Unit,
    ): ExportResult {
        val failures = ArrayList<ExportFailure>()
        val filesTotal = plan.fileCount
        val bytesTotal = plan.totalBytes
        var filesDone = 0
        var bytesDone = 0L
        var filesSaved = 0
        var bytesSaved = 0L
        var cancelled = false
        var fatal: String? = null
        var leftover = false
        val buffer = ByteArray(FileExportIo.BUFFER_BYTES)
        // Plan path of a folder -> the document created for it (null: creation failed).
        val folders = HashMap<String, Uri?>()
        val rootDoc: Uri = try {
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        } catch (e: Exception) {
            return ExportResult(ExportKind.FOLDER, skipped = plan.skipped, fatal = e.message ?: "the folder could not be opened")
        }
        for (entry in plan.entries) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            val parentPath = entry.path.substringBeforeLast('/', "")
            val name = entry.path.substringAfterLast('/')
            val parent: Uri? = if (parentPath.isEmpty()) rootDoc else folders[parentPath]
            if (entry.isDirectory) {
                val created: Uri? = if (parent == null) null else try {
                    DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
                } catch (e: Exception) {
                    AppLogger.warning(TAG, "create folder failed: ${e.message}")
                    null
                }
                folders[entry.path] = created
                // One line for the folder that failed, not one per folder under it.
                if (created == null && parent != null) {
                    failures.add(ExportFailure(entry.path, "the folder could not be created"))
                }
                continue
            }
            onProgress(ExportProgress(filesDone, filesTotal, bytesDone, bytesTotal), entry.path)
            var copied = 0L
            if (parent == null) {
                failures.add(ExportFailure(entry.path, "its folder could not be created"))
            } else {
                val doc: Uri? = try {
                    DocumentsContract.createDocument(resolver, parent, mimeOf(name), name)
                } catch (e: Exception) {
                    AppLogger.warning(TAG, "create document failed: ${e.message}")
                    null
                }
                if (doc == null) {
                    failures.add(ExportFailure(entry.path, "could not be created at the destination"))
                } else {
                    try {
                        val input = try {
                            FileInputStream(entry.source)
                        } catch (e: Exception) {
                            throw SourceReadException(e.message)
                        }
                        input.use { inp ->
                            val out = resolver.openOutputStream(doc, "w")
                                ?: throw IOException("the destination could not be opened")
                            out.use { o ->
                                FileExportIo.copy(inp, o, buffer, isCancelled) { n ->
                                    copied += n
                                    onProgress(
                                        ExportProgress(filesDone, filesTotal, bytesDone + copied, bytesTotal),
                                        entry.path,
                                    )
                                }
                            }
                        }
                        filesSaved++
                        bytesSaved += copied
                    } catch (e: ExportCancelledException) {
                        leftover = !discard(resolver, doc)
                        cancelled = true
                    } catch (e: SourceReadException) {
                        val gone = discard(resolver, doc)
                        failures.add(
                            ExportFailure(
                                entry.path,
                                (e.message ?: "could not be read") + if (gone) "" else " (an unfinished copy was left)",
                            ),
                        )
                    } catch (e: Exception) {
                        leftover = !discard(resolver, doc)
                        if (isCancelled()) cancelled = true else fatal = e.message ?: e.javaClass.simpleName
                    }
                }
            }
            if (cancelled || fatal != null) break
            filesDone++
            bytesDone += maxOf(entry.size, copied)
        }
        if (fatal != null) AppLogger.warning(TAG, "save to folder stopped: $fatal")
        if (!cancelled && fatal == null) {
            onProgress(ExportProgress(filesDone, filesTotal, maxOf(bytesDone, bytesTotal), bytesTotal), "")
        }
        return ExportResult(
            ExportKind.FOLDER,
            filesSaved = filesSaved,
            bytesSaved = bytesSaved,
            failures = failures,
            skipped = plan.skipped,
            cancelled = cancelled,
            fatal = fatal,
            leftover = leftover,
        )
    }

    /** [fork: files-m16] "Save to Downloads" exists from Android 10 (MediaStore.Downloads). */
    val canSaveToDownloads: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** Removes a Downloads entry this export created. True when it is gone. */
    private fun discardDownload(resolver: ContentResolver, uri: Uri): Boolean = try {
        resolver.delete(uri, null, null) > 0
    } catch (e: Exception) {
        AppLogger.warning(TAG, "could not remove unfinished download: ${e.message}")
        false
    }

    /**
     * [fork: files-m16] Every file of the plan as its own file in the phone's
     * Downloads: no zip, no folder to pick. A selected file lands directly in
     * Downloads; files of a selected folder keep their place under a folder of
     * that name (see [DownloadsPaths]). The system gives a name that is
     * already taken a free one ("a (1).txt"), so nothing is overwritten. Each
     * entry stays hidden from other apps (pending) until it is complete, and
     * is removed again when it could not be finished.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun saveToDownloads(
        resolver: ContentResolver,
        plan: ExportPlan,
        isCancelled: () -> Boolean,
        onProgress: (ExportProgress, String) -> Unit,
    ): ExportResult {
        val failures = ArrayList<ExportFailure>()
        val filesTotal = plan.fileCount
        val bytesTotal = plan.totalBytes
        var filesDone = 0
        var bytesDone = 0L
        var filesSaved = 0
        var bytesSaved = 0L
        var cancelled = false
        var fatal: String? = null
        var leftover = false
        val buffer = ByteArray(FileExportIo.BUFFER_BYTES)
        val collection: Uri = try {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } catch (e: Exception) {
            return ExportResult(ExportKind.DOWNLOADS, skipped = plan.skipped, fatal = e.message ?: "Downloads is not available")
        }
        for (entry in plan.entries) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            // Folders are not created on their own: the system makes them as files arrive.
            if (entry.isDirectory) continue
            onProgress(ExportProgress(filesDone, filesTotal, bytesDone, bytesTotal), entry.path)
            var copied = 0L
            val name = DownloadsPaths.displayName(entry.path)
            val doc: Uri? = try {
                val values = ContentValues()
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                values.put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, DownloadsPaths.relativePath(entry.path))
                values.put(MediaStore.MediaColumns.IS_PENDING, 1)
                resolver.insert(collection, values)
            } catch (e: Exception) {
                AppLogger.warning(TAG, "create download failed: ${e.message}")
                null
            }
            if (doc == null) {
                failures.add(ExportFailure(entry.path, "could not be created in Downloads"))
            } else {
                try {
                    val input = try {
                        FileInputStream(entry.source)
                    } catch (e: Exception) {
                        throw SourceReadException(e.message)
                    }
                    input.use { inp ->
                        val out = resolver.openOutputStream(doc, "w")
                            ?: throw IOException("the destination could not be opened")
                        out.use { o ->
                            FileExportIo.copy(inp, o, buffer, isCancelled) { n ->
                                copied += n
                                onProgress(
                                    ExportProgress(filesDone, filesTotal, bytesDone + copied, bytesTotal),
                                    entry.path,
                                )
                            }
                        }
                    }
                    // Complete: let other apps see it.
                    val publish = ContentValues()
                    publish.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(doc, publish, null, null)
                    filesSaved++
                    bytesSaved += copied
                } catch (e: ExportCancelledException) {
                    leftover = !discardDownload(resolver, doc)
                    cancelled = true
                } catch (e: SourceReadException) {
                    val gone = discardDownload(resolver, doc)
                    failures.add(
                        ExportFailure(
                            entry.path,
                            (e.message ?: "could not be read") + if (gone) "" else " (an unfinished copy was left)",
                        ),
                    )
                } catch (e: Exception) {
                    leftover = !discardDownload(resolver, doc)
                    if (isCancelled()) cancelled = true else fatal = e.message ?: e.javaClass.simpleName
                }
            }
            if (cancelled || fatal != null) break
            filesDone++
            bytesDone += maxOf(entry.size, copied)
        }
        if (fatal != null) AppLogger.warning(TAG, "save to Downloads stopped: $fatal")
        if (!cancelled && fatal == null) {
            onProgress(ExportProgress(filesDone, filesTotal, maxOf(bytesDone, bytesTotal), bytesTotal), "")
        }
        return ExportResult(
            ExportKind.DOWNLOADS,
            filesSaved = filesSaved,
            bytesSaved = bytesSaved,
            failures = failures,
            skipped = plan.skipped,
            cancelled = cancelled,
            fatal = fatal,
            leftover = leftover,
        )
    }

    /** [fork: files-m16] The name a document picked on the phone goes by. */
    private fun pickedName(resolver: ContentResolver, uri: Uri): String {
        val shown: String? = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        val name = shown ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        return FileNameRules.clean(name)
    }

    /**
     * [fork: files-m16] Copies documents picked on the phone into [destDir], a
     * folder of the sandbox. A name already there gets " (1)"; nothing is
     * overwritten, and a copy that could not be finished is removed.
     */
    fun importDocuments(
        resolver: ContentResolver,
        uris: List<Uri>,
        destDir: File,
        isCancelled: () -> Boolean,
        onProgress: (Int, Int, String) -> Unit,
    ): TransferReport {
        val problems = ArrayList<String>()
        var done = 0
        var cancelled = false
        val buffer = ByteArray(FileExportIo.BUFFER_BYTES)
        for ((index, uri) in uris.withIndex()) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            val name = pickedName(resolver, uri)
            onProgress(index, uris.size, name)
            val target = File(destDir, FileOps.freeName(destDir, name, false))
            try {
                val input = resolver.openInputStream(uri) ?: throw IOException("could not be opened")
                input.use { inp ->
                    FileOutputStream(target).use { out ->
                        FileExportIo.copy(inp, out, buffer, isCancelled) { }
                    }
                }
                done++
            } catch (e: ExportCancelledException) {
                target.delete()
                cancelled = true
                break
            } catch (e: Exception) {
                target.delete()
                problems.add("$name: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        return TransferReport(done, problems, cancelled)
    }

    /** Where zips made for the share sheet live; emptied before each new one. */
    fun shareZipDir(cacheDir: File): File = File(cacheDir, "share/export")

    private fun authority(context: Context): String = "${context.packageName}.fileprovider"

    /** Several files to the share sheet in one go. Files that cannot be offered are left out. */
    fun shareFiles(context: Context, files: List<File>) {
        try {
            val uris = ArrayList<Uri>()
            for (file in files) {
                try {
                    uris.add(FileProvider.getUriForFile(context, authority(context), file))
                } catch (e: Exception) {
                    AppLogger.warning(TAG, "cannot share ${file.name}: ${e.message}")
                }
            }
            if (uris.isEmpty()) throw IOException("none of the files can be shared")
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                // The grant travels with the ClipData, not with EXTRA_STREAM.
                val clip = ClipData.newRawUri("files", uris[0])
                for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.file_share_chooser_title)))
            if (uris.size < files.size) {
                Toast.makeText(context, "${files.size - uris.size} could not be shared", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            AppLogger.warning(TAG, "share failed: ${e.message}")
            Toast.makeText(
                context,
                context.getString(R.string.file_share_failed_toast, e.message ?: ""),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    /** A zip from [shareZipDir] to the share sheet. */
    fun shareZip(context: Context, zip: File) {
        try {
            val uri = FileProvider.getUriForFile(context, authority(context), zip)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = ZIP_MIME
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri(zip.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.file_share_chooser_title)))
        } catch (e: Exception) {
            AppLogger.warning(TAG, "share zip failed: ${e.message}")
            Toast.makeText(
                context,
                context.getString(R.string.file_share_failed_toast, e.message ?: ""),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
}
