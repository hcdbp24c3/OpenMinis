package com.openminis.app.ui.sandbox

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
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
