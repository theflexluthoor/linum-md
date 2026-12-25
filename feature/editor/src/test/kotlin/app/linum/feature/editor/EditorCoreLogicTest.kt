package app.linum.feature.editor

import app.linum.core.model.HighlightSpan
import app.linum.core.model.MarkdownTokenKind
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorCoreLogicTest {

    @Test
    fun editorLineIndexHandlesEmptyCrlfUnicodeAndTrailingNewlines() {
        val index = EditorLineIndex()

        // Empty document mirrors ropey::Rope (1 line at offset 0).
        index.reset("")
        assertEquals(1, index.lineCount)
        assertEquals(0, index.textLengthUtf16)
        assertEquals(0, index.lineStartUtf16(0))
        assertEquals(0, index.lineEndContentUtf16(0))
        assertEquals(0, index.lineForUtf16(0))

        // Trailing LF produces a second empty line.
        index.reset("a\n")
        assertEquals(2, index.lineCount)
        assertEquals(0, index.lineStartUtf16(0))
        assertEquals(1, index.lineEndContentUtf16(0))
        assertEquals(2, index.lineStartUtf16(1))
        assertEquals(2, index.lineEndContentUtf16(1))
        assertEquals(0, index.lineForUtf16(0))
        assertEquals(0, index.lineForUtf16(1))
        assertEquals(1, index.lineForUtf16(2))

        // CRLF + Cyrillic + supplementary emoji (2 UTF-16 code units).
        val text = "# 🌿 Лён\r\nВторая\n"
        index.reset(text)
        assertEquals(3, index.lineCount)
        assertEquals(text.length, index.textLengthUtf16)
        assertEquals(0, index.lineStartUtf16(0))
        assertEquals(9, index.lineEndContentUtf16(0)) // includes '\r' at 8, excludes '\n' at 9
        assertEquals(10, index.lineStartUtf16(1))
        assertEquals(16, index.lineEndContentUtf16(1))
        assertEquals(17, index.lineStartUtf16(2))
        assertEquals(17, index.lineEndContentUtf16(2))
        assertEquals(0, index.lineForUtf16(3)) // inside surrogate pair of 🌿
        assertEquals(1, index.lineForUtf16(10))
        assertEquals(2, index.lineForUtf16(999))
    }

    @Test
    fun editorLineIndexIncrementalEditsMatchOracleAcrossRandomizedMutations() {
        val index = EditorLineIndex()
        val buffer = StringBuilder("Initial\nline two\n\n# 🌿 Heading\nlast")
        index.reset(buffer)
        assertIndexMatchesOracle(buffer, index)

        val rng = Random(seed = 20261225L)
        val fragments = listOf(
            "",
            "x",
            "\n",
            "\n\n\n",
            "\r\n",
            "🌿",
            "привет\nмир",
            "```rust\nfn main() {}\n```",
            "a".repeat(20)
        )

        repeat(600) { step ->
            val len = buffer.length
            val start = if (len == 0) 0 else rng.nextInt(len + 1)
            val maxDelete = len - start
            val before = if (maxDelete == 0) 0 else rng.nextInt(minOf(maxDelete, 24) + 1)
            val inserted = fragments[rng.nextInt(fragments.size)]

            buffer.replace(start, start + before, inserted)
            index.applyEdit(start, before, inserted)

            assertIndexMatchesOracle(buffer, index, context = "step=$step start=$start before=$before")
        }

        // Full buffer wipe and repopulation.
        index.applyEdit(0, buffer.length, "")
        buffer.clear()
        assertIndexMatchesOracle(buffer, index, context = "full-clear")

        val repopulated = "one\ntwo\nthree"
        buffer.append(repopulated)
        index.applyEdit(0, 0, repopulated)
        assertIndexMatchesOracle(buffer, index, context = "repopulate")
    }

    @Test
    fun viewportPlannerComputesOverscanWindowCapsAndSkipsRedundantScrollQueries() {
        // Empty doc yields empty range and never refreshes.
        assertTrue(EditorViewportPlanner.computeHighlightWindow(0, 0, totalLineCount = 0).isEmpty())
        assertFalse(EditorViewportPlanner.shouldRefreshHighlight(0, 0, 0, IntRange.EMPTY, 1L, 1L))

        // Mid-document window adds 24-line overscan on both ends.
        val window = EditorViewportPlanner.computeHighlightWindow(
            firstVisibleLine = 100,
            lastVisibleLine = 140,
            totalLineCount = 1_000
        )
        assertEquals(76..164, window)

        // Small scroll staying inside [76..164] with matching bufferVersion skips JNI query.
        assertFalse(
            EditorViewportPlanner.shouldRefreshHighlight(
                firstVisibleLine = 85,
                lastVisibleLine = 155,
                totalLineCount = 1_000,
                highlightedRange = window,
                bufferVersion = 5L,
                highlightedVersion = 5L
            )
        )

        // Scrolling past overscan edge triggers refresh.
        assertTrue(
            EditorViewportPlanner.shouldRefreshHighlight(
                firstVisibleLine = 125,
                lastVisibleLine = 165,
                totalLineCount = 1_000,
                highlightedRange = window,
                bufferVersion = 5L,
                highlightedVersion = 5L
            )
        )

        // Buffer edit always triggers refresh even when visible lines are unchanged.
        assertTrue(
            EditorViewportPlanner.shouldRefreshHighlight(
                firstVisibleLine = 100,
                lastVisibleLine = 140,
                totalLineCount = 1_000,
                highlightedRange = window,
                bufferVersion = 6L,
                highlightedVersion = 5L
            )
        )

        // Extreme visible count is strictly bounded by maxWindowLines (well below JNI 2,048 cap).
        val capped = EditorViewportPlanner.computeHighlightWindow(
            firstVisibleLine = 10,
            lastVisibleLine = 1_500,
            totalLineCount = 5_000,
            maxWindowLines = 512
        )
        assertEquals(10..521, capped)
        assertEquals(512, capped.last - capped.first + 1)

        // Constrained budget where overscanLines exceeds extraBudget / 2 distributes padding evenly.
        val tightBudget = EditorViewportPlanner.computeHighlightWindow(
            firstVisibleLine = 100,
            lastVisibleLine = 109,
            totalLineCount = 500,
            overscanLines = 24,
            maxWindowLines = 15
        )
        assertEquals(98..112, tightBudget)
        assertEquals(15, tightBudget.last - tightBudget.first + 1)
    }

    @Test
    fun viewportPlannerProjectsAndClampsAbsoluteSpansAndDiffsMinimalChanges() {
        val text = "# Linum\n**bold** text\n"
        val index = EditorLineIndex().apply { reset(text) }

        val viewportSpans = listOf(
            listOf(
                HighlightSpan(0, 1, MarkdownTokenKind.HEADING_MARKER),
                // Deliberately oversized endUtf16 to verify defensive line-end clamping.
                HighlightSpan(2, 99, MarkdownTokenKind.HEADING_TEXT)
            ),
            listOf(
                HighlightSpan(0, 2, MarkdownTokenKind.MARKUP_PUNCTUATION),
                HighlightSpan(2, 6, MarkdownTokenKind.STRONG),
                HighlightSpan(6, 8, MarkdownTokenKind.MARKUP_PUNCTUATION)
            ),
            emptyList()
        )

        val projected = EditorViewportPlanner.projectToAbsoluteSpans(
            windowStartLine = 0,
            viewportLineSpans = viewportSpans,
            lineIndex = index,
            textLengthUtf16 = text.length
        )

        assertEquals(
            listOf(
                AbsoluteHighlightSpan(0, 1, MarkdownTokenKind.HEADING_MARKER),
                AbsoluteHighlightSpan(2, 7, MarkdownTokenKind.HEADING_TEXT),
                AbsoluteHighlightSpan(8, 10, MarkdownTokenKind.MARKUP_PUNCTUATION),
                AbsoluteHighlightSpan(10, 14, MarkdownTokenKind.STRONG),
                AbsoluteHighlightSpan(14, 16, MarkdownTokenKind.MARKUP_PUNCTUATION)
            ),
            projected
        )

        // Negative or past-EOF windowStartLine degrades safely to empty span lists.
        assertTrue(
            EditorViewportPlanner.projectToAbsoluteSpans(-1, viewportSpans, index, text.length).isEmpty()
        )
        assertTrue(
            EditorViewportPlanner.projectToAbsoluteSpans(100, viewportSpans, index, text.length).isEmpty()
        )

        // Diff keeps matching spans, drops detached (null), stale, and duplicate spans, adds only new ones.
        val currentLive = listOf(
            AbsoluteHighlightSpan(0, 1, MarkdownTokenKind.HEADING_MARKER), // keep
            AbsoluteHighlightSpan(0, 1, MarkdownTokenKind.HEADING_MARKER), // duplicate -> remove
            null, // detached -> remove
            AbsoluteHighlightSpan(10, 14, MarkdownTokenKind.EMPHASIS), // kind changed -> remove
            AbsoluteHighlightSpan(14, 16, MarkdownTokenKind.MARKUP_PUNCTUATION) // keep
        )
        val diff = EditorViewportPlanner.diffSpans(currentLive, projected)
        assertArrayEquals(intArrayOf(1, 2, 3), diff.removeIndices)
        assertEquals(
            listOf(
                AbsoluteHighlightSpan(2, 7, MarkdownTokenKind.HEADING_TEXT),
                AbsoluteHighlightSpan(8, 10, MarkdownTokenKind.MARKUP_PUNCTUATION),
                AbsoluteHighlightSpan(10, 14, MarkdownTokenKind.STRONG)
            ),
            diff.toAdd
        )
    }

    @Test
    fun editorScrollMathRoundTripsLogicalLineAnchorsAndClampsToValidRange() {
        val paddingTop = 60
        // Logical line 12 wraps over 3 visual lines: top=400, bottom=550 (height=150).
        val anchor = EditorScrollMath.captureAnchor(
            scrollY = 535, // contentY = 475 -> exact midpoint (0.5) of [400, 550]
            paddingTopPx = paddingTop,
            logicalLineIndex = 12,
            logicalLineTopPx = 400,
            logicalLineBottomPx = 550
        )
        assertEquals(12, anchor.lineIndex)
        assertEquals(0.5f, anchor.lineProgressFraction, 0.001f)

        val restoredY = EditorScrollMath.computeTargetScrollY(
            anchor = anchor,
            paddingTopPx = paddingTop,
            logicalLineTopPx = 400,
            logicalLineBottomPx = 550,
            maxScrollY = 2_000
        )
        assertEquals(535, restoredY)

        // Focal pinch zoom: finger at viewport Y = 300px over midpoint of line 12 -> reflowed to [600, 900].
        val focalAnchor = EditorScrollMath.captureFocalAnchor(
            scrollY = 235,
            paddingTopPx = paddingTop,
            focalViewportYPx = 300f,
            logicalLineIndex = 12,
            logicalLineTopPx = 400,
            logicalLineBottomPx = 550
        )
        assertEquals(0.5f, focalAnchor.lineProgressFraction, 0.001f)
        val zoomedY = EditorScrollMath.computeTargetScrollY(
            anchor = focalAnchor,
            paddingTopPx = paddingTop,
            logicalLineTopPx = 600,
            logicalLineBottomPx = 900,
            maxScrollY = 4_000,
            focalViewportYPx = 300f
        )
        // anchorDocumentY = 60 + 600 + 150 = 810; scrollY = 810 - 300 = 510.
        assertEquals(510, zoomedY)

        // Clamps safely to [0, maxScrollY] on short documents and invalid float inputs.
        assertEquals(
            0,
            EditorScrollMath.computeTargetScrollY(
                anchor = ScrollAnchor(0, 0f),
                paddingTopPx = paddingTop,
                logicalLineTopPx = 0,
                logicalLineBottomPx = 50,
                maxScrollY = 0,
                focalViewportYPx = 400f
            )
        )
        assertEquals(
            120,
            EditorScrollMath.computeTargetScrollY(
                anchor = ScrollAnchor(99, 1f),
                paddingTopPx = paddingTop,
                logicalLineTopPx = 5_000,
                logicalLineBottomPx = 5_100,
                maxScrollY = 120,
                focalViewportYPx = Float.NaN
            )
        )

        // Cursor preservation on READ -> EDIT keeps carets inside the visible span and relocates distant ones.
        assertFalse(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 100,
                anchorLine = 100,
                hasValidSelection = true
            )
        )
        assertFalse(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 100 + EditorScrollMath.PRESERVE_CURSOR_WINDOW_LINES,
                anchorLine = 100,
                hasValidSelection = true
            )
        )
        assertTrue(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 100 + EditorScrollMath.PRESERVE_CURSOR_WINDOW_LINES + 1,
                anchorLine = 100,
                hasValidSelection = true
            )
        )
        assertFalse(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 125,
                anchorLine = 100,
                hasValidSelection = true,
                visibleLineSpan = 30
            )
        )
        assertTrue(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 99,
                anchorLine = 100,
                hasValidSelection = true
            )
        )
        assertTrue(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = -1,
                anchorLine = 0,
                hasValidSelection = true
            )
        )
        assertFalse(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 3,
                anchorLine = -5,
                hasValidSelection = true
            )
        )
        assertTrue(
            EditorScrollMath.shouldRepositionCursorForAnchor(
                currentCursorLine = 102,
                anchorLine = 100,
                hasValidSelection = false
            )
        )
    }

    @Test
    fun editorTypographyScalesAndCentersEditorialMeasure() {
        assertEquals(16f, EditorTypography.textSizeSp(ZoomState(1.0f)), 0.001f)
        assertEquals(11.2f, EditorTypography.textSizeSp(ZoomState(0.70f)), 0.01f)
        assertEquals(35.2f, EditorTypography.textSizeSp(ZoomState(2.20f)), 0.01f)

        // Phone width (360 dp @ 3x = 1080 px) uses minimum 20 dp = 60 px horizontal margin.
        assertEquals(60, EditorTypography.computeHorizontalPaddingPx(viewportWidthPx = 1080, density = 3f))

        // Tablet width (900 dp @ 2x = 1800 px) centers 680 dp (1360 px) -> 220 px padding per side.
        assertEquals(220, EditorTypography.computeHorizontalPaddingPx(viewportWidthPx = 1800, density = 2f))
    }

    private fun assertIndexMatchesOracle(text: CharSequence, index: EditorLineIndex, context: String = "") {
        val expectedStarts = ArrayList<Int>()
        expectedStarts.add(0)
        for (i in 0 until text.length) {
            if (text[i] == '\n') expectedStarts.add(i + 1)
        }
        assertEquals("textLength mismatch ($context)", text.length, index.textLengthUtf16)
        assertEquals("lineCount mismatch ($context)", expectedStarts.size, index.lineCount)
        for (line in expectedStarts.indices) {
            val expectedStart = expectedStarts[line]
            val expectedEnd = if (line + 1 < expectedStarts.size) expectedStarts[line + 1] - 1 else text.length
            assertEquals("lineStart($line) mismatch ($context)", expectedStart, index.lineStartUtf16(line))
            assertEquals("lineEnd($line) mismatch ($context)", expectedEnd, index.lineEndContentUtf16(line))
            assertEquals("lineForUtf16(start $line) mismatch ($context)", line, index.lineForUtf16(expectedStart))
            assertEquals("lineForUtf16(end $line) mismatch ($context)", line, index.lineForUtf16(expectedEnd))
        }
    }
}
