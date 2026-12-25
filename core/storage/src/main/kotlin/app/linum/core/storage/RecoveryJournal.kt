package app.linum.core.storage

import app.linum.core.model.RecoverySnapshot
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Local write-ahead crash-recovery journal under `filesDir/recovery/` (`LNRJ` v1).
 *
 * Streams snapshots atomically (`fsync` + sibling rename) so target SAF documents are never
 * lost on battery failure or OS process death.
 */
class RecoveryJournal(private val recoveryDir: File) {
    private val mutex = Mutex()
    private var prunedOrphans: Boolean = false

    suspend fun save(snapshot: RecoverySnapshot): Result<Unit> = mutex.withLock {
        runSuspendCatching {
            pruneOrphansOnceLocked()
            val file = fileForKey(snapshot.key)
            AtomicFileOps.writeAtomic(file) { rawOut ->
                val buffered = BufferedOutputStream(rawOut, 16 * 1024)
                writeTo(buffered, snapshot)
                buffered.flush()
            }
            enforceRetentionCapLocked(protectedFileName = file.name)
        }
    }

    suspend fun find(key: String): RecoverySnapshot? = mutex.withLock {
        if (!KEY_REGEX.matches(key)) return@withLock null
        val file = fileForKey(key)
        if (!file.exists() || !file.isFile) return@withLock null
        readVerifiedSnapshotLocked(file)
    }

    suspend fun listAll(): List<RecoverySnapshot> = mutex.withLock {
        pruneOrphansOnceLocked()
        if (!recoveryDir.exists() || !recoveryDir.isDirectory) return@withLock emptyList()
        val files = recoveryDir.listFiles { file ->
            file.isFile && file.name.endsWith(FILE_EXTENSION)
        } ?: return@withLock emptyList()

        val snapshots = ArrayList<RecoverySnapshot>(files.size)
        for (file in files) {
            readVerifiedSnapshotLocked(file)?.let(snapshots::add)
        }
        snapshots.sortByDescending { it.updatedAtEpochMillis }
        snapshots
    }

    suspend fun clear(key: String) = mutex.withLock {
        if (!KEY_REGEX.matches(key)) return@withLock
        val file = fileForKey(key)
        if (file.exists()) {
            file.delete()
        }
    }

    private fun readVerifiedSnapshotLocked(file: File): RecoverySnapshot? {
        val expectedKey = file.name.removeSuffix(FILE_EXTENSION)
        return try {
            if (file.length() > AtomicFileOps.MAX_DOCUMENT_BYTES + MAX_HEADER_OVERHEAD_BYTES) {
                throw IOException("LNRJ file exceeds size cap")
            }
            val decoded = decode(file.readBytes())
            if (decoded.key != expectedKey) {
                throw IOException("LNRJ key mismatch: expected $expectedKey, found ${decoded.key}")
            }
            decoded
        } catch (_: IOException) {
            file.delete()
            null
        } catch (_: IllegalArgumentException) {
            file.delete()
            null
        }
    }

    private fun pruneOrphansOnceLocked() {
        if (prunedOrphans) return
        prunedOrphans = true
        AtomicFileOps.pruneOrphanedTempFiles(recoveryDir)
    }

    private fun enforceRetentionCapLocked(protectedFileName: String) {
        val files = recoveryDir.listFiles { file ->
            file.isFile && file.name.endsWith(FILE_EXTENSION)
        } ?: return
        if (files.size <= MAX_RECOVERY_FILES) return
        val candidates = files.filter { it.name != protectedFileName }.sortedBy { it.lastModified() }
        val excess = files.size - MAX_RECOVERY_FILES
        for (i in 0 until minOf(excess, candidates.size)) {
            candidates[i].delete()
        }
    }

    private fun fileForKey(key: String): File {
        require(KEY_REGEX.matches(key)) { "Invalid recovery key: $key" }
        return File(recoveryDir, "$key$FILE_EXTENSION")
    }

    companion object {
        private val MAGIC = byteArrayOf('L'.code.toByte(), 'N'.code.toByte(), 'R'.code.toByte(), 'J'.code.toByte())
        private const val WIRE_VERSION: Int = 1
        private const val FILE_EXTENSION = ".lnrj"
        internal const val MAX_RECOVERY_FILES = 20
        private const val MAX_META_STRING_BYTES = 8_192
        private const val MAX_HEADER_OVERHEAD_BYTES = 32_768L
        private val KEY_REGEX = Regex("^[a-z0-9_-]{1,80}$")
        private const val HEX_CHARS = "0123456789abcdef"

        /**
         * Derives a safe, deterministic filesystem key for a SAF document URI.
         */
        fun keyForUri(uriString: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(uriString.toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder(36).append("uri_")
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                hex.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
            }
            return hex.toString()
        }

        internal fun encode(snapshot: RecoverySnapshot): ByteArray {
            val out = ByteArrayOutputStream(256 + snapshot.content.length)
            writeTo(out, snapshot)
            return out.toByteArray()
        }

        private fun writeTo(out: OutputStream, snapshot: RecoverySnapshot) {
            val contentBytes = snapshot.content.toByteArray(StandardCharsets.UTF_8)
            if (contentBytes.size.toLong() > AtomicFileOps.MAX_DOCUMENT_BYTES) {
                throw IOException("Recovery snapshot content exceeds size limit")
            }
            out.write(MAGIC)
            LittleEndianIo.writeU16(out, WIRE_VERSION)
            LittleEndianIo.writeU16(out, 0)
            LittleEndianIo.writeString(out, snapshot.key, MAX_META_STRING_BYTES, "LNRJ key")
            val targetUri = snapshot.targetUriString
            if (targetUri == null) {
                out.write(0)
            } else {
                out.write(1)
                LittleEndianIo.writeString(out, targetUri, MAX_META_STRING_BYTES, "LNRJ targetUri")
            }
            LittleEndianIo.writeString(out, snapshot.displayName, MAX_META_STRING_BYTES, "LNRJ displayName")
            LittleEndianIo.writeI64(out, snapshot.updatedAtEpochMillis)
            LittleEndianIo.writeI32(out, contentBytes.size)
            out.write(contentBytes)
        }

        internal fun decode(bytes: ByteArray): RecoverySnapshot {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.remaining() < 8) throw IOException("Unexpected EOF in LNRJ header")
            val magic = ByteArray(4)
            buf.get(magic)
            if (!magic.contentEquals(MAGIC)) throw IOException("Invalid LNRJ magic")
            val version = buf.short.toInt() and 0xFFFF
            if (version != WIRE_VERSION) throw IOException("Unsupported LNRJ version: $version")
            val flags = buf.short.toInt() and 0xFFFF
            if (flags != 0) throw IOException("Unsupported LNRJ flags: $flags")

            val key = LittleEndianIo.readUtf8Strict(bytes, buf, MAX_META_STRING_BYTES, "LNRJ key")
            if (!KEY_REGEX.matches(key)) throw IOException("Invalid LNRJ key: $key")
            if (buf.remaining() < 1) throw IOException("Unexpected EOF reading LNRJ target flag")
            val targetUri = when (val hasTarget = buf.get().toInt() and 0xFF) {
                0 -> null

                1 -> LittleEndianIo.readUtf8Strict(bytes, buf, MAX_META_STRING_BYTES, "LNRJ targetUri")
                    .also { if (it.isBlank()) throw IOException("Blank LNRJ targetUri") }

                else -> throw IOException("Invalid LNRJ target flag: $hasTarget")
            }
            val displayName = LittleEndianIo.readUtf8Strict(bytes, buf, MAX_META_STRING_BYTES, "LNRJ displayName")
            if (displayName.isBlank()) throw IOException("Blank LNRJ displayName")
            if (buf.remaining() < 8) throw IOException("Unexpected EOF reading LNRJ timestamp")
            val updatedAt = buf.long
            if (updatedAt < 0L) throw IOException("Negative LNRJ timestamp: $updatedAt")
            val content = LittleEndianIo.readUtf8Strict(
                bytes,
                buf,
                AtomicFileOps.MAX_DOCUMENT_BYTES.toInt(),
                "LNRJ content"
            )
            if (buf.remaining() != 0) {
                throw IOException("Trailing ${buf.remaining()} unread bytes in LNRJ snapshot")
            }
            return RecoverySnapshot(
                key = key,
                targetUriString = targetUri,
                displayName = displayName,
                content = content,
                updatedAtEpochMillis = updatedAt
            )
        }
    }
}
