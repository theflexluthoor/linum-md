package app.linum.feature.workspace

import app.linum.core.model.FolderItem
import app.linum.core.model.LoadedDocument
import app.linum.core.model.MarkdownFileNames
import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.RecoverySnapshot
import app.linum.core.model.ScrollAnchor
import app.linum.core.storage.DocumentStorage
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceControllerTest {

    @Test
    fun managesFolderHistorySubfolderNavigationPinningCreationAndRecovery() = runTest {
        val fake = FakeDocumentStorage()
        fake.folderContents["content://tree/notes::root"] = listOf(
            FolderItem("content://tree/notes/sub", "sub_id", "Projects", isDirectory = true),
            FolderItem("content://tree/notes/intro.md", "intro_id", "Intro.md", isDirectory = false, sizeBytes = 420)
        )
        fake.folderContents["content://tree/notes::sub_id"] = listOf(
            FolderItem("content://tree/notes/sub/spec.md", "spec_id", "Spec.md", isDirectory = false, sizeBytes = 100)
        )
        fake.recovery.add(
            RecoverySnapshot("draft_1", null, "Draft.md", "# Draft", 100L)
        )

        val controller = WorkspaceController(fake)
        controller.refresh()
        assertEquals(1, controller.state.value.recoverySnapshots.size)

        controller.openFolder("content://tree/notes", "Notes")
        assertEquals(1, controller.state.value.pinnedFolders.size)
        assertEquals("Notes", controller.state.value.activeFolder?.currentFolderName)
        assertEquals(2, controller.state.value.activeFolder?.items?.size)

        val sub = controller.state.value.activeFolder!!.items.first { it.isDirectory }
        controller.openSubfolder(sub)
        assertEquals("Notes / Projects", controller.state.value.activeFolder?.breadcrumbPath)
        assertTrue(controller.state.value.activeFolder!!.canNavigateUp)
        assertEquals(1, controller.state.value.activeFolder?.items?.size)

        // Create new .md inside subfolder records exact subfolder name as parentFolderName.
        val created = controller.createMarkdownInActiveFolder("Plan", "# Plan\n")
        assertTrue(created.isSuccess)
        assertEquals("Plan.md", created.getOrThrow().displayName)
        assertEquals("Projects", controller.state.value.recentDocuments.first().parentFolderName)
        assertEquals(2, controller.state.value.activeFolder?.items?.size)

        assertTrue(controller.navigateUpInFolder())
        assertEquals("Notes", controller.state.value.activeFolder?.currentFolderName)
        assertFalse(controller.navigateUpInFolder())

        val folder = controller.state.value.pinnedFolders.first()
        controller.toggleFolderPin(folder)
        assertTrue(controller.state.value.pinnedFolders.first().isPinned)

        controller.discardRecoverySnapshot("draft_1")
        assertTrue(controller.state.value.recoverySnapshots.isEmpty())

        controller.removeFolder("content://tree/notes")
        assertNull(controller.state.value.activeFolder)
        assertTrue(controller.state.value.pinnedFolders.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun mapsPermissionAndIoErrorsAndDiscardsStaleConcurrentFolderLoads() = runTest {
        val fake = FakeDocumentStorage()
        val gateA = CompletableDeferred<Unit>()
        fake.folderGates["content://tree/a::root"] = gateA
        fake.folderContents["content://tree/a::root"] = listOf(
            FolderItem("content://tree/a/old.md", "old", "Old.md", false)
        )
        fake.folderContents["content://tree/b::root"] = listOf(
            FolderItem("content://tree/b/new.md", "new", "New.md", false)
        )

        val controller = WorkspaceController(fake)
        val jobA = launch { controller.openFolder("content://tree/a", "Folder A") }
        advanceUntilIdle()
        // While Folder A is still blocked, user taps Folder B.
        controller.openFolder("content://tree/b", "Folder B")
        assertEquals("Folder B", controller.state.value.activeFolder?.currentFolderName)
        assertEquals(1, controller.state.value.activeFolder?.items?.size)

        // Now Folder A finishes late – must NOT clobber Folder B!
        gateA.complete(Unit)
        jobA.join()
        assertEquals("Folder B", controller.state.value.activeFolder?.currentFolderName)
        assertEquals("New.md", controller.state.value.activeFolder?.items?.first()?.displayName)

        // Permission and IO errors map to typed FolderErrorKind.
        fake.folderErrors["content://tree/perm::root"] = SecurityException("expired")
        controller.openFolder("content://tree/perm", "Perm")
        assertEquals(FolderErrorKind.PERMISSION_EXPIRED, controller.state.value.activeFolder?.errorKind)

        fake.folderErrors["content://tree/io::root"] = IOException("disk error")
        controller.openFolder("content://tree/io", "IO")
        assertEquals(FolderErrorKind.IO_FAILURE, controller.state.value.activeFolder?.errorKind)
    }

    private class FakeDocumentStorage : DocumentStorage {
        val recents = mutableListOf<RecentDocument>()
        val folders = mutableListOf<PinnedFolder>()
        val recovery = mutableListOf<RecoverySnapshot>()
        val folderContents = mutableMapOf<String, List<FolderItem>>()
        val folderErrors = mutableMapOf<String, Exception>()
        val folderGates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun readDocument(uriString: String): Result<LoadedDocument> =
            Result.success(LoadedDocument(uriString, "doc.md", ""))

        override suspend fun readUtf8(uriString: String): Result<String> = Result.success("")

        override suspend fun writeAtomicUtf8(uriString: String, content: String): Result<Unit> = Result.success(Unit)

        override suspend fun createMarkdownInFolder(
            treeUriString: String,
            parentDocumentId: String?,
            parentDisplayName: String?,
            fileName: String,
            initialContent: String
        ): Result<LoadedDocument> {
            val normalized = MarkdownFileNames.normalizeOrNull(fileName)
                ?: return Result.failure(IllegalArgumentException("bad name"))
            val key = "$treeUriString::${parentDocumentId ?: "root"}"
            val uri = "$treeUriString/$normalized"
            val item = FolderItem(uri, normalized, normalized, isDirectory = false)
            folderContents[key] = folderContents[key].orEmpty() + item
            recordRecentDocument(uri, normalized, parentFolderName = parentDisplayName)
            return Result.success(LoadedDocument(uri, normalized, initialContent))
        }

        override suspend fun listFolderItems(
            treeUriString: String,
            folderDocumentId: String?
        ): Result<List<FolderItem>> {
            val key = "$treeUriString::${folderDocumentId ?: "root"}"
            folderGates[key]?.await()
            folderErrors[key]?.let { return Result.failure(it) }
            return Result.success(folderContents[key].orEmpty())
        }

        override suspend fun listRecentDocuments(): List<RecentDocument> = recents.toList()

        override suspend fun recordRecentDocument(
            uriString: String,
            displayName: String,
            parentFolderName: String?,
            anchor: ScrollAnchor?
        ) {
            recents.removeAll { it.uriString == uriString }
            recents.add(0, RecentDocument(uriString, displayName, 1L, parentFolderName, anchor ?: ScrollAnchor(0)))
        }

        override suspend fun updateRecentAnchor(uriString: String, anchor: ScrollAnchor) = Unit

        override suspend fun removeRecentDocument(uriString: String) {
            recents.removeAll { it.uriString == uriString }
        }

        override suspend fun listPinnedFolders(): List<PinnedFolder> = folders.toList()

        override suspend fun recordFolderOpened(
            treeUriString: String,
            displayName: String,
            pinByDefault: Boolean
        ): PinnedFolder {
            val existing = folders.firstOrNull { it.treeUriString == treeUriString }
            val updated = PinnedFolder(treeUriString, displayName, 1L, 1L, existing?.isPinned ?: pinByDefault)
            folders.removeAll { it.treeUriString == treeUriString }
            folders.add(0, updated)
            return updated
        }

        override suspend fun setFolderPinned(treeUriString: String, pinned: Boolean) {
            val idx = folders.indexOfFirst { it.treeUriString == treeUriString }
            if (idx >= 0) folders[idx] = folders[idx].copy(isPinned = pinned)
        }

        override suspend fun removeFolder(treeUriString: String) {
            folders.removeAll { it.treeUriString == treeUriString }
        }

        override suspend fun saveRecoverySnapshot(snapshot: RecoverySnapshot): Result<Unit> {
            recovery.removeAll { it.key == snapshot.key }
            recovery.add(snapshot)
            return Result.success(Unit)
        }

        override suspend fun findRecoverySnapshot(key: String): RecoverySnapshot? =
            recovery.firstOrNull { it.key == key }

        override suspend fun listRecoverySnapshots(): List<RecoverySnapshot> = recovery.toList()

        override suspend fun clearRecoverySnapshot(key: String) {
            recovery.removeAll { it.key == key }
        }
    }
}
