package app.linum.core.storage

import app.linum.core.model.AppPreferences
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.EditorTypeface
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.ThemePreference
import app.linum.core.model.ZoomState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReaderPreferencesStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun roundTripsPersistedZoomAndClampsOutOfRangeValues() = runBlocking {
        val prefsFile = File(tempFolder.root, "prefs/reader_prefs.bin")
        val store = ReaderPreferencesStore(prefsFile)

        // Absent file defaults to 1.0x.
        assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)

        assertTrue(store.saveZoom(ZoomState(1.45f)).isSuccess)
        assertEquals(1.45f, store.loadZoom().clampedScale, 0.0001f)

        assertTrue(store.saveZoom(ZoomState(0.10f)).isSuccess)
        assertEquals(ZoomState.MIN_SCALE, store.loadZoom().clampedScale, 0.0001f)

        assertTrue(store.saveZoom(ZoomState(9.00f)).isSuccess)
        assertEquals(ZoomState.MAX_SCALE, store.loadZoom().clampedScale, 0.0001f)

        assertTrue(store.saveZoom(ZoomState(Float.NaN)).isSuccess)
        assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)
    }

    @Test
    fun recoversGracefullyFromCorruptedOversizedAndDirectoryPreferencePaths() = runBlocking {
        val prefsFile = File(tempFolder.root, "prefs/reader_prefs.bin")
        prefsFile.parentFile?.mkdirs()
        val store = ReaderPreferencesStore(prefsFile)

        // Truncated file.
        Files.write(prefsFile.toPath(), byteArrayOf(0x4C, 0x4E))
        assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)

        // Oversized / trailing-byte file (verifies bounded read & OOM guard).
        val oversized = ByteArray(1024) { 0x4C }
        Files.write(prefsFile.toPath(), oversized)
        assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)

        // Bad magic.
        val badMagic = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put("XXXX".toByteArray())
            .putInt(1)
            .putFloat(1.5f)
            .array()
        Files.write(prefsFile.toPath(), badMagic)
        assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)

        // Unsupported version.
        val badVersion = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put("LNRP".toByteArray())
            .putInt(99)
            .putFloat(1.5f)
            .array()
        Files.write(prefsFile.toPath(), badVersion)
        assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)

        // Non-finite payloads (NaN, +Infinity, -Infinity).
        for (badFloat in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val payload = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .put("LNRP".toByteArray())
                .putInt(1)
                .putInt(java.lang.Float.floatToRawIntBits(badFloat))
                .array()
            Files.write(prefsFile.toPath(), payload)
            assertEquals(ZoomState.DEFAULT_SCALE, store.loadZoom().clampedScale, 0.0001f)
        }

        // Out-of-range finite payload on disk is canonicalized so data-class equality matches.
        val outOfRange = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put("LNRP".toByteArray())
            .putInt(1)
            .putFloat(9.5f)
            .array()
        Files.write(prefsFile.toPath(), outOfRange)
        assertEquals(ZoomState(ZoomState.MAX_SCALE), store.loadZoom())

        // Directory existing at target path recovers cleanly without throwing.
        prefsFile.delete()
        prefsFile.mkdirs()
        assertEquals(ZoomState(ZoomState.DEFAULT_SCALE), store.loadZoom())
    }

    @Test
    fun prunesOnlyOwnOrphanTempFilesAndPreservesLatestWinsWriteOrder() = runBlocking {
        val prefsDir = File(tempFolder.root, "prefs").apply { mkdirs() }
        val prefsFile = File(prefsDir, "reader_prefs.bin")
        val ownOrphan = File(prefsDir, ".reader_prefs.bin.tmp.old-crash")
        val siblingTemp = File(prefsDir, ".other_store.bin.tmp.live")
        ownOrphan.writeText("stale")
        siblingTemp.writeText("live")

        val store = ReaderPreferencesStore(prefsFile)
        store.loadZoom()
        assertFalse("Own orphan temp file must be pruned", ownOrphan.exists())
        assertTrue("Sibling store temp file must never be touched", siblingTemp.exists())

        // Rapid burst of enqueued saves must converge strictly to the latest submitted zoom.
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sequence = listOf(1.10f, 1.35f, 1.80f, 0.85f, 1.25f, 1.00f)
            val jobs = sequence.map { scale ->
                store.enqueueZoomSave(ZoomState(scale), ioScope)
            }
            jobs.joinAll()
            val freshReader = ReaderPreferencesStore(prefsFile)
            assertEquals(ZoomState(1.00f), freshReader.loadZoom())
        } finally {
            ioScope.cancel()
        }
    }

    @Test
    fun migratesLegacyV1FilesRoundTripsV2PreferencesAndPreservesFieldsAcrossZoomSaves() = runBlocking {
        val prefsFile = File(tempFolder.root, "prefs/reader_prefs.bin")
        prefsFile.parentFile?.mkdirs()

        // Legacy 12-byte LNRP v1 file upgrades transparently without losing zoom.
        val legacyV1 = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put("LNRP".toByteArray())
            .putInt(1)
            .putFloat(1.40f)
            .array()
        Files.write(prefsFile.toPath(), legacyV1)

        val migratedStore = ReaderPreferencesStore(prefsFile)
        val loadedV1 = migratedStore.loadPreferences()
        assertEquals(ZoomState(1.40f), loadedV1.zoom)
        assertEquals(ThemePreference.SYSTEM, loadedV1.theme)
        assertEquals(ThemePreference.SYSTEM, migratedStore.loadThemeSyncForColdStart())

        // Save full v2 preferences and verify cold-start sync theme + full reload.
        val custom = AppPreferences(
            theme = ThemePreference.DARK,
            zoom = ZoomState(1.25f),
            readerTypeface = ReaderTypeface.SERIF,
            editorTypeface = EditorTypeface.MONOSPACE,
            columnWidth = ColumnWidthPreference.WIDE
        )
        assertTrue(migratedStore.savePreferences(custom).isSuccess)

        val coldStore = ReaderPreferencesStore(prefsFile)
        assertEquals(ThemePreference.DARK, coldStore.loadThemeSyncForColdStart())
        assertEquals(custom, coldStore.loadPreferences())

        // Cold-start zoom-only save BEFORE loadPreferences() must NOT clobber theme/font/columnWidth!
        val zoomOnlyStore = ReaderPreferencesStore(prefsFile)
        assertTrue(zoomOnlyStore.saveZoom(ZoomState(1.60f)).isSuccess)

        val verifyStore = ReaderPreferencesStore(prefsFile)
        assertEquals(custom.copy(zoom = ZoomState(1.60f)), verifyStore.loadPreferences())

        // Unknown enum wire IDs in v2 payload degrade safely to defaults without discarding valid zoom.
        val unknownIds = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
            .put("LNRP".toByteArray())
            .putInt(2)
            .putFloat(1.15f)
            .putInt(999)
            .putInt(-1)
            .putInt(77)
            .putInt(42)
            .array()
        Files.write(prefsFile.toPath(), unknownIds)
        val fallbackStore = ReaderPreferencesStore(prefsFile)
        assertEquals(AppPreferences(zoom = ZoomState(1.15f)), fallbackStore.loadPreferences())
    }

    @Test
    fun partialUpdatesBeforeLoadPreservePersistedFieldsAndReflectImmediately() = runBlocking {
        val prefsFile = File(tempFolder.root, "prefs/reader_prefs.bin")
        val seed = AppPreferences(
            theme = ThemePreference.LIGHT,
            zoom = ZoomState(1.30f),
            readerTypeface = ReaderTypeface.SERIF,
            editorTypeface = EditorTypeface.MONOSPACE,
            columnWidth = ColumnWidthPreference.COMPACT
        )
        assertTrue(ReaderPreferencesStore(prefsFile).savePreferences(seed).isSuccess)

        val coldStore = ReaderPreferencesStore(prefsFile)
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val themeJob = coldStore.enqueuePreferencesUpdate(ioScope) {
                it.copy(theme = ThemePreference.DARK)
            }
            val widthJob = coldStore.enqueuePreferencesUpdate(ioScope) {
                it.copy(columnWidth = ColumnWidthPreference.FULL)
            }
            // Synchronous cold-start theme check sees the newly queued theme immediately.
            assertEquals(ThemePreference.DARK, coldStore.loadThemeSyncForColdStart())

            listOf(themeJob, widthJob).joinAll()

            val expected = seed.copy(
                theme = ThemePreference.DARK,
                columnWidth = ColumnWidthPreference.FULL
            )
            assertEquals(expected, ReaderPreferencesStore(prefsFile).loadPreferences())
        } finally {
            ioScope.cancel()
        }
    }

    @Test
    fun transientWriteFailurePreservesUnpersistedUpdatesForSubsequentPartialWrite() = runBlocking {
        val prefsFile = File(tempFolder.root, "prefs/reader_prefs.bin")
        val initial = AppPreferences(
            theme = ThemePreference.LIGHT,
            zoom = ZoomState(1.20f),
            columnWidth = ColumnWidthPreference.STANDARD
        )
        val store = ReaderPreferencesStore(prefsFile)
        assertTrue(store.savePreferences(initial).isSuccess)
        val originalBytes = Files.readAllBytes(prefsFile.toPath())

        // Replace target file with a non-empty directory so atomic move fails deterministically.
        assertTrue(prefsFile.delete())
        assertTrue(prefsFile.mkdirs())
        val blocker = File(prefsFile, "blocker")
        blocker.writeText("x")

        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val failedThemeJob = store.enqueuePreferencesUpdate(ioScope) {
                it.copy(theme = ThemePreference.DARK)
            }
            failedThemeJob.join()

            // Restore writable file (still holding older LIGHT state on disk).
            assertTrue(blocker.delete())
            assertTrue(prefsFile.delete())
            Files.write(prefsFile.toPath(), originalBytes)

            // Subsequent partial update must carry forward DARK alongside WIDE without losing DARK.
            val widthJob = store.enqueuePreferencesUpdate(ioScope) {
                it.copy(columnWidth = ColumnWidthPreference.WIDE)
            }
            widthJob.join()

            val persisted = ReaderPreferencesStore(prefsFile).loadPreferences()
            assertEquals(
                initial.copy(theme = ThemePreference.DARK, columnWidth = ColumnWidthPreference.WIDE),
                persisted
            )
        } finally {
            ioScope.cancel()
        }
    }
}
