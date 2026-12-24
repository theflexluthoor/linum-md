package app.linum.core.storage

import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument

/**
 * Storage contract abstracting Android SAF documents, pinned folders,
 * atomic saves, and local crash-recovery journals (zero forced vaults).
 */
interface DocumentStorage {
    suspend fun readUtf8(uriString: String): Result<String>
    suspend fun writeAtomicUtf8(uriString: String, content: String): Result<Unit>
    suspend fun listRecentDocuments(): List<RecentDocument>
    suspend fun listPinnedFolders(): List<PinnedFolder>
}
