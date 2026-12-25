package app.linum.core.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlinx.coroutines.CancellationException

/**
 * Result of bounded UTF-8 decoding indicating whether lossy replacement occurred on invalid bytes.
 */
data class DecodedUtf8Text(val text: String, val hadInvalidUtf8: Boolean)

/**
 * Durable, crash-safe file utilities with `fsync`, best-effort parent directory sync,
 * atomic sibling rename, and bounded UTF-8 decoding.
 */
object AtomicFileOps {
    /** Upper bound for a single local Markdown document read or written (32 MiB OOM guard). */
    const val MAX_DOCUMENT_BYTES: Long = 32L * 1024L * 1024L

    private const val STREAM_BUFFER_BYTES: Int = 16 * 1024
    private const val TEMP_PREFIX: String = "."
    private const val TEMP_MARKER: String = ".tmp."

    /**
     * Streaming atomic write: writes into a unique sibling temp file, flushes and `fsync`s the
     * file, atomically replaces [target], and best-effort `fsync`s the parent directory.
     */
    fun writeAtomic(target: File, writer: (OutputStream) -> Unit) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Failed to create parent directory: ${parent.absolutePath}")
        }
        val tempFile = File(parent, "$TEMP_PREFIX${target.name}$TEMP_MARKER${UUID.randomUUID()}")
        try {
            FileOutputStream(tempFile).use { fos ->
                writer(fos)
                fos.flush()
                fos.fd.sync()
            }
            moveReplacing(tempFile, target)
            if (parent != null) {
                syncDirectoryBestEffort(parent)
            }
        } catch (err: Throwable) {
            tempFile.delete()
            throw err
        }
    }

    /**
     * Atomically writes [bytes] to [target].
     */
    fun writeAtomicBytes(target: File, bytes: ByteArray) {
        writeAtomic(target) { out -> out.write(bytes) }
    }

    /**
     * Atomically writes UTF-8 [content] to [target].
     */
    fun writeAtomicUtf8(target: File, content: String) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size.toLong() > MAX_DOCUMENT_BYTES) {
            throw IOException("Document size (${bytes.size} bytes) exceeds limit ($MAX_DOCUMENT_BYTES bytes)")
        }
        writeAtomicBytes(target, bytes)
    }

    /**
     * Reads [input] up to [maxBytes], strips any UTF-8 BOM at the byte level, and decodes without
     * copying the backing buffer. Signals [DecodedUtf8Text.hadInvalidUtf8] if lossy fallback was used.
     */
    fun readUtf8BoundedWithStatus(input: InputStream, maxBytes: Long = MAX_DOCUMENT_BYTES): DecodedUtf8Text {
        val out = ExposedByteArrayOutputStream()
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("Document exceeds maximum supported size of $maxBytes bytes")
            }
            out.write(buffer, 0, read)
        }
        val raw = out.rawBuffer()
        val size = out.size()
        val hasBom = size >= 3 &&
            raw[0] == 0xEF.toByte() &&
            raw[1] == 0xBB.toByte() &&
            raw[2] == 0xBF.toByte()
        val offset = if (hasBom) 3 else 0
        val length = size - offset
        return decodeUtf8Slice(raw, offset, length)
    }

    /**
     * Reads [input] up to [maxBytes] and returns the decoded UTF-8 string (stripping any BOM).
     */
    fun readUtf8Bounded(input: InputStream, maxBytes: Long = MAX_DOCUMENT_BYTES): String =
        readUtf8BoundedWithStatus(input, maxBytes).text

    /**
     * Sweeps orphaned temp files left behind by hard power cuts in [directory].
     */
    fun pruneOrphanedTempFiles(directory: File) {
        if (!directory.exists() || !directory.isDirectory) return
        directory.listFiles { file ->
            file.isFile && file.name.startsWith(TEMP_PREFIX) && file.name.contains(TEMP_MARKER)
        }?.forEach { stale ->
            stale.delete()
        }
    }

    private fun decodeUtf8Slice(bytes: ByteArray, offset: Int, length: Int): DecodedUtf8Text {
        if (length == 0) return DecodedUtf8Text(text = "", hadInvalidUtf8 = false)
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val decoded = decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
            DecodedUtf8Text(text = decoded, hadInvalidUtf8 = false)
        } catch (_: CharacterCodingException) {
            DecodedUtf8Text(
                text = String(bytes, offset, length, StandardCharsets.UTF_8),
                hadInvalidUtf8 = true
            )
        }
    }

    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun syncDirectoryBestEffort(dir: File) {
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        } catch (_: Throwable) {
            // Directory fsync is unsupported on Windows and some virtual filesystems.
        }
    }

    private class ExposedByteArrayOutputStream : ByteArrayOutputStream(STREAM_BUFFER_BYTES) {
        fun rawBuffer(): ByteArray = buf
    }
}

/**
 * Cancellation-safe variant of [runCatching] for suspend functions: always rethrows
 * [CancellationException] so structured concurrency is never broken.
 */
internal inline fun <T> runSuspendCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (ex: Exception) {
    Result.failure(ex)
}

internal object LittleEndianIo {
    fun writeU16(out: OutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    fun writeI32(out: OutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    fun writeI64(out: OutputStream, value: Long) {
        for (shift in 0..56 step 8) {
            out.write(((value ushr shift) and 0xFFL).toInt())
        }
    }

    fun writeF32(out: OutputStream, value: Float) {
        writeI32(out, java.lang.Float.floatToRawIntBits(value))
    }

    fun writeString(out: OutputStream, value: String, maxBytes: Int, label: String) {
        val raw = value.toByteArray(StandardCharsets.UTF_8)
        if (raw.size > maxBytes) {
            throw IOException("$label string (${raw.size} bytes) exceeds limit $maxBytes")
        }
        writeI32(out, raw.size)
        out.write(raw)
    }

    fun readUtf8Strict(rawBytes: ByteArray, buf: ByteBuffer, maxBytes: Int, label: String): String {
        if (buf.remaining() < 4) throw IOException("Unexpected EOF reading $label length")
        val len = buf.int
        if (len < 0 || len > maxBytes) throw IOException("Invalid $label length: $len")
        if (buf.remaining() < len) throw IOException("Unexpected EOF reading $label payload")
        val pos = buf.position()
        buf.position(pos + len)
        if (len == 0) return ""
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(rawBytes, pos, len)).toString()
        } catch (ex: CharacterCodingException) {
            throw IOException("Invalid UTF-8 in $label", ex)
        }
    }
}
