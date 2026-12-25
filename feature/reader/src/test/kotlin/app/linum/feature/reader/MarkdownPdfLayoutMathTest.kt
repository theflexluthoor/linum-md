package app.linum.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownPdfLayoutMathTest {

    @Test
    fun suggestPdfFileNameNormalizesExtensionsAndSanitizesUnsafeCharacters() {
        assertEquals("notes.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("notes.md"))
        assertEquals("README.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("README.MARKDOWN"))
        assertEquals("spec.v2.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("spec.v2.mdown"))
        assertEquals("draft.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("draft.txt"))
        assertEquals("report.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("report.pdf"))
        assertEquals("plain.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("plain"))
        assertEquals("my_doc_1.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("my/doc:1.md"))
        assertEquals("Заметка.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("Заметка.md"))
        assertEquals("foo.pdf", MarkdownPdfLayoutMath.suggestPdfFileName(". foo .md"))
        assertEquals("Untitled.pdf", MarkdownPdfLayoutMath.suggestPdfFileName(". . ."))
        assertEquals("Untitled.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("   .md  "))
        assertEquals("Untitled.pdf", MarkdownPdfLayoutMath.suggestPdfFileName("..."))
        assertEquals("Untitled.pdf", MarkdownPdfLayoutMath.suggestPdfFileName(""))
    }

    @Test
    fun headingOrphanProtectionPushesLowHeadingsWithoutLoopingAtPageTop() {
        // Already at page top: never push endlessly even for giant heading.
        assertFalse(
            MarkdownPdfLayoutMath.shouldPushHeadingToNextPage(
                cursorY = MarkdownPdfLayoutMath.CONTENT_TOP_PT,
                headingTotalHeight = 80f,
                keepWithNextHeight = 40f
            )
        )

        // Plenty of room left: stay on current page.
        assertFalse(
            MarkdownPdfLayoutMath.shouldPushHeadingToNextPage(
                cursorY = 300f,
                headingTotalHeight = 30f,
                keepWithNextHeight = 34f
            )
        )

        // Heading fits alone, but no room for following content: push to next page.
        assertTrue(
            MarkdownPdfLayoutMath.shouldPushHeadingToNextPage(
                cursorY = MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT - 45f,
                headingTotalHeight = 30f,
                keepWithNextHeight = 34f
            )
        )
    }

    @Test
    fun planLinePaginationSplitsStrictlyBetweenLinesAndNeverLoops() {
        // 10 lines, each 20 pt tall -> total 200 pt.
        val tops = IntArray(10) { it * 20 }
        val bottoms = IntArray(10) { (it + 1) * 20 }

        // Fits cleanly on current page (50 pt avail -> 2 lines), then 80 pt pages (4 lines each).
        val plan = MarkdownPdfLayoutMath.planLinePagination(
            lineTops = tops,
            lineBottoms = bottoms,
            firstPageAvailableHeight = 50f,
            fullPageHeight = 80f
        )
        assertFalse(plan.startOnNewPage)
        assertEquals(listOf(0..1, 2..5, 6..9), plan.slices)

        // First line (20 pt) doesn't fit in 10 pt remaining -> moves cleanly to fresh page.
        val pushed = MarkdownPdfLayoutMath.planLinePagination(
            lineTops = tops,
            lineBottoms = bottoms,
            firstPageAvailableHeight = 10f,
            fullPageHeight = 80f
        )
        assertTrue(pushed.startOnNewPage)
        assertEquals(listOf(0..3, 4..7, 8..9), pushed.slices)

        // Pathological single line taller than full page still makes forward progress.
        val giant = MarkdownPdfLayoutMath.planLinePagination(
            lineTops = intArrayOf(0, 900),
            lineBottoms = intArrayOf(900, 920),
            firstPageAvailableHeight = 730f,
            fullPageHeight = 730f
        )
        assertFalse(giant.startOnNewPage)
        assertEquals(listOf(0..0, 1..1), giant.slices)

        // CodeBlock with language header pushed to a fresh page reserves header height on slice 0
        // (`firstSliceFullPageHeight = 60` -> 3 lines) while subsequent pages use full height (`80` -> 4 lines).
        val headeredCode = MarkdownPdfLayoutMath.planLinePagination(
            lineTops = tops,
            lineBottoms = bottoms,
            firstPageAvailableHeight = 10f,
            fullPageHeight = 80f,
            firstSliceFullPageHeight = 60f
        )
        assertTrue(headeredCode.startOnNewPage)
        assertEquals(listOf(0..2, 3..6, 7..9), headeredCode.slices)

        // Already at page top with header reserved: never pushes endlessly even if line 0 > firstSliceFullPageHeight.
        val headeredAtTop = MarkdownPdfLayoutMath.planLinePagination(
            lineTops = intArrayOf(0, 70),
            lineBottoms = intArrayOf(70, 90),
            firstPageAvailableHeight = 60f,
            fullPageHeight = 80f,
            firstSliceFullPageHeight = 60f
        )
        assertFalse(headeredAtTop.startOnNewPage)
        assertEquals(listOf(0..0, 1..1), headeredAtTop.slices)
    }

    @Test
    fun computeTableColumnWidthsFitsWithinPageAndPreservesProportions() {
        // Narrow table keeps natural widths without stretching.
        val narrow = MarkdownPdfLayoutMath.computeTableColumnWidths(
            desiredWidths = floatArrayOf(80f, 120f),
            availableWidth = 487f
        )
        assertEquals(80f, narrow[0], 0.01f)
        assertEquals(120f, narrow[1], 0.01f)

        // Wide table shrinks proportionally to fit exact printable width.
        val wide = MarkdownPdfLayoutMath.computeTableColumnWidths(
            desiredWidths = floatArrayOf(200f, 400f, 300f),
            availableWidth = 487f
        )
        assertEquals(487f, wide.sum(), 0.01f)
        assertTrue(wide[1] > wide[2] && wide[2] > wide[0])
        assertTrue(wide.all { it >= 36f })

        // Extreme 20-column table degrades cleanly to equal slices summing to printable width.
        val ultraWide = MarkdownPdfLayoutMath.computeTableColumnWidths(
            desiredWidths = FloatArray(20) { 100f },
            availableWidth = 487f
        )
        assertEquals(487f, ultraWide.sum(), 0.05f)
        assertTrue(ultraWide.all { it > 20f })
    }
}
