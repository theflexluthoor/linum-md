package app.linum.core.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Test

class FlatSpanDecoderTest {

    @Test
    fun decodesFlatTriplesAndSkipsUnknownKinds() {
        val raw = intArrayOf(
            0, 2, MarkdownTokenKind.HEADING_MARKER.nativeId,
            3, 9, MarkdownTokenKind.HEADING_TEXT.nativeId,
            10, 12, 999 // unknown kind ignored safely
        )

        val spans = FlatSpanDecoder.decode(raw)

        assertEquals(2, spans.size)
        assertEquals(HighlightSpan(0, 2, MarkdownTokenKind.HEADING_MARKER), spans[0])
        assertEquals(HighlightSpan(3, 9, MarkdownTokenKind.HEADING_TEXT), spans[1])
    }
}
