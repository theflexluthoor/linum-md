package app.linum.core.storage

import android.content.Context
import app.linum.core.model.ZoomState
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Crash-safe local persistence for reading preferences (starting with typographic [ZoomState]).
 *
 * Uses a compact 12-byte little-endian `LNRP` v1 binary file written via [AtomicFileOps]
 * (`fsync` + atomic sibling rename) with latest-wins write coalescing so rapid consecutive zoom
 * gestures never write out of order or trigger redundant `fsync` storms.
 */
class ReaderPreferencesStore(private val prefsFile: File) {

    constructor(appContext: Context) : this(File(appContext.filesDir, DEFAULT_RELATIVE_PATH))

    private val mutex = Mutex()
    private val pendingZoom = AtomicReference<ZoomState?>(null)
    private var prunedOrphansOnce: Boolean = false

    /**
     * Loads the persisted canonical [ZoomState], returning any queued newer zoom if a save is
     * pending and falling back gracefully to `1.0x` if absent, oversized, or corrupted.
     */
    suspend fun loadZoom(): ZoomState = withContext(Dispatchers.IO) {
        mutex.withLock {
            pendingZoom.get()?.let { return@withLock it }
            pruneOrphansOnceLocked()
            if (!prefsFile.exists() || !prefsFile.isFile) {
                return@withLock ZoomState()
            }
            if (prefsFile.length() != RECORD_SIZE_BYTES.toLong()) {
                return@withLock ZoomState()
            }
            try {
                val raw = readExactRecordBytes(prefsFile) ?: return@withLock ZoomState()
                decodeZoom(raw) ?: ZoomState()
            } catch (_: IOException) {
                ZoomState()
            } catch (_: SecurityException) {
                ZoomState()
            }
        }
    }

    /**
     * Records [zoom] synchronously on the caller thread in submission order and schedules a
     * latest-wins durable background write on [scope].
     */
    fun enqueueZoomSave(zoom: ZoomState, scope: CoroutineScope): Job {
        pendingZoom.set(ZoomState(zoom.clampedScale))
        return scope.launch {
            drainPendingZoomSaves()
        }
    }

    /**
     * Atomically persists [zoom] to private app storage, coalescing any newer concurrent writes.
     */
    suspend fun saveZoom(zoom: ZoomState): Result<Unit> {
        pendingZoom.set(ZoomState(zoom.clampedScale))
        return drainPendingZoomSaves()
    }

    private suspend fun drainPendingZoomSaves(): Result<Unit> = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            runSuspendCatching {
                pruneOrphansOnceLocked()
                while (true) {
                    val next = pendingZoom.getAndSet(null) ?: break
                    AtomicFileOps.writeAtomic(prefsFile) { out ->
                        out.write(MAGIC)
                        LittleEndianIo.writeI32(out, FORMAT_VERSION)
                        LittleEndianIo.writeF32(out, next.clampedScale)
                    }
                }
            }
        }
    }

    private fun pruneOrphansOnceLocked() {
        if (prunedOrphansOnce) return
        prunedOrphansOnce = true
        val parent = prefsFile.parentFile ?: return
        if (!parent.exists() || !parent.isDirectory) return
        val ownTempPrefix = ".${prefsFile.name}.tmp."
        parent.listFiles { file ->
            file.isFile && file.name.startsWith(ownTempPrefix)
        }?.forEach { stale ->
            stale.delete()
        }
    }

    private fun readExactRecordBytes(file: File): ByteArray? {
        val buf = ByteArray(RECORD_SIZE_BYTES + 1)
        var total = 0
        FileInputStream(file).use { input ->
            while (total < buf.size) {
                val read = input.read(buf, total, buf.size - total)
                if (read < 0) break
                total += read
            }
        }
        if (total != RECORD_SIZE_BYTES) return null
        return buf.copyOf(RECORD_SIZE_BYTES)
    }

    private fun decodeZoom(raw: ByteArray): ZoomState? {
        if (raw.size != RECORD_SIZE_BYTES) return null
        for (i in MAGIC.indices) {
            if (raw[i] != MAGIC[i]) return null
        }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(MAGIC.size)
        val version = buf.int
        if (version != FORMAT_VERSION) return null
        val scale = java.lang.Float.intBitsToFloat(buf.int)
        if (!scale.isFinite()) return null
        return ZoomState(ZoomState(scale).clampedScale)
    }

    private companion object {
        const val DEFAULT_RELATIVE_PATH: String = "prefs/reader_prefs.bin"
        val MAGIC: ByteArray = byteArrayOf('L'.code.toByte(), 'N'.code.toByte(), 'R'.code.toByte(), 'P'.code.toByte())
        const val FORMAT_VERSION: Int = 1
        const val RECORD_SIZE_BYTES: Int = 12
    }
}
