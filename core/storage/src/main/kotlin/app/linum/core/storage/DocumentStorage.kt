package app.linum.core.storage

import app.linum.core.model.FolderItem
import app.linum.core.model.LoadedDocument
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.core.model.ScrollAnchor

/**
 * Storage contract abstracting Android SAF documents, folder browsing, folder history / pinning,
 * atomic saves, and local crash-recovery journals (zero forced vaults).
 */
interface DocumentStorage {
    suspend fun readDocument(uriString: String): Result<LoadedDocument>

    suspend fun readUtf8(uriString: String): Result<String>

    suspend fun writeAtomicUtf8(uriString: String, content: String): Result<Unit>

    suspend fun createMarkdownInFolder(
        treeUriString: String,
        parentDocumentId: String?,
        parentDisplayName: String? = null,
        fileName: String,
        initialContent: String
    ): Result<LoadedDocument>

    suspend fun listFolderItems(treeUriString: String, folderDocumentId: String? = null): Result<List<FolderItem>>

    suspend fun listRecentDocuments(): List<RecentDocument>

    suspend fun recordRecentDocument(
        uriString: String,
        displayName: String,
        parentFolderName: String? = null,
        anchor: ScrollAnchor? = null
    )

    suspend fun updateRecentAnchor(uriString: String, anchor: ScrollAnchor)

    suspend fun removeRecentDocument(uriString: String)

    suspend fun listPinnedFolders(): List<PinnedFolder>

    suspend fun recordFolderOpened(
        treeUriString: String,
        displayName: String,
        pinByDefault: Boolean = false
    ): PinnedFolder

    suspend fun setFolderPinned(treeUriString: String, pinned: Boolean)

    suspend fun removeFolder(treeUriString: String)

    suspend fun saveRecoverySnapshot(snapshot: RecoverySnapshot): Result<Unit>

    suspend fun findRecoverySnapshot(key: String): RecoverySnapshot?

    suspend fun listRecoverySnapshots(): List<RecoverySnapshot>

    suspend fun clearRecoverySnapshot(key: String)
}
