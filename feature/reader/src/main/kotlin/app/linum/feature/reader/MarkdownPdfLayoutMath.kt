package app.linum.feature.reader

import java.util.Locale

/**
 * Pure, JVM-testable geometry, pagination, filename, and table-sizing math for Linum MD's
 * strictly offline native A4 PDF exporter.
 *
 * All measurements are in standard PostScript/PDF points (`1 pt = 1/72 inch`).
 * Export typography is strictly locked to `100%` print scale on pure `#FFFFFF` paper with
 * `#000000` ink, independent of on-screen pinch-to-zoom or Dark theme.
 */
object MarkdownPdfLayoutMath {
    const val A4_WIDTH_PT: Int = 595
    const val A4_HEIGHT_PT: Int = 842
    const val MARGIN_H_PT: Float = 54f
    const val MARGIN_TOP_PT: Float = 54f
    const val MARGIN_BOTTOM_PT: Float = 58f
    const val CONTENT_WIDTH_PT: Float = A4_WIDTH_PT - MARGIN_H_PT * 2f
    const val CONTENT_TOP_PT: Float = MARGIN_TOP_PT
    const val CONTENT_BOTTOM_PT: Float = A4_HEIGHT_PT - MARGIN_BOTTOM_PT
    const val CONTENT_HEIGHT_PT: Float = CONTENT_BOTTOM_PT - CONTENT_TOP_PT
    const val FOOTER_BASELINE_Y_PT: Float = A4_HEIGHT_PT - 26f

    const val BODY_TEXT_PT: Float = 10.5f
    const val BODY_LINE_MULT: Float = 1.48f
    const val CODE_TEXT_PT: Float = 8.8f
    const val CODE_LINE_MULT: Float = 1.38f
    const val TABLE_TEXT_PT: Float = 9.2f
    const val TABLE_LINE_MULT: Float = 1.32f
    const val FOOTER_TEXT_PT: Float = 8.5f

    const val MAX_PDF_PAGES: Int = 500
    const val MAX_TABLE_RENDERED_CELLS: Int = 4_000

    private val STRIPPABLE_EXTENSIONS = listOf(".markdown", ".mdown", ".mkdn", ".mkd", ".md", ".txt")

    /**
     * Derives a safe `.pdf` file name from a Markdown document's display name.
     */
    fun suggestPdfFileName(sourceDisplayName: String): String {
        val cleaned = buildString(sourceDisplayName.length) {
            for (ch in sourceDisplayName.trim()) {
                when {
                    ch < ' ' || ch == '\u007F' -> Unit

                    ch == '/' || ch == '\\' || ch == ':' || ch == '*' ||
                        ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' -> append('_')

                    else -> append(ch)
                }
            }
        }.trim()

        if (cleaned.isEmpty()) return "Untitled.pdf"

        val lower = cleaned.lowercase(Locale.ROOT)
        if (lower.endsWith(".pdf")) {
            val base = cleaned.dropLast(4).trim { it == '.' || it.isWhitespace() }
            return if (base.isEmpty()) "Untitled.pdf" else "$base.pdf"
        }

        val matchingExt = STRIPPABLE_EXTENSIONS.firstOrNull { lower.endsWith(it) }
        val base = if (matchingExt != null) {
            cleaned.dropLast(matchingExt.length).trim { it == '.' || it.isWhitespace() }
        } else {
            cleaned.trim { it == '.' || it.isWhitespace() }
        }
        return if (base.isEmpty()) "Untitled.pdf" else "$base.pdf"
    }

    /**
     * Returns print-scale font size in points for Markdown heading [level] (`1..6`).
     */
    fun headingTextPt(level: Int): Float = BODY_TEXT_PT * when (level) {
        1 -> 1.80f
        2 -> 1.45f
        3 -> 1.24f
        4 -> 1.12f
        5 -> 1.02f
        else -> 0.94f
    }

    /**
     * Returns `true` when a heading should start at the top of a new page to prevent an orphaned
     * heading stranded at the bottom of the current page with no room for following content.
     */
    fun shouldPushHeadingToNextPage(
        cursorY: Float,
        headingTotalHeight: Float,
        keepWithNextHeight: Float,
        pageTopY: Float = CONTENT_TOP_PT,
        pageBottomY: Float = CONTENT_BOTTOM_PT
    ): Boolean {
        if (cursorY <= pageTopY + 0.5f) return false
        val remaining = pageBottomY - cursorY
        val fullPage = pageBottomY - pageTopY
        val needed = (headingTotalHeight + keepWithNextHeight).coerceAtMost(fullPage)
        return remaining < needed
    }

    /**
     * Pagination result for a single multi-line `StaticLayout` block.
     *
     * @property startOnNewPage `true` when even the first line does not fit on the remainder of
     * the current page and the caller should advance to a fresh page before drawing `slices[0]`.
     * @property slices Non-empty inclusive line index ranges (`startLine..endLine`), one per page.
     */
    data class PaginatedLinePlan(val startOnNewPage: Boolean, val slices: List<IntRange>)

    /**
     * Splits a multi-line layout (`lineTops[i]..lineBottoms[i]`) into consecutive inclusive line
     * ranges so every slice fits inside available page height without ever cutting a line in half.
     *
     * Guarantees forward progress by placing at least one line per page slice even if a single
     * line is taller than [fullPageHeight].
     */
    fun planLinePagination(
        lineTops: IntArray,
        lineBottoms: IntArray,
        firstPageAvailableHeight: Float,
        fullPageHeight: Float,
        firstSliceFullPageHeight: Float = fullPageHeight
    ): PaginatedLinePlan {
        val count = minOf(lineTops.size, lineBottoms.size)
        if (count <= 0) return PaginatedLinePlan(startOnNewPage = false, slices = emptyList())

        val safeFullPage = fullPageHeight.coerceAtLeast(1f)
        val safeFirstSliceFull = firstSliceFullPageHeight.coerceAtLeast(1f)
        val firstLineHeight = (lineBottoms[0] - lineTops[0]).coerceAtLeast(0)
        val clampedFirstAvail = firstPageAvailableHeight.coerceAtLeast(0f)
        val startOnNewPage = firstLineHeight > clampedFirstAvail + 0.5f &&
            clampedFirstAvail + 0.5f < safeFirstSliceFull

        val slices = ArrayList<IntRange>()
        var startLine = 0
        var availableHeight = if (startOnNewPage) safeFirstSliceFull else clampedFirstAvail

        while (startLine < count) {
            val sliceOriginTop = lineTops[startLine]
            var endLine = startLine - 1
            var i = startLine
            while (i < count) {
                val heightIfIncluded = (lineBottoms[i] - sliceOriginTop).coerceAtLeast(0)
                if (heightIfIncluded <= availableHeight + 0.5f) {
                    endLine = i
                    i += 1
                } else {
                    break
                }
            }

            if (endLine < startLine) {
                // Single line taller than full page: include 1 line so pagination always terminates.
                endLine = startLine
            }

            slices.add(startLine..endLine)
            startLine = endLine + 1
            availableHeight = safeFullPage
        }
        return PaginatedLinePlan(startOnNewPage = startOnNewPage, slices = slices)
    }

    /**
     * Fits GFM table columns into [availableWidth] points without clipping columns off the page.
     *
     * Columns that already fit keep their natural width; wider tables shrink proportionally while
     * respecting a floor of [minColWidth] (clamped to `availableWidth / cols` for very wide tables).
     */
    fun computeTableColumnWidths(
        desiredWidths: FloatArray,
        availableWidth: Float,
        minColWidth: Float = 36f
    ): FloatArray {
        val cols = desiredWidths.size
        if (cols == 0) return FloatArray(0)
        val safeAvail = availableWidth.coerceAtLeast(1f)
        val effectiveMin = minColWidth.coerceAtMost(safeAvail / cols)

        val clamped = FloatArray(cols) { i ->
            desiredWidths[i].coerceAtLeast(effectiveMin)
        }
        val total = clamped.sum()
        if (total <= safeAvail) {
            return clamped
        }

        val fixedPool = effectiveMin * cols
        val distributable = (safeAvail - fixedPool).coerceAtLeast(0f)
        val excessTotal = clamped.sumOf { (it - effectiveMin).toDouble() }.toFloat()
        if (excessTotal <= 0.001f || distributable <= 0.001f) {
            val equal = safeAvail / cols
            return FloatArray(cols) { equal }
        }

        val result = FloatArray(cols)
        var assigned = 0f
        for (i in 0 until cols) {
            val share = ((clamped[i] - effectiveMin) / excessTotal) * distributable
            result[i] = effectiveMin + share
            assigned += result[i]
        }
        // Absorb floating-point rounding drift into the widest column so borders align crisply.
        val drift = safeAvail - assigned
        if (drift != 0f) {
            var widestIdx = 0
            for (i in 1 until cols) {
                if (result[i] > result[widestIdx]) widestIdx = i
            }
            result[widestIdx] = (result[widestIdx] + drift).coerceAtLeast(effectiveMin)
        }
        return result
    }
}
