package app.linum.core.storage

import app.linum.core.model.ZoomState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
            for (scale in sequence) {
                store.enqueueZoomSave(ZoomState(scale), ioScope)
            }
            // Allow background drain to settle and verify persisted value on a fresh store instance.
            delay(150)
            val freshReader = ReaderPreferencesStore(prefsFile)
            assertEquals(ZoomState(1.00f), freshReader.loadZoom())
        } finally {
            ioScope.cancel()
        }
    }
}
