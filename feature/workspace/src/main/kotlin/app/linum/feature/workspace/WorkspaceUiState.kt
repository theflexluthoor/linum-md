package app.linum.feature.workspace

import app.linum.core.model.FolderItem
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot

/**
 * Typed folder browsing error mapped cleanly to localized UI strings.
 */
enum class FolderErrorKind {
    PERMISSION_EXPIRED,
    IO_FAILURE
}

/**
 * Single directory breadcrumb node inside an active SAF folder tree browser.
 */
data class FolderBreadcrumb(val documentId: String?, val displayName: String)

/**
 * State of the inline folder browser showing subfolders and Markdown files for an opened folder.
 */
data class ActiveFolderState(
    val folder: PinnedFolder,
    val breadcrumbs: List<FolderBreadcrumb>,
    val items: List<FolderItem> = emptyList(),
    val isLoading: Boolean = false,
    val errorKind: FolderErrorKind? = null
) {
    val currentDocumentId: String?
        get() = breadcrumbs.lastOrNull()?.documentId

    val currentFolderName: String
        get() = breadcrumbs.lastOrNull()?.displayName ?: folder.displayName

    val canNavigateUp: Boolean
        get() = breadcrumbs.size > 1

    val breadcrumbPath: String
        get() = breadcrumbs.joinToString(" / ") { it.displayName }
}

/**
 * Minimalist start screen contract: quick actions, active folder browser, folder history /
 * pinned folders, recent `.md` files, and local crash-recovery banners.
 */
data class WorkspaceUiState(
    val recentDocuments: List<RecentDocument> = emptyList(),
    val pinnedFolders: List<PinnedFolder> = emptyList(),
    val recoverySnapshots: List<RecoverySnapshot> = emptyList(),
    val activeFolder: ActiveFolderState? = null
)
