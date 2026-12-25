package app.linum.core.nativebridge

import app.linum.core.model.HighlightSpan
import app.linum.core.model.MarkdownTokenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FlatSpanDecoderTest {

    @Test
    fun decodesFlatTriplesSkipsUnknownKindsAndRejectsMalformedInput() {
        val raw = intArrayOf(
            0, 2, MarkdownTokenKind.HEADING_MARKER.nativeId,
            3, 9, MarkdownTokenKind.HEADING_TEXT.nativeId,
            10, 12, 999 // unknown kind ignored safely
        )

        val spans = FlatSpanDecoder.decode(raw)

        assertEquals(2, spans.size)
        assertEquals(HighlightSpan(0, 2, MarkdownTokenKind.HEADING_MARKER), spans[0])
        assertEquals(HighlightSpan(3, 9, MarkdownTokenKind.HEADING_TEXT), spans[1])
        assertEquals(emptyList<HighlightSpan>(), FlatSpanDecoder.decode(intArrayOf()))

        // Non-multiple-of-3 trailing int rejected
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decode(intArrayOf(0, 2, 1, 99))
        }
        // Negative / inverted range rejected
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decode(intArrayOf(-1, 2, 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decode(intArrayOf(3, 3, 1))
        }
        // Overlapping / unsorted spans rejected
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decode(intArrayOf(0, 10, 1, 4, 8, 2))
        }
    }

    @Test
    fun decodesViewportGoldenVectorMatchingRustEncoder() {
        // Mirrors `encodes_viewport_batch_flat_layout_and_enforces_streaming_cap` in Rust:
        // "# Linum\nPlain\n- a" -> 3 lines.
        val golden = intArrayOf(3, 2, 0, 1, 1, 2, 7, 2, 0, 1, 0, 1, 6)
        val viewport = FlatSpanDecoder.decodeViewport(golden)

        assertEquals(3, viewport.size)
        assertEquals(
            listOf(
                HighlightSpan(0, 1, MarkdownTokenKind.HEADING_MARKER),
                HighlightSpan(2, 7, MarkdownTokenKind.HEADING_TEXT)
            ),
            viewport[0]
        )
        assertEquals(emptyList<HighlightSpan>(), viewport[1])
        assertEquals(listOf(HighlightSpan(0, 1, MarkdownTokenKind.LIST_MARKER)), viewport[2])
    }

    @Test
    fun decodesEmptyViewportAndRejectsMalformedOrOverlappingViewportPayloads() {
        assertEquals(emptyList<List<HighlightSpan>>(), FlatSpanDecoder.decodeViewport(intArrayOf(0)))

        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf(-1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf(0, 42))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf(2, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf(1, 2, 0, 1, 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf(1, 0, 99))
        }
        // Overlapping spans inside viewport line rejected
        assertThrows(IllegalArgumentException::class.java) {
            FlatSpanDecoder.decodeViewport(intArrayOf(1, 2, 0, 6, 1, 5, 8, 2))
        }
    }
}
