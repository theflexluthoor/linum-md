package app.linum.android

import org.junit.Assert.assertEquals
import org.junit.Test

class DocumentStatusMetricsTest {

    @Test
    fun reportsZeroLinesForEmptyDocumentAndDoesNotInflateTrailingNewlines() {
        val cases = listOf(
            "" to 0,
            "\n" to 1,
            "\r\n" to 1,
            "\n\n" to 2,
            "Hello" to 1,
            "Hello\n" to 1,
            "Hello\r\n" to 1,
            "A\nB" to 2,
            "A\nB\n" to 2,
            "A\r\nB\r\n" to 2,
            "# Title\n\nBody\n" to 3
        )

        for ((text, expected) in cases) {
            // Simulate ropey::Rope::len_lines() (1 + count('\n')).
            val rawRopeLines = text.count { it == '\n' } + 1
            val fromStatus = DocumentStatusMetrics.displayLineCount(
                rawRopeLineCount = rawRopeLines,
                charCount = text.length,
                endsWithNewline = text.endsWith('\n')
            )
            val fromText = DocumentStatusMetrics.displayLineCountFromText(text)
            assertEquals("displayLineCount failed for ${text.replace("\n", "\\n")}", expected, fromStatus)
            assertEquals("displayLineCountFromText failed for ${text.replace("\n", "\\n")}", expected, fromText)
        }

        // Guard defensive non-positive inputs.
        assertEquals(
            0,
            DocumentStatusMetrics.displayLineCount(rawRopeLineCount = 0, charCount = 0, endsWithNewline = false)
        )
        assertEquals(
            0,
            DocumentStatusMetrics.displayLineCount(rawRopeLineCount = -1, charCount = 5, endsWithNewline = false)
        )
    }
}
