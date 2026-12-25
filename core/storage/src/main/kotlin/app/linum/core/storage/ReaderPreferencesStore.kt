package app.linum.core.storage

import android.content.Context
import app.linum.core.model.AppPreferences
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.EditorTypeface
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.ThemePreference
import app.linum.core.model.ZoomState
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Crash-safe local persistence for Linum MD user preferences (`AppPreferences`).
 *
 * Uses a compact 28-byte little-endian `LNRP` v2 binary file written via [AtomicFileOps]
 * (`fsync` + atomic sibling rename) with backwards-compatible decoding of legacy 12-byte `LNRP` v1
 * zoom-only files and linearizable latest-wins write coalescing so rapid zoom gestures and
 * Settings updates never overwrite each other out of order.
 */
class ReaderPreferencesStore(private val prefsFile: File) {

    constructor(appContext: Context) : this(File(appContext.filesDir, DEFAULT_RELATIVE_PATH))

    private val ioMutex = Mutex()
    private val stateLock = Any()

    // Protected by stateLock: never held across disk I/O.
    private var cachedFromDisk: AppPreferences? = null
    private var unpersistedBase: AppPreferences? = null
    private var inFlightWrite: AppPreferences? = null
    private var pendingFullPrefs: AppPreferences? = null
    private val pendingTransforms = ArrayList<(AppPreferences) -> AppPreferences>()
    private var hasPendingWrite: Boolean = false

    // Protected by ioMutex.
    private var prunedOrphansOnce: Boolean = false

    /**
     * Ultra-lightweight (`<= 28 B`, `< 0.1 ms`) synchronous read of the persisted theme mode for
     * `Application.onCreate()` so `AppCompatDelegate.setDefaultNightMode` runs before the first
     * Activity frame with zero day/night flicker.
     */
    fun loadThemeSyncForColdStart(): ThemePreference {
        val fastPath = synchronized(stateLock) {
            when {
                pendingFullPrefs != null -> resolveEffectiveLocked(AppPreferences()).theme
                inFlightWrite != null -> resolveEffectiveLocked(inFlightWrite!!).theme
                unpersistedBase != null -> resolveEffectiveLocked(unpersistedBase!!).theme
                cachedFromDisk != null -> resolveEffectiveLocked(cachedFromDisk!!).theme
                else -> null
            }
        }
        if (fastPath != null) return fastPath
        val disk = readFromDiskSafe()
        return synchronized(stateLock) {
            resolveEffectiveLocked(unpersistedBase ?: cachedFromDisk ?: disk).theme
        }
    }

    /**
     * Loads the full persisted canonical [AppPreferences], merging any queued in-memory updates
     * and falling back gracefully to defaults if absent, oversized, or corrupted.
     */
    suspend fun loadPreferences(): AppPreferences = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            pruneOrphansOnceLocked()
            val disk = readFromDiskSafe()
            synchronized(stateLock) {
                cachedFromDisk = disk
                resolveEffectiveLocked(disk)
            }
        }
    }

    /**
     * Loads the persisted canonical [ZoomState] (convenience projection of [loadPreferences]).
     */
    suspend fun loadZoom(): ZoomState = loadPreferences().zoom

    /**
     * Records a full [prefs] update synchronously in submission order and schedules a latest-wins
     * durable background write on [scope].
     */
    fun enqueuePreferencesSave(prefs: AppPreferences, scope: CoroutineScope): Job {
        val canonical = prefs.canonicalized()
        synchronized(stateLock) {
            pendingFullPrefs = canonical
            unpersistedBase = null
            pendingTransforms.clear()
            hasPendingWrite = true
        }
        return scope.launch {
            drainPendingSaves()
        }
    }

    /**
     * Records a partial atomic [transform] synchronously in submission order without clobbering
     * untouched fields (even if called on cold start before [loadPreferences] completes) and
     * schedules a latest-wins durable background write on [scope].
     */
    fun enqueuePreferencesUpdate(scope: CoroutineScope, transform: (AppPreferences) -> AppPreferences): Job {
        synchronized(stateLock) {
            val full = pendingFullPrefs
            if (full != null) {
                pendingFullPrefs = transform(full).canonicalized()
            } else {
                pendingTransforms.add(transform)
            }
            hasPendingWrite = true
        }
        return scope.launch {
            drainPendingSaves()
        }
    }

    /**
     * Atomically persists [prefs] to private app storage, coalescing any newer concurrent writes.
     */
    suspend fun savePreferences(prefs: AppPreferences): Result<Unit> {
        val canonical = prefs.canonicalized()
        synchronized(stateLock) {
            pendingFullPrefs = canonical
            unpersistedBase = null
            pendingTransforms.clear()
            hasPendingWrite = true
        }
        return drainPendingSaves()
    }

    /**
     * Records a [zoom] change synchronously without clobbering other preference fields (theme,
     * typefaces, column width) and schedules a latest-wins durable background write on [scope].
     */
    fun enqueueZoomSave(zoom: ZoomState, scope: CoroutineScope): Job {
        val canonicalZoom = ZoomState(zoom.clampedScale)
        return enqueuePreferencesUpdate(scope) { it.copy(zoom = canonicalZoom) }
    }

    /**
     * Atomically persists [zoom] while preserving all other fields of [AppPreferences].
     */
    suspend fun saveZoom(zoom: ZoomState): Result<Unit> {
        val canonicalZoom = ZoomState(zoom.clampedScale)
        synchronized(stateLock) {
            val full = pendingFullPrefs
            if (full != null) {
                pendingFullPrefs = full.copy(zoom = canonicalZoom)
            } else {
                pendingTransforms.add { it.copy(zoom = canonicalZoom) }
            }
            hasPendingWrite = true
        }
        return drainPendingSaves()
    }

    private suspend fun drainPendingSaves(): Result<Unit> = withContext(Dispatchers.IO + NonCancellable) {
        ioMutex.withLock {
            runSuspendCatching {
                pruneOrphansOnceLocked()
                while (true) {
                    val needsDiskBase = synchronized(stateLock) {
                        hasPendingWrite && pendingFullPrefs == null && unpersistedBase == null && cachedFromDisk == null
                    }
                    if (needsDiskBase) {
                        val loaded = readFromDiskSafe()
                        synchronized(stateLock) {
                            if (cachedFromDisk == null) cachedFromDisk = loaded
                        }
                    }

                    val nextToWrite: AppPreferences = synchronized(stateLock) {
                        if (!hasPendingWrite) return@runSuspendCatching
                        val effective = resolveEffectiveLocked(unpersistedBase ?: cachedFromDisk ?: AppPreferences())
                        pendingFullPrefs = null
                        pendingTransforms.clear()
                        hasPendingWrite = false
                        inFlightWrite = effective
                        effective
                    }

                    var writeSucceeded = false
                    try {
                        AtomicFileOps.writeAtomic(prefsFile) { out ->
                            out.write(MAGIC)
                            LittleEndianIo.writeI32(out, FORMAT_VERSION_V2)
                            LittleEndianIo.writeF32(out, nextToWrite.zoom.clampedScale)
                            LittleEndianIo.writeI32(out, nextToWrite.theme.wireId)
                            LittleEndianIo.writeI32(out, nextToWrite.readerTypeface.wireId)
                            LittleEndianIo.writeI32(out, nextToWrite.editorTypeface.wireId)
                            LittleEndianIo.writeI32(out, nextToWrite.columnWidth.wireId)
                        }
                        writeSucceeded = true
                    } finally {
                        synchronized(stateLock) {
                            if (writeSucceeded) {
                                cachedFromDisk = nextToWrite
                                unpersistedBase = null
                            } else if (pendingFullPrefs == null) {
                                // Preserve unpersisted updates so a subsequent partial update
                                // carries them forward once storage recovers, without retry-spinning.
                                unpersistedBase = nextToWrite
                            }
                            inFlightWrite = null
                        }
                    }
                }
            }
        }
    }

    private fun resolveEffectiveLocked(base: AppPreferences): AppPreferences {
        var effective = pendingFullPrefs ?: inFlightWrite ?: base
        for (transform in pendingTransforms) {
            effective = transform(effective).canonicalized()
        }
        return effective
    }

    private fun readFromDiskSafe(): AppPreferences {
        if (!prefsFile.exists() || !prefsFile.isFile) {
            return AppPreferences()
        }
        val size = prefsFile.length()
        if (size != RECORD_SIZE_V1_BYTES.toLong() && size != RECORD_SIZE_V2_BYTES.toLong()) {
            return AppPreferences()
        }
        return try {
            val raw = readBoundedRecordBytes(prefsFile) ?: return AppPreferences()
            decodePreferences(raw) ?: AppPreferences()
        } catch (_: IOException) {
            AppPreferences()
        } catch (_: SecurityException) {
            AppPreferences()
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

    private fun readBoundedRecordBytes(file: File): ByteArray? {
        val buf = ByteArray(RECORD_SIZE_V2_BYTES + 1)
        var total = 0
        FileInputStream(file).use { input ->
            while (total < buf.size) {
                val read = input.read(buf, total, buf.size - total)
                if (read < 0) break
                total += read
            }
        }
        if (total != RECORD_SIZE_V1_BYTES && total != RECORD_SIZE_V2_BYTES) return null
        return buf.copyOf(total)
    }

    private fun decodePreferences(raw: ByteArray): AppPreferences? {
        if (raw.size != RECORD_SIZE_V1_BYTES && raw.size != RECORD_SIZE_V2_BYTES) return null
        for (i in MAGIC.indices) {
            if (raw[i] != MAGIC[i]) return null
        }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(MAGIC.size)
        val version = buf.int
        val rawScale = java.lang.Float.intBitsToFloat(buf.int)
        if (!rawScale.isFinite()) return null
        val canonicalZoom = ZoomState(ZoomState(rawScale).clampedScale)

        return when (version) {
            FORMAT_VERSION_V1 -> {
                if (raw.size != RECORD_SIZE_V1_BYTES) return null
                AppPreferences(zoom = canonicalZoom)
            }

            FORMAT_VERSION_V2 -> {
                if (raw.size != RECORD_SIZE_V2_BYTES) return null
                val theme = ThemePreference.fromWireId(buf.int)
                val readerFont = ReaderTypeface.fromWireId(buf.int)
                val editorFont = EditorTypeface.fromWireId(buf.int)
                val columnWidth = ColumnWidthPreference.fromWireId(buf.int)
                AppPreferences(
                    theme = theme,
                    zoom = canonicalZoom,
                    readerTypeface = readerFont,
                    editorTypeface = editorFont,
                    columnWidth = columnWidth
                )
            }

            else -> null
        }
    }

    private companion object {
        const val DEFAULT_RELATIVE_PATH: String = "prefs/reader_prefs.bin"
        val MAGIC: ByteArray = byteArrayOf('L'.code.toByte(), 'N'.code.toByte(), 'R'.code.toByte(), 'P'.code.toByte())
        const val FORMAT_VERSION_V1: Int = 1
        const val FORMAT_VERSION_V2: Int = 2
        const val RECORD_SIZE_V1_BYTES: Int = 12
        const val RECORD_SIZE_V2_BYTES: Int = 28
    }
}
