package app.linum.core.storage

import app.linum.core.model.RecoverySnapshot
import app.linum.core.model.ScrollAnchor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageCoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun atomicFileOpsWritesUtf8StripsBomFlagsLossyUtf8AndEnforcesSizeLimit() {
        val target = File(tempFolder.root, "sub/doc.md")
        AtomicFileOps.writeAtomicUtf8(target, "# Лён 🌿\nТекст")
        assertEquals("# Лён 🌿\nТекст", target.readText(StandardCharsets.UTF_8))

        // Overwrite atomically and verify no leftover temp files.
        AtomicFileOps.writeAtomicUtf8(target, "Updated")
        assertEquals("Updated", target.readText(StandardCharsets.UTF_8))
        val siblings = target.parentFile!!.listFiles().orEmpty()
        assertEquals(1, siblings.size)

        // BOM stripping and BOM-only file
        val bomBytes = "\uFEFF# Hello".toByteArray(StandardCharsets.UTF_8)
        val decodedBom = AtomicFileOps.readUtf8BoundedWithStatus(ByteArrayInputStream(bomBytes))
        assertEquals("# Hello", decodedBom.text)
        assertFalse(decodedBom.hadInvalidUtf8)

        val bomOnly = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals("", AtomicFileOps.readUtf8Bounded(ByteArrayInputStream(bomOnly)))

        // Invalid UTF-8 bytes are flagged as lossy while remaining readable.
        val badBytes = byteArrayOf(0x41, 0xFF.toByte(), 0x42)
        val decodedBad = AtomicFileOps.readUtf8BoundedWithStatus(ByteArrayInputStream(badBytes))
        assertTrue(decodedBad.hadInvalidUtf8)
        assertTrue(decodedBad.text.startsWith("A"))

        // Exact maxBytes succeeds; maxBytes + 1 fails.
        assertEquals("12345", AtomicFileOps.readUtf8Bounded(ByteArrayInputStream("12345".toByteArray()), 5L))
        assertThrows(IOException::class.java) {
            AtomicFileOps.readUtf8Bounded(ByteArrayInputStream("123456".toByteArray()), 5L)
        }
    }

    @Test
    fun workspaceIndexPersistsTrimsQuarantinesCorruptAndRejectsBadBinaryPayloads() = runTest {
        var now = 1_000L
        val indexFile = File(tempFolder.root, "workspace/index.lnwi")
        val store = WorkspaceIndexStore(indexFile) { now }

        store.recordRecentDocument("content://doc/1", "first.md", "Notes")
        now = 2_000L
        store.recordRecentDocument("content://doc/2", "second.md", "Work")
        store.updateRecentAnchor("content://doc/1", ScrollAnchor(42, 0.5f))
        // Explicit reset to ScrollAnchor(0, 0f) overrides preserved anchor.
        store.recordRecentDocument("content://doc/1", "first.md", anchor = null)
        assertEquals(ScrollAnchor(42, 0.5f), store.listRecentDocuments().first().lastAnchor)
        store.recordRecentDocument("content://doc/1", "first.md", anchor = ScrollAnchor(0, 0f))
        assertEquals(ScrollAnchor(0, 0f), store.listRecentDocuments().first().lastAnchor)

        // Pin ordering and trimming cap (> 25 folders preserves pinned entries).
        for (i in 1..25) {
            now += 10L
            store.recordFolderOpened("content://tree/p$i", "Pinned $i", pinByDefault = true)
        }
        now += 10L
        store.recordFolderOpened("content://tree/unpinned", "Unpinned", pinByDefault = false)
        assertEquals(WorkspaceIndexStore.MAX_FOLDERS, store.listFolders().size)
        assertTrue(store.listFolders().all { it.isPinned })

        // Quarantines corrupt index even when a `.corrupt` backup already exists.
        val corruptBackup = File(indexFile.parentFile, "${indexFile.name}.corrupt")
        corruptBackup.writeBytes(byteArrayOf(0x01))
        indexFile.writeBytes(byteArrayOf(0x00, 0x01, 0x02))
        val afterCorrupt = WorkspaceIndexStore(indexFile) { now }
        assertEquals(emptyList<Any>(), afterCorrupt.listRecentDocuments())
        assertEquals(emptyList<Any>(), afterCorrupt.listFolders())

        // Adversarial LNWI binary payloads rejected cleanly.
        assertThrows(IOException::class.java) { WorkspaceIndexStore.decode("NOPE".toByteArray()) }
        assertThrows(IOException::class.java) {
            val buf = ByteArrayOutputStream().apply {
                write("LNWI".toByteArray())
                LittleEndianIo.writeU16(this, 99)
                LittleEndianIo.writeU16(this, 0)
                LittleEndianIo.writeI32(this, 0)
            }.toByteArray()
            WorkspaceIndexStore.decode(buf)
        }
        // NaN anchorFrac rejected as IOException.
        val nanPayload = ByteArrayOutputStream().apply {
            write("LNWI".toByteArray())
            LittleEndianIo.writeU16(this, 1)
            LittleEndianIo.writeU16(this, 0)
            LittleEndianIo.writeI32(this, 1)
            LittleEndianIo.writeString(this, "content://doc/1", 8_192, "u")
            LittleEndianIo.writeString(this, "a.md", 8_192, "n")
            LittleEndianIo.writeI64(this, 1L)
            write(0)
            LittleEndianIo.writeI32(this, 0)
            LittleEndianIo.writeF32(this, Float.NaN)
            LittleEndianIo.writeI32(this, 0)
        }.toByteArray()
        assertThrows(IOException::class.java) { WorkspaceIndexStore.decode(nanPayload) }
    }

    @Test
    fun recoveryJournalProtectsJustSavedFileRejectsMismatchedFilenamesAndRoundtrips() = runTest {
        val dir = File(tempFolder.root, "recovery")
        val journal = RecoveryJournal(dir)
        val key = RecoveryJournal.keyForUri("content://com.example/doc/42")
        assertTrue(key.startsWith("uri_"))

        // Save > 20 files with equal mtime; the newest saved file must NEVER be evicted.
        for (i in 1..23) {
            val snap = RecoverySnapshot(
                key = "draft_$i",
                targetUriString = null,
                displayName = "Draft $i.md",
                content = "# Draft $i",
                updatedAtEpochMillis = i.toLong()
            )
            assertTrue(journal.save(snap).isSuccess)
            File(dir, "draft_$i.lnrj").setLastModified(1_000_000L)
        }
        val finalSnap = RecoverySnapshot(key, "content://com.example/doc/42", "Keep.md", "# Keep", 9_999L)
        assertTrue(journal.save(finalSnap).isSuccess)
        assertEquals(finalSnap, journal.find(key))
        assertEquals(RecoveryJournal.MAX_RECOVERY_FILES, journal.listAll().size)

        // Mismatched filename vs embedded key is detected and purged cleanly.
        val mismatched = File(dir, "wrong_name.lnrj")
        mismatched.writeBytes(RecoveryJournal.encode(finalSnap))
        val listed = journal.listAll()
        assertFalse(mismatched.exists())
        assertTrue(listed.any { it.key == key })

        journal.clear(key)
        assertNull(journal.find(key))
    }

    @Test
    fun safUriUtilsMatchesTreeDependenciesAndExtractsLeafNames() {
        val authority = "content://com.android.externalstorage.documents"
        val tree = "$authority/tree/primary%3ADocuments%2FNotes"
        val child = "$tree/document/primary%3ADocuments%2FNotes%2Fspec.md"
        val otherTree = "$authority/tree/primary%3ADownload/document/primary%3ADownload%2Fother.md"
        val otherAuthority = "content://com.example.cloud/tree/primary%3ADocuments%2FNotes/document/1"

        assertTrue(SafUriUtils.isDocumentUriUnderTree(child, tree))
        assertFalse(SafUriUtils.isDocumentUriUnderTree(otherTree, tree))
        assertFalse(SafUriUtils.isDocumentUriUnderTree(otherAuthority, tree))

        assertEquals("Notes", SafUriUtils.leafNameFromDocumentId("primary:Documents/Notes"))
        val encodedCyrillic = "primary%3ADocuments%2F%D0%97%D0%B0%D0%BC%D0%B5%D1%82%D0%BA%D0%B8"
        assertEquals("Заметки", SafUriUtils.leafNameFromDocumentId(encodedCyrillic))
        assertNull(SafUriUtils.leafNameFromDocumentId("primary:"))
    }
}
