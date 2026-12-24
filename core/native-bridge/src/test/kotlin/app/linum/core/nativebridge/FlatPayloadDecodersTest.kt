package app.linum.core.nativebridge

import app.linum.core.model.DocumentStatus
import app.linum.core.model.EditOutcome
import app.linum.core.model.SearchMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class FlatPayloadDecodersTest {

    @Test
    fun decodesDocumentStatusPayloadAndClampsLargeCounts() {
        val status = FlatPayloadDecoders.decodeDocumentStatus(
            longArrayOf(12L, 340L, 310L, 305L, 7L, 1L, 0L)
        )
        assertEquals(
            DocumentStatus(
                lineCount = 12,
                utf8Bytes = 340L,
                utf16Units = 310,
                charCount = 305,
                revision = 7L,
                canUndo = true,
                canRedo = false
            ),
            status
        )

        val huge = FlatPayloadDecoders.decodeDocumentStatus(
            longArrayOf(Int.MAX_VALUE.toLong() + 50L, 10L, 10L, 10L, 1L, 0L, 0L)
        )
        assertEquals(Int.MAX_VALUE, huge.lineCount)
    }

    @Test
    fun rejectsMalformedOrNegativePayloads() {
        assertThrows(IllegalArgumentException::class.java) {
            FlatPayloadDecoders.decodeDocumentStatus(longArrayOf(1L, 2L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatPayloadDecoders.decodeDocumentStatus(longArrayOf(-1L, 0L, 0L, 0L, 0L, 0L, 0L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatPayloadDecoders.decodeSearchMatches(intArrayOf(0, 1))
        }
    }

    @Test
    fun decodesEditAndUndoRedoOutcomes() {
        val edit = FlatPayloadDecoders.decodeEditOutcome(longArrayOf(4L, 18L, 1L, 0L))
        assertEquals(EditOutcome(revision = 4L, cursorUtf16 = 18, canUndo = true, canRedo = false), edit)

        val applied = FlatPayloadDecoders.decodeUndoRedoOutcome(longArrayOf(1L, 5L, 12L, 0L, 1L))
        assertEquals(EditOutcome(revision = 5L, cursorUtf16 = 12, canUndo = false, canRedo = true), applied)

        assertNull(FlatPayloadDecoders.decodeUndoRedoOutcome(longArrayOf(0L, 0L, 0L, 0L, 0L)))
    }

    @Test
    fun decodesSearchMatchTriplesAndFiltersInvalidEntries() {
        val matches = FlatPayloadDecoders.decodeSearchMatches(
            intArrayOf(
                0, 3, 6,
                2, 20, 23,
                -1, 0, 2,
                3, 5, 5
            )
        )
        assertEquals(
            listOf(
                SearchMatch(lineIndex = 0, startUtf16 = 3, endUtf16 = 6),
                SearchMatch(lineIndex = 2, startUtf16 = 20, endUtf16 = 23)
            ),
            matches
        )
    }
}
