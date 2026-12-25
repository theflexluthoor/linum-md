package app.linum.core.storage

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.linum.core.model.FolderItem
import app.linum.core.model.LoadedDocument
import app.linum.core.model.MarkdownFileNames
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.core.model.ScrollAnchor
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.SyncFailedException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Production Android SAF implementation of [DocumentStorage].
 *
 * - Operates directly on user-chosen files and folders with zero forced vaults.
 * - Uses single-cursor [DocumentsContract] queries for fast folder enumeration.
 * - Handles both local regular-file and cloud/pipe-backed SAF descriptors safely.
 * - Protects every SAF write through [RecoveryJournal] under [NonCancellable] so cancellation
 *   never splits a durable commit from journal cleanup.
 */
class SafDocumentStorage(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) : DocumentStorage {
    private val appContext: Context = context.applicationContext
    private val contentResolver: ContentResolver = appContext.contentResolver
    private val indexStore = WorkspaceIndexStore(
        indexFile = File(File(appContext.filesDir, "workspace"), "index.lnwi"),
        clockMillis = clockMillis
    )
    private val recoveryJournal = RecoveryJournal(
        recoveryDir = File(appContext.filesDir, "recovery")
    )

    /**
     * Attempts to persist read/write SAF permissions for [uri]. Returns `true` if at least
     * persistent read permission was acquired, or `false` for transient grants (e.g. `ACTION_VIEW`).
     */
    fun takePersistablePermission(uri: Uri, requestWrite: Boolean = true): Boolean {
        val flags = if (requestWrite) {
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        } else {
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        return try {
            contentResolver.takePersistableUriPermission(uri, flags)
            true
        } catch (_: SecurityException) {
            if (requestWrite) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                    true
                } catch (_: SecurityException) {
                    false
                }
            } else {
                false
            }
        }
    }

    /**
     * Checks asynchronously whether this app holds write permission and write capability for [uriString].
     */
    suspend fun isWritableDocument(uriString: String): Boolean = withContext(ioDispatcher) {
        canWriteDocument(Uri.parse(uriString))
    }

    /**
     * Resolves a human-readable document name off the main thread.
     */
    suspend fun resolveDocumentDisplayNameAsync(uri: Uri, defaultName: String = DEFAULT_DOCUMENT_NAME): String =
        withContext(ioDispatcher) {
            resolveDocumentDisplayName(uri, defaultName)
        }

    /**
     * Resolves a human-readable folder tree name off the main thread.
     */
    suspend fun resolveTreeDisplayNameAsync(treeUri: Uri): String = withContext(ioDispatcher) {
        resolveTreeDisplayName(treeUri)
    }

    override suspend fun readDocument(uriString: String): Result<LoadedDocument> = withContext(ioDispatcher) {
        runSuspendCatching {
            val uri = Uri.parse(uriString)
            val displayName = resolveDocumentDisplayName(uri)
            val decoded = openAndReadUtf8(uri)
            val readOnly = !canWriteDocument(uri)
            LoadedDocument(
                uriString = uriString,
                displayName = displayName,
                content = decoded.text,
                isReadOnly = readOnly,
                hadLossyUtf8 = decoded.hadInvalidUtf8
            )
        }
    }

    override suspend fun readUtf8(uriString: String): Result<String> = withContext(ioDispatcher) {
        runSuspendCatching { openAndReadUtf8(Uri.parse(uriString)).text }
    }

    override suspend fun writeAtomicUtf8(uriString: String, content: String): Result<Unit> =
        withContext(ioDispatcher + NonCancellable) {
            runSuspendCatching {
                val uri = Uri.parse(uriString)
                val bytes = content.toByteArray(StandardCharsets.UTF_8)
                if (bytes.size.toLong() > AtomicFileOps.MAX_DOCUMENT_BYTES) {
                    throw IOException("Document exceeds maximum size (${AtomicFileOps.MAX_DOCUMENT_BYTES} bytes)")
                }

                // Step 1: Write durable pre-commit journal snapshot locally before touching SAF file.
                val journalKey = RecoveryJournal.keyForUri(uriString)
                val snapshot = RecoverySnapshot(
                    key = journalKey,
                    targetUriString = uriString,
                    displayName = resolveDocumentDisplayName(uri),
                    content = content,
                    updatedAtEpochMillis = clockMillis().coerceAtLeast(0L)
                )
                recoveryJournal.save(snapshot).getOrThrow()

                // Step 2: Write target SAF descriptor safely (local regular files AND cloud pipes).
                writeSafBytesSafely(uri, bytes)

                // Step 3: Commit succeeded durably – clear the pre-commit journal entry.
                recoveryJournal.clear(journalKey)
            }
        }

    /**
     * Streams a local [sourceFile] (such as a rendered PDF export) durably into a SAF document
     * [uriString] with clean truncation on regular files and `fsync`, without holding the entire
     * file in JVM heap memory.
     */
    suspend fun writeSafFile(uriString: String, sourceFile: File): Result<Unit> =
        withContext(ioDispatcher + NonCancellable) {
            runSuspendCatching {
                val uri = Uri.parse(uriString)
                writeSafDescriptor(uri) { out ->
                    FileInputStream(sourceFile).use { input ->
                        val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
            }
        }

    override suspend fun createMarkdownInFolder(
        treeUriString: String,
        parentDocumentId: String?,
        parentDisplayName: String?,
        fileName: String,
        initialContent: String
    ): Result<LoadedDocument> = withContext(ioDispatcher) {
        runSuspendCatching {
            val normalizedName = MarkdownFileNames.normalizeOrNull(fileName)
                ?: throw IllegalArgumentException("Invalid Markdown file name: $fileName")
            val treeUri = Uri.parse(treeUriString)
            val parentId = parentDocumentId ?: DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
            val createdUri = DocumentsContract.createDocument(
                contentResolver,
                parentDocUri,
                MARKDOWN_MIME_TYPE,
                normalizedName
            ) ?: throw IOException("Storage provider refused to create '$normalizedName'")

            val createdUriString = createdUri.toString()
            if (initialContent.isNotEmpty()) {
                writeAtomicUtf8(createdUriString, initialContent).getOrThrow()
            }
            val actualName = resolveDocumentDisplayName(createdUri)
            val folderName = parentDisplayName ?: resolveTreeDisplayName(treeUri)
            indexStore.recordRecentDocument(
                uriString = createdUriString,
                displayName = actualName,
                parentFolderName = folderName
            )
            LoadedDocument(
                uriString = createdUriString,
                displayName = actualName,
                content = initialContent,
                isReadOnly = false
            )
        }
    }

    override suspend fun listFolderItems(treeUriString: String, folderDocumentId: String?): Result<List<FolderItem>> =
        withContext(ioDispatcher) {
            runSuspendCatching {
                val treeUri = Uri.parse(treeUriString)
                val targetParentId = folderDocumentId ?: DocumentsContract.getTreeDocumentId(treeUri)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, targetParentId)
                val items = ArrayList<FolderItem>()

                contentResolver.query(childrenUri, FOLDER_PROJECTION, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    var rowCounter = 0
                    while (cursor.moveToNext()) {
                        if ((++rowCounter and 0x3F) == 0) {
                            currentCoroutineContext().ensureActive()
                        }
                        val docId = if (idCol >= 0) cursor.getString(idCol) else null
                        val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                        val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                        if (docId.isNullOrBlank() || name.isNullOrBlank()) continue
                        if (name.startsWith('.')) continue

                        val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                        val isMd = !isDir && (
                            MarkdownFileNames.isMarkdownFileName(name) ||
                                mime.equals(MARKDOWN_MIME_TYPE, ignoreCase = true) ||
                                mime.equals(ALT_MARKDOWN_MIME_TYPE, ignoreCase = true)
                            )
                        if (!isDir && !isMd) continue

                        val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) {
                            cursor.getLong(sizeCol).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        val lastMod = if (modCol >= 0 && !cursor.isNull(modCol)) {
                            cursor.getLong(modCol).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        items.add(
                            FolderItem(
                                uriString = childUri.toString(),
                                documentId = docId,
                                displayName = name,
                                isDirectory = isDir,
                                sizeBytes = size,
                                lastModifiedEpochMillis = lastMod
                            )
                        )
                    }
                } ?: throw SecurityException("Folder permission expired or unavailable")

                items.sortWith(
                    compareByDescending<FolderItem> { it.isDirectory }
                        .thenBy { it.displayName.lowercase() }
                )
                items
            }
        }

    override suspend fun listRecentDocuments(): List<RecentDocument> = withContext(ioDispatcher) {
        indexStore.listRecentDocuments()
    }

    override suspend fun recordRecentDocument(
        uriString: String,
        displayName: String,
        parentFolderName: String?,
        anchor: ScrollAnchor?
    ) = withContext(ioDispatcher) {
        indexStore.recordRecentDocument(uriString, displayName, parentFolderName, anchor)
        Unit
    }

    override suspend fun updateRecentAnchor(uriString: String, anchor: ScrollAnchor) = withContext(ioDispatcher) {
        indexStore.updateRecentAnchor(uriString, anchor)
    }

    override suspend fun removeRecentDocument(uriString: String) = withContext(ioDispatcher) {
        indexStore.removeRecentDocument(uriString)
    }

    override suspend fun listPinnedFolders(): List<PinnedFolder> = withContext(ioDispatcher) {
        indexStore.listFolders()
    }

    override suspend fun recordFolderOpened(
        treeUriString: String,
        displayName: String,
        pinByDefault: Boolean
    ): PinnedFolder = withContext(ioDispatcher) {
        indexStore.recordFolderOpened(treeUriString, displayName, pinByDefault)
    }

    override suspend fun setFolderPinned(treeUriString: String, pinned: Boolean) = withContext(ioDispatcher) {
        indexStore.setFolderPinned(treeUriString, pinned)
    }

    override suspend fun removeFolder(treeUriString: String) = withContext(ioDispatcher) {
        indexStore.removeFolder(treeUriString)
        // Do not revoke tree permission while any recent document or recovery draft still depends on it.
        val recentStillUsesTree = indexStore.listRecentDocuments().any { doc ->
            SafUriUtils.isDocumentUriUnderTree(doc.uriString, treeUriString)
        }
        val recoveryStillUsesTree = recoveryJournal.listAll().any { snap ->
            val target = snap.targetUriString ?: return@any false
            SafUriUtils.isDocumentUriUnderTree(target, treeUriString)
        }
        if (recentStillUsesTree || recoveryStillUsesTree) return@withContext

        val uri = Uri.parse(treeUriString)
        val held = contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return@withContext
        var flags = 0
        if (held.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (held.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flags != 0) {
            try {
                contentResolver.releasePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
                // Already revoked by system.
            }
        }
    }

    override suspend fun saveRecoverySnapshot(snapshot: RecoverySnapshot): Result<Unit> =
        withContext(ioDispatcher + NonCancellable) {
            recoveryJournal.save(snapshot)
        }

    override suspend fun findRecoverySnapshot(key: String): RecoverySnapshot? = withContext(ioDispatcher) {
        recoveryJournal.find(key)
    }

    override suspend fun listRecoverySnapshots(): List<RecoverySnapshot> = withContext(ioDispatcher) {
        recoveryJournal.listAll()
    }

    override suspend fun clearRecoverySnapshot(key: String) = withContext(ioDispatcher + NonCancellable) {
        recoveryJournal.clear(key)
    }

    private fun resolveDocumentDisplayName(uri: Uri, defaultName: String = DEFAULT_DOCUMENT_NAME): String {
        queryDisplayName(uri)?.let { return it }
        val last = uri.lastPathSegment.orEmpty()
        return SafUriUtils.leafNameFromDocumentId(last) ?: defaultName
    }

    private fun resolveTreeDisplayName(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (docId != null) {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            queryDisplayName(docUri)?.let { return it }
            SafUriUtils.leafNameFromDocumentId(docId)?.let { return it }
            if (docId.startsWith("primary")) return DEFAULT_STORAGE_ROOT_NAME
        }
        return DEFAULT_FOLDER_NAME
    }

    private fun openAndReadUtf8(uri: Uri): DecodedUtf8Text {
        val stream = contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open document stream for $uri")
        return stream.use { input -> AtomicFileOps.readUtf8BoundedWithStatus(input) }
    }

    private fun writeSafBytesSafely(uri: Uri, bytes: ByteArray) {
        writeSafDescriptor(uri) { out ->
            out.write(bytes)
        }
    }

    private fun writeSafDescriptor(uri: Uri, writeBody: (OutputStream) -> Unit) {
        val pfd = try {
            contentResolver.openFileDescriptor(uri, "wt")
        } catch (_: Exception) {
            contentResolver.openFileDescriptor(uri, "w")
        } ?: throw IOException("Unable to open writable descriptor for $uri")

        pfd.use { descriptor ->
            val fd = descriptor.fileDescriptor
            val isRegularFile = isRegularFileDescriptor(fd)
            FileOutputStream(fd).use { fos ->
                if (isRegularFile) {
                    // Guarantees clean truncation when provider ignored "t" in "wt"/"w" on Android 10+.
                    fos.channel.truncate(0L)
                }
                writeBody(fos)
                fos.flush()
                if (isRegularFile) {
                    syncRegularFileDescriptor(fd)
                }
            }
        }
    }

    private fun isRegularFileDescriptor(fd: FileDescriptor): Boolean = try {
        OsConstants.S_ISREG(Os.fstat(fd).st_mode)
    } catch (_: ErrnoException) {
        false
    }

    private fun syncRegularFileDescriptor(fd: FileDescriptor) {
        try {
            fd.sync()
        } catch (ex: SyncFailedException) {
            val errno = (ex.cause as? ErrnoException)?.errno
            if (errno == OsConstants.EINVAL || errno == OsConstants.ENOTSUP || errno == OsConstants.EROFS) {
                return
            }
            throw ex
        }
    }

    private fun canWriteDocument(uri: Uri): Boolean {
        val grant = appContext.checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        if (grant != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val flags = runCatching {
            contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getInt(0) else null
            }
        }.getOrNull()
        if (flags != null) {
            val supportsWrite = (flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
            val isVirtual = (flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
            return supportsWrite && !isVirtual
        }
        return true
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) {
                c.getString(0)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        }
    }.getOrNull()

    companion object {
        const val MARKDOWN_MIME_TYPE: String = "text/markdown"
        const val PDF_MIME_TYPE: String = "application/pdf"
        private const val ALT_MARKDOWN_MIME_TYPE: String = "text/x-markdown"
        private const val STREAM_COPY_BUFFER_BYTES: Int = 64 * 1024
        private const val DEFAULT_DOCUMENT_NAME: String = "Untitled.md"
        private const val DEFAULT_FOLDER_NAME: String = "Folder"
        private const val DEFAULT_STORAGE_ROOT_NAME: String = "Internal Storage"

        private val FOLDER_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }
}
