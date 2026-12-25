package app.linum.feature.workspace

import app.linum.core.model.FolderItem
import app.linum.core.model.LoadedDocument
import app.linum.core.model.PinnedFolder
import app.linum.core.storage.DocumentStorage
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Platform-independent, race-safe state coordinator for the Workspace start screen,
 * folder history, subfolder navigation, recent files, and crash-recovery banner.
 */
class WorkspaceController(private val storage: DocumentStorage) {
    private val mutableState = MutableStateFlow(WorkspaceUiState())
    val state: StateFlow<WorkspaceUiState> = mutableState.asStateFlow()

    private val folderLoadGeneration = AtomicLong(0L)
    private val refreshGeneration = AtomicLong(0L)

    suspend fun refresh() {
        val gen = refreshGeneration.incrementAndGet()
        val recents = storage.listRecentDocuments()
        val folders = storage.listPinnedFolders()
        val snapshots = storage.listRecoverySnapshots()
        if (refreshGeneration.get() != gen) return

        mutableState.update { current ->
            val updatedActive = current.activeFolder?.let { active ->
                val refreshedMeta = folders.firstOrNull { it.treeUriString == active.folder.treeUriString }
                if (refreshedMeta != null) active.copy(folder = refreshedMeta) else active
            }
            current.copy(
                recentDocuments = recents,
                pinnedFolders = folders,
                recoverySnapshots = snapshots,
                activeFolder = updatedActive
            )
        }
    }

    suspend fun openFolder(treeUriString: String, displayName: String, pinByDefault: Boolean = false) {
        val gen = folderLoadGeneration.incrementAndGet()
        val folder = storage.recordFolderOpened(treeUriString, displayName, pinByDefault)
        val folders = storage.listPinnedFolders()
        if (folderLoadGeneration.get() != gen) return

        val rootCrumb = FolderBreadcrumb(documentId = null, displayName = folder.displayName)
        mutableState.update { current ->
            current.copy(
                pinnedFolders = folders,
                activeFolder = ActiveFolderState(
                    folder = folder,
                    breadcrumbs = listOf(rootCrumb),
                    isLoading = true
                )
            )
        }
        loadActiveFolderEntries(treeUriString, null, gen)
    }

    /**
     * Restores an active folder and optional subfolder breadcrumb stack after configuration change
     * without rewriting `lastOpenedEpochMillis` on disk.
     */
    suspend fun restoreActiveFolder(
        treeUriString: String,
        rootDisplayName: String,
        breadcrumbs: List<FolderBreadcrumb>
    ) {
        val gen = folderLoadGeneration.incrementAndGet()
        val folders = storage.listPinnedFolders()
        val folder = folders.firstOrNull { it.treeUriString == treeUriString }
            ?: PinnedFolder(treeUriString, rootDisplayName, 0L, 0L, isPinned = false)
        val safeCrumbs = breadcrumbs.ifEmpty { listOf(FolderBreadcrumb(null, folder.displayName)) }
        if (folderLoadGeneration.get() != gen) return

        mutableState.update { current ->
            current.copy(
                activeFolder = ActiveFolderState(
                    folder = folder,
                    breadcrumbs = safeCrumbs,
                    isLoading = true
                )
            )
        }
        loadActiveFolderEntries(treeUriString, safeCrumbs.last().documentId, gen)
    }

    suspend fun openSubfolder(item: FolderItem) {
        if (!item.isDirectory) return
        val gen = folderLoadGeneration.incrementAndGet()
        var targetTreeUri: String? = null
        mutableState.update { current ->
            val active = current.activeFolder ?: return@update current
            targetTreeUri = active.folder.treeUriString
            val nextCrumbs = active.breadcrumbs + FolderBreadcrumb(item.documentId, item.displayName)
            current.copy(
                activeFolder = active.copy(
                    breadcrumbs = nextCrumbs,
                    items = emptyList(),
                    isLoading = true,
                    errorKind = null
                )
            )
        }
        val treeUri = targetTreeUri ?: return
        loadActiveFolderEntries(treeUri, item.documentId, gen)
    }

    suspend fun navigateUpInFolder(): Boolean {
        val gen = folderLoadGeneration.incrementAndGet()
        var targetTreeUri: String? = null
        var parentDocId: String? = null
        var navigated = false
        mutableState.update { current ->
            val active = current.activeFolder ?: return@update current
            if (!active.canNavigateUp) return@update current
            val parentCrumbs = active.breadcrumbs.dropLast(1)
            targetTreeUri = active.folder.treeUriString
            parentDocId = parentCrumbs.lastOrNull()?.documentId
            navigated = true
            current.copy(
                activeFolder = active.copy(
                    breadcrumbs = parentCrumbs,
                    items = emptyList(),
                    isLoading = true,
                    errorKind = null
                )
            )
        }
        if (!navigated) return false
        val treeUri = targetTreeUri ?: return false
        loadActiveFolderEntries(treeUri, parentDocId, gen)
        return true
    }

    fun closeActiveFolder() {
        folderLoadGeneration.incrementAndGet()
        mutableState.update { it.copy(activeFolder = null) }
    }

    suspend fun toggleFolderPin(folder: PinnedFolder) {
        storage.setFolderPinned(folder.treeUriString, !folder.isPinned)
        refresh()
    }

    suspend fun removeFolder(treeUriString: String) {
        storage.removeFolder(treeUriString)
        mutableState.update { current ->
            val nextActive = if (current.activeFolder?.folder?.treeUriString == treeUriString) {
                folderLoadGeneration.incrementAndGet()
                null
            } else {
                current.activeFolder
            }
            current.copy(activeFolder = nextActive)
        }
        refresh()
    }

    suspend fun removeRecentDocument(uriString: String) {
        storage.removeRecentDocument(uriString)
        refresh()
    }

    suspend fun discardRecoverySnapshot(key: String) {
        storage.clearRecoverySnapshot(key)
        refresh()
    }

    suspend fun createMarkdownInActiveFolder(fileName: String, initialContent: String): Result<LoadedDocument> {
        val active = mutableState.value.activeFolder
            ?: return Result.failure(IllegalStateException("No active folder selected"))
        val created = storage.createMarkdownInFolder(
            treeUriString = active.folder.treeUriString,
            parentDocumentId = active.currentDocumentId,
            parentDisplayName = active.currentFolderName,
            fileName = fileName,
            initialContent = initialContent
        )
        if (created.isSuccess) {
            val gen = folderLoadGeneration.incrementAndGet()
            loadActiveFolderEntries(active.folder.treeUriString, active.currentDocumentId, gen)
            refresh()
        }
        return created
    }

    private suspend fun loadActiveFolderEntries(treeUriString: String, folderDocumentId: String?, gen: Long) {
        val result = storage.listFolderItems(treeUriString, folderDocumentId)
        if (folderLoadGeneration.get() != gen) return
        mutableState.update { current ->
            val active = current.activeFolder ?: return@update current
            if (active.folder.treeUriString != treeUriString || active.currentDocumentId != folderDocumentId) {
                return@update current
            }
            val updated = result.fold(
                onSuccess = { items ->
                    active.copy(items = items, isLoading = false, errorKind = null)
                },
                onFailure = { err ->
                    val kind = if (err is SecurityException) {
                        FolderErrorKind.PERMISSION_EXPIRED
                    } else {
                        FolderErrorKind.IO_FAILURE
                    }
                    active.copy(items = emptyList(), isLoading = false, errorKind = kind)
                }
            )
            current.copy(activeFolder = updated)
        }
    }
}
