package app.linum.core.storage

import app.linum.core.model.PinnedFolder
import app.linum.core.model.RecentDocument
import app.linum.core.model.ScrollAnchor
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Durable, zero-dependency binary store (`LNWI` v1) for recent documents and folder history /
 * pinned folders under `filesDir/workspace/index.lnwi`.
 *
 * Writes transactionally before committing in-memory state, enforces strict file-size and
 * framing limits, and quarantines corrupt index files safely on startup.
 */
class WorkspaceIndexStore(
    private val indexFile: File,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private var loaded: Boolean = false
    private val recentDocuments = mutableListOf<RecentDocument>()
    private val folders = mutableListOf<PinnedFolder>()

    suspend fun listRecentDocuments(): List<RecentDocument> = mutex.withLock {
        ensureLoadedLocked()
        recentDocuments.toList()
    }

    suspend fun recordRecentDocument(
        uriString: String,
        displayName: String,
        parentFolderName: String? = null,
        anchor: ScrollAnchor? = null
    ): RecentDocument = mutex.withLock {
        ensureLoadedLocked()
        val now = clockMillis().coerceAtLeast(0L)
        val existing = recentDocuments.firstOrNull { it.uriString == uriString }
        val resolvedFolder = parentFolderName ?: existing?.parentFolderName
        val resolvedAnchor = anchor ?: existing?.lastAnchor ?: ScrollAnchor(lineIndex = 0)
        val entry = RecentDocument(
            uriString = uriString,
            displayName = displayName,
            lastOpenedEpochMillis = now,
            parentFolderName = resolvedFolder,
            lastAnchor = resolvedAnchor
        )
        val nextRecents = recentDocuments.filterNot { it.uriString == uriString }.toMutableList()
        nextRecents.add(0, entry)
        if (nextRecents.size > MAX_RECENT_DOCUMENTS) {
            nextRecents.subList(MAX_RECENT_DOCUMENTS, nextRecents.size).clear()
        }
        commitLocked(nextRecents, folders)
        entry
    }

    suspend fun updateRecentAnchor(uriString: String, anchor: ScrollAnchor) = mutex.withLock {
        ensureLoadedLocked()
        val idx = recentDocuments.indexOfFirst { it.uriString == uriString }
        if (idx >= 0) {
            val nextRecents = recentDocuments.toMutableList()
            nextRecents[idx] = nextRecents[idx].copy(lastAnchor = anchor)
            commitLocked(nextRecents, folders)
        }
    }

    suspend fun removeRecentDocument(uriString: String) = mutex.withLock {
        ensureLoadedLocked()
        if (recentDocuments.any { it.uriString == uriString }) {
            val nextRecents = recentDocuments.filterNot { it.uriString == uriString }
            commitLocked(nextRecents, folders)
        }
    }

    suspend fun listFolders(): List<PinnedFolder> = mutex.withLock {
        ensureLoadedLocked()
        folders.toList()
    }

    suspend fun recordFolderOpened(
        treeUriString: String,
        displayName: String,
        pinByDefault: Boolean = false
    ): PinnedFolder = mutex.withLock {
        ensureLoadedLocked()
        val now = clockMillis().coerceAtLeast(0L)
        val existing = folders.firstOrNull { it.treeUriString == treeUriString }
        val updated = PinnedFolder(
            treeUriString = treeUriString,
            displayName = displayName,
            pinnedAtEpochMillis = existing?.pinnedAtEpochMillis ?: now,
            lastOpenedEpochMillis = now,
            isPinned = existing?.isPinned ?: pinByDefault
        )
        val nextFolders = folders.filterNot { it.treeUriString == treeUriString }.toMutableList()
        nextFolders.add(updated)
        sortAndTrimFolders(nextFolders)
        commitLocked(recentDocuments, nextFolders)
        updated
    }

    suspend fun setFolderPinned(treeUriString: String, pinned: Boolean) = mutex.withLock {
        ensureLoadedLocked()
        val idx = folders.indexOfFirst { it.treeUriString == treeUriString }
        if (idx >= 0) {
            val current = folders[idx]
            val nextFolders = folders.toMutableList()
            nextFolders[idx] = current.copy(
                isPinned = pinned,
                pinnedAtEpochMillis = if (pinned && !current.isPinned) {
                    clockMillis().coerceAtLeast(0L)
                } else {
                    current.pinnedAtEpochMillis
                }
            )
            sortAndTrimFolders(nextFolders)
            commitLocked(recentDocuments, nextFolders)
        }
    }

    suspend fun removeFolder(treeUriString: String) = mutex.withLock {
        ensureLoadedLocked()
        if (folders.any { it.treeUriString == treeUriString }) {
            val nextFolders = folders.filterNot { it.treeUriString == treeUriString }
            commitLocked(recentDocuments, nextFolders)
        }
    }

    private fun sortAndTrimFolders(list: MutableList<PinnedFolder>) {
        list.sortWith(
            compareByDescending<PinnedFolder> { it.isPinned }
                .thenByDescending { it.lastOpenedEpochMillis }
        )
        while (list.size > MAX_FOLDERS) {
            val unpinnedIdx = list.indexOfLast { !it.isPinned }
            if (unpinnedIdx >= 0) {
                list.removeAt(unpinnedIdx)
            } else {
                list.removeAt(list.lastIndex)
            }
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        indexFile.parentFile?.let(AtomicFileOps::pruneOrphanedTempFiles)
        if (!indexFile.exists()) return
        try {
            val fileLen = indexFile.length()
            if (fileLen <= 0L || fileLen > MAX_INDEX_FILE_BYTES) {
                throw IOException("LNWI index file size out of bounds: $fileLen")
            }
            val bytes = indexFile.readBytes()
            val (loadedRecents, loadedFolders) = decode(bytes)
            recentDocuments.clear()
            recentDocuments.addAll(loadedRecents)
            folders.clear()
            folders.addAll(loadedFolders)
            sortAndTrimFolders(folders)
        } catch (_: IOException) {
            quarantineCorruptIndexLocked()
        } catch (_: IllegalArgumentException) {
            quarantineCorruptIndexLocked()
        }
    }

    private fun quarantineCorruptIndexLocked() {
        val backup = File(indexFile.parentFile, "${indexFile.name}.corrupt")
        try {
            Files.move(indexFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            indexFile.delete()
        }
        recentDocuments.clear()
        folders.clear()
    }

    private fun commitLocked(nextRecents: List<RecentDocument>, nextFolders: List<PinnedFolder>) {
        AtomicFileOps.writeAtomic(indexFile) { rawOut ->
            val buffered = BufferedOutputStream(rawOut, 8 * 1024)
            writeTo(buffered, nextRecents, nextFolders)
            buffered.flush()
        }
        if (nextRecents !== recentDocuments) {
            recentDocuments.clear()
            recentDocuments.addAll(nextRecents)
        }
        if (nextFolders !== folders) {
            folders.clear()
            folders.addAll(nextFolders)
        }
    }

    companion object {
        private val MAGIC = byteArrayOf('L'.code.toByte(), 'N'.code.toByte(), 'W'.code.toByte(), 'I'.code.toByte())
        private const val WIRE_VERSION: Int = 1
        const val MAX_RECENT_DOCUMENTS: Int = 30
        const val MAX_FOLDERS: Int = 25
        private const val MAX_STRING_BYTES: Int = 8_192
        internal const val MAX_INDEX_FILE_BYTES: Long = 2L * 1024L * 1024L

        internal fun encode(recents: List<RecentDocument>, folders: List<PinnedFolder>): ByteArray {
            val out = ByteArrayOutputStream(512)
            writeTo(out, recents, folders)
            return out.toByteArray()
        }

        private fun writeTo(out: OutputStream, recents: List<RecentDocument>, folders: List<PinnedFolder>) {
            out.write(MAGIC)
            LittleEndianIo.writeU16(out, WIRE_VERSION)
            LittleEndianIo.writeU16(out, 0)
            LittleEndianIo.writeI32(out, recents.size)
            for (doc in recents) {
                LittleEndianIo.writeString(out, doc.uriString, MAX_STRING_BYTES, "LNWI uri")
                LittleEndianIo.writeString(out, doc.displayName, MAX_STRING_BYTES, "LNWI displayName")
                LittleEndianIo.writeI64(out, doc.lastOpenedEpochMillis)
                writeNullableString(out, doc.parentFolderName)
                LittleEndianIo.writeI32(out, doc.lastAnchor.lineIndex)
                LittleEndianIo.writeF32(out, doc.lastAnchor.lineProgressFraction)
            }
            LittleEndianIo.writeI32(out, folders.size)
            for (folder in folders) {
                LittleEndianIo.writeString(out, folder.treeUriString, MAX_STRING_BYTES, "LNWI treeUri")
                LittleEndianIo.writeString(out, folder.displayName, MAX_STRING_BYTES, "LNWI folderName")
                LittleEndianIo.writeI64(out, folder.pinnedAtEpochMillis)
                LittleEndianIo.writeI64(out, folder.lastOpenedEpochMillis)
                out.write(if (folder.isPinned) 1 else 0)
            }
        }

        internal fun decode(bytes: ByteArray): Pair<List<RecentDocument>, List<PinnedFolder>> {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            requireRemaining(buf, 12)
            val magic = ByteArray(4)
            buf.get(magic)
            if (!magic.contentEquals(MAGIC)) throw IOException("Invalid LNWI magic")
            val version = buf.short.toInt() and 0xFFFF
            if (version != WIRE_VERSION) throw IOException("Unsupported LNWI version: $version")
            val flags = buf.short.toInt() and 0xFFFF
            if (flags != 0) throw IOException("Unsupported LNWI flags: $flags")

            val recentCount = readBoundedCount(buf, MAX_RECENT_DOCUMENTS)
            val recents = ArrayList<RecentDocument>(recentCount)
            repeat(recentCount) {
                val uri = readNonBlankString(bytes, buf, "LNWI uri")
                val name = readNonBlankString(bytes, buf, "LNWI displayName")
                val lastOpened = readNonNegativeI64(buf)
                val folderName = readNullableString(bytes, buf)
                val anchorLine = readNonNegativeI32(buf)
                requireRemaining(buf, 4)
                val anchorFrac = buf.float
                if (!anchorFrac.isFinite() || anchorFrac !in 0f..1f) {
                    throw IOException("Invalid LNWI anchor fraction: $anchorFrac")
                }
                recents.add(
                    RecentDocument(
                        uriString = uri,
                        displayName = name,
                        lastOpenedEpochMillis = lastOpened,
                        parentFolderName = folderName,
                        lastAnchor = ScrollAnchor(anchorLine, anchorFrac)
                    )
                )
            }

            val folderCount = readBoundedCount(buf, MAX_FOLDERS)
            val folders = ArrayList<PinnedFolder>(folderCount)
            repeat(folderCount) {
                val uri = readNonBlankString(bytes, buf, "LNWI treeUri")
                val name = readNonBlankString(bytes, buf, "LNWI folderName")
                val pinnedAt = readNonNegativeI64(buf)
                val lastOpened = readNonNegativeI64(buf)
                requireRemaining(buf, 1)
                val pinnedFlag = buf.get().toInt() and 0xFF
                if (pinnedFlag != 0 && pinnedFlag != 1) throw IOException("Invalid pinned flag: $pinnedFlag")
                folders.add(
                    PinnedFolder(
                        treeUriString = uri,
                        displayName = name,
                        pinnedAtEpochMillis = pinnedAt,
                        lastOpenedEpochMillis = lastOpened,
                        isPinned = pinnedFlag == 1
                    )
                )
            }
            if (buf.remaining() != 0) {
                throw IOException("Trailing ${buf.remaining()} unread bytes in LNWI index")
            }
            return recents to folders
        }

        private fun writeNullableString(out: OutputStream, value: String?) {
            if (value == null) {
                out.write(0)
            } else {
                out.write(1)
                LittleEndianIo.writeString(out, value, MAX_STRING_BYTES, "LNWI parentFolder")
            }
        }

        private fun requireRemaining(buf: ByteBuffer, count: Int) {
            if (count < 0 || buf.remaining() < count) throw IOException("Unexpected EOF in LNWI index")
        }

        private fun readNonNegativeI32(buf: ByteBuffer): Int {
            requireRemaining(buf, 4)
            val v = buf.int
            if (v < 0) throw IOException("Negative integer in LNWI index: $v")
            return v
        }

        private fun readNonNegativeI64(buf: ByteBuffer): Long {
            requireRemaining(buf, 8)
            val v = buf.long
            if (v < 0L) throw IOException("Negative timestamp in LNWI index: $v")
            return v
        }

        private fun readBoundedCount(buf: ByteBuffer, max: Int): Int {
            val count = readNonNegativeI32(buf)
            if (count > max) throw IOException("LNWI count $count exceeds limit $max")
            return count
        }

        private fun readNonBlankString(rawBytes: ByteArray, buf: ByteBuffer, label: String): String {
            val value = LittleEndianIo.readUtf8Strict(rawBytes, buf, MAX_STRING_BYTES, label)
            if (value.isBlank()) throw IOException("Blank string in $label")
            return value
        }

        private fun readNullableString(rawBytes: ByteArray, buf: ByteBuffer): String? {
            requireRemaining(buf, 1)
            return when (val tag = buf.get().toInt() and 0xFF) {
                0 -> null
                1 -> LittleEndianIo.readUtf8Strict(rawBytes, buf, MAX_STRING_BYTES, "LNWI parentFolder")
                else -> throw IOException("Invalid nullable tag in LNWI index: $tag")
            }
        }
    }
}
