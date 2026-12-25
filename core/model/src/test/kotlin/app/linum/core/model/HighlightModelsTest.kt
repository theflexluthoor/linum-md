package app.linum.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class HighlightModelsTest {

    @Test
    fun mapsAllNativeTokenIdsAndRejectsUnknownIds() {
        for (kind in MarkdownTokenKind.entries) {
            assertEquals(kind, MarkdownTokenKind.fromNativeId(kind.nativeId))
        }
        assertNull(MarkdownTokenKind.fromNativeId(-1))
        assertNull(MarkdownTokenKind.fromNativeId(0))
        assertNull(MarkdownTokenKind.fromNativeId(999))
    }

    @Test
    fun enforcesHighlightSpanBounds() {
        val valid = HighlightSpan(0, 4, MarkdownTokenKind.STRONG)
        assertEquals(4, valid.endUtf16)

        assertThrows(IllegalArgumentException::class.java) {
            HighlightSpan(-1, 2, MarkdownTokenKind.STRONG)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HighlightSpan(3, 3, MarkdownTokenKind.STRONG)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HighlightSpan(5, 2, MarkdownTokenKind.STRONG)
        }
    }
}
