package app.linum.feature.workspace

import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument

/**
 * Minimalist start screen contract: recent `.md` files and one-tap pinned SAF folders.
 */
data class WorkspaceUiState(
    val recentDocuments: List<RecentDocument> = emptyList(),
    val pinnedFolders: List<PinnedFolder> = emptyList()
)
