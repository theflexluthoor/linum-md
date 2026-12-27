package app.linum.feature.reader

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import androidx.core.graphics.withSave
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.RenderBlock
import app.linum.core.model.TableAlignment
import java.io.OutputStream
import java.util.concurrent.CancellationException
import kotlin.math.ceil

/**
 * Print configuration for [MarkdownPdfExporter].
 *
 * Document canvas colors (`#FFFFFF` paper / `#000000` ink) and print text scale (`100%`) are
 * invariant by design so dark theme and on-screen pinch-to-zoom never alter exported PDF files.
 */
data class PdfExportOptions(
    val typeface: ReaderTypeface = ReaderTypeface.SANS,
    val tableTruncatedNotice: (renderedRows: Int, totalRows: Int) -> String = { shown, total ->
        "Showing first $shown of $total rows."
    }
)

/**
 * Summary returned after a successful [MarkdownPdfExporter.exportToStream] call.
 */
data class PdfExportResult(val pageCount: Int, val truncatedAtPageLimit: Boolean)

/**
 * Strictly offline, native Android [PdfDocument] Markdown-to-PDF exporter rendering directly from
 * Rust [RenderBlock] models onto ISO A4 (`595 x 842 pt`) pure-white vector pages.
 *
 * - Zero `WebView`, zero network access, zero third-party PDF dependencies.
 * - Produces crisp searchable vector PDF text via Skia's PDF backend.
 * - Preserves headings (with orphan protection), paragraphs, inline styles, blockquotes, nested
 *   lists/tasklists, wrapped fenced code blocks, thematic breaks, and paginated GFM tables with
 *   repeating headers.
 */
object MarkdownPdfExporter {

    private const val COLOR_PAPER_WHITE: Int = 0xFFFFFFFF.toInt()
    private const val COLOR_INK_BLACK: Int = 0xFF000000.toInt()
    private const val COLOR_INK_SECONDARY: Int = 0xFF4A4A4A.toInt()
    private const val COLOR_LINK_PRINT: Int = 0xFF2B4C38.toInt()
    private const val COLOR_ACCENT_PRINT: Int = 0xFF3E563B.toInt()
    private const val COLOR_SURFACE_TINT: Int = 0xFFF5F5F5.toInt()
    private const val COLOR_HAIRLINE: Int = 0xFFD0D0D0.toInt()

    private const val INLINE_CODE_SIZE_MULT: Float = 0.90f
    private const val QUOTE_BAR_WIDTH_PT: Float = 2.0f
    private const val QUOTE_BAR_STEP_PT: Float = 9.0f
    private const val QUOTE_TEXT_GAP_PT: Float = 6.0f
    private const val LIST_INDENT_STEP_PT: Float = 14.0f
    private const val LIST_MARKER_GUTTER_PT: Float = 16.0f
    private const val CODE_PAD_H_PT: Float = 10.0f
    private const val CODE_PAD_V_PT: Float = 8.0f
    private const val CODE_HEADER_HEIGHT_PT: Float = 18.0f
    private const val TABLE_CELL_PAD_H_PT: Float = 6.0f
    private const val TABLE_CELL_PAD_V_PT: Float = 5.0f
    private const val MIN_KEEP_WITH_NEXT_PT: Float = 34.0f

    private val SANS_BOLD: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val SANS_ITALIC: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
    private val SERIF_BOLD: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
    private val SERIF_ITALIC: Typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
    private val MONO_BOLD: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val MONO_ITALIC: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)

    /**
     * Renders [blocks] onto A4 vector PDF pages and writes the resulting PDF stream to
     * [outputStream]. Must be called off the main thread.
     */
    fun exportToStream(
        blocks: List<RenderBlock>,
        outputStream: OutputStream,
        options: PdfExportOptions = PdfExportOptions(),
        isCancelled: () -> Boolean = { false }
    ): PdfExportResult {
        val pdf = PdfDocument()
        val session = PdfRenderSession(pdf, options, isCancelled)
        try {
            session.renderAll(blocks)
            session.finishCurrentPage()
            if (isCancelled()) throw CancellationException("PDF export cancelled")
            pdf.writeTo(outputStream)
            outputStream.flush()
            return PdfExportResult(
                pageCount = session.pageCount,
                truncatedAtPageLimit = session.truncatedAtPageLimit
            )
        } finally {
            runCatching { session.abortOpenPageIfNeeded() }
            pdf.close()
        }
    }

    private class PdfRenderSession(
        private val pdf: PdfDocument,
        private val options: PdfExportOptions,
        private val isCancelled: () -> Boolean
    ) {
        private val baseTypeface: Typeface = when (options.typeface) {
            ReaderTypeface.SANS -> Typeface.SANS_SERIF
            ReaderTypeface.SERIF -> Typeface.SERIF
            ReaderTypeface.MONOSPACE -> Typeface.MONOSPACE
        }
        private val boldTypeface: Typeface = when (options.typeface) {
            ReaderTypeface.SANS -> SANS_BOLD
            ReaderTypeface.SERIF -> SERIF_BOLD
            ReaderTypeface.MONOSPACE -> MONO_BOLD
        }
        private val italicTypeface: Typeface = when (options.typeface) {
            ReaderTypeface.SANS -> SANS_ITALIC
            ReaderTypeface.SERIF -> SERIF_ITALIC
            ReaderTypeface.MONOSPACE -> MONO_ITALIC
        }

        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_BLACK
            typeface = baseTypeface
            textSize = MarkdownPdfLayoutMath.BODY_TEXT_PT
        }
        private val markerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_SECONDARY
            typeface = baseTypeface
            textSize = MarkdownPdfLayoutMath.BODY_TEXT_PT
        }
        private val codePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_BLACK
            typeface = Typeface.MONOSPACE
            textSize = MarkdownPdfLayoutMath.CODE_TEXT_PT
        }
        private val codeLangPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_SECONDARY
            typeface = MONO_BOLD
            textSize = 8.0f
        }
        private val tableBodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_BLACK
            typeface = baseTypeface
            textSize = MarkdownPdfLayoutMath.TABLE_TEXT_PT
        }
        private val tableHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_BLACK
            typeface = boldTypeface
            textSize = MarkdownPdfLayoutMath.TABLE_TEXT_PT
        }
        private val noticePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_SECONDARY
            typeface = italicTypeface
            textSize = 8.2f
        }
        private val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COLOR_INK_SECONDARY
            typeface = baseTypeface
            textSize = MarkdownPdfLayoutMath.FOOTER_TEXT_PT
            textAlign = Paint.Align.RIGHT
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.BUTT
            strokeJoin = Paint.Join.MITER
        }
        private val checkmarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.2f
            color = COLOR_PAPER_WHITE
        }
        private val checkboxRect = RectF()
        private val mathMeasurer = AndroidMathTextMeasurer()
        private val mathPainter = MathCanvasPainter()

        private var activePage: PdfDocument.Page? = null
        private var cursorY: Float = MarkdownPdfLayoutMath.CONTENT_TOP_PT

        var pageCount: Int = 0
            private set
        var truncatedAtPageLimit: Boolean = false
            private set

        fun renderAll(blocks: List<RenderBlock>) {
            startNewPage()
            for (block in blocks) {
                if (isCancelled()) throw CancellationException("PDF export cancelled")
                if (truncatedAtPageLimit) break
                when (block) {
                    is RenderBlock.Heading -> renderHeading(block)
                    is RenderBlock.Paragraph -> renderParagraph(block)
                    is RenderBlock.BlockQuote -> renderBlockQuote(block)
                    is RenderBlock.ListItem -> renderListItem(block)
                    is RenderBlock.CodeBlock -> renderCodeBlock(block)
                    is RenderBlock.ThematicBreak -> renderThematicBreak()
                    is RenderBlock.Table -> renderTable(block)
                    is RenderBlock.MathBlock -> renderMathBlock(block)
                }
            }
        }

        fun finishCurrentPage() {
            val page = activePage ?: return
            drawPageFooter(page.canvas, pageCount)
            pdf.finishPage(page)
            activePage = null
        }

        fun abortOpenPageIfNeeded() {
            val page = activePage ?: return
            activePage = null
            pdf.finishPage(page)
        }

        private fun startNewPage(): Boolean {
            if (isCancelled()) throw CancellationException("PDF export cancelled")
            if (pageCount >= MarkdownPdfLayoutMath.MAX_PDF_PAGES) {
                truncatedAtPageLimit = true
                return false
            }
            finishCurrentPage()
            pageCount += 1
            val info = PdfDocument.PageInfo.Builder(
                MarkdownPdfLayoutMath.A4_WIDTH_PT,
                MarkdownPdfLayoutMath.A4_HEIGHT_PT,
                pageCount
            ).create()
            val page = pdf.startPage(info)
            page.canvas.drawColor(COLOR_PAPER_WHITE)
            activePage = page
            cursorY = MarkdownPdfLayoutMath.CONTENT_TOP_PT
            return true
        }

        private fun currentCanvas(): Canvas = requireNotNull(activePage) { "Active PDF page missing" }.canvas

        private fun applyTopSpacing(spacePt: Float) {
            if (cursorY > MarkdownPdfLayoutMath.CONTENT_TOP_PT + 0.5f) {
                cursorY += spacePt
            }
        }

        private fun renderHeading(block: RenderBlock.Heading) {
            val topSpace = when (block.level) {
                1 -> 16f
                2 -> 14f
                3 -> 11f
                else -> 9f
            }
            val bottomSpace = when (block.level) {
                1 -> 8f
                2 -> 7f
                else -> 4.5f
            }
            val underlineGap = if (block.level <= 2) 4.5f else 0f

            textPaint.typeface = boldTypeface
            textPaint.color = COLOR_INK_BLACK
            textPaint.textSize = MarkdownPdfLayoutMath.headingTextPt(block.level)
            val spanned = buildPdfSpanned(block.text, block.spans)
            val layout = buildStaticLayout(
                text = spanned,
                paint = textPaint,
                widthPx = MarkdownPdfLayoutMath.CONTENT_WIDTH_PT.toInt(),
                lineMult = ReaderTypography.headingLineMultiplier(block.level)
            )
            val totalHeight = layout.height + underlineGap + bottomSpace

            applyTopSpacing(topSpace)
            if (MarkdownPdfLayoutMath.shouldPushHeadingToNextPage(
                    cursorY = cursorY,
                    headingTotalHeight = totalHeight,
                    keepWithNextHeight = MIN_KEEP_WITH_NEXT_PT
                )
            ) {
                if (!startNewPage()) return
            }

            renderPaginatedStaticLayout(
                layout = layout,
                originX = MarkdownPdfLayoutMath.MARGIN_H_PT,
                spans = block.spans
            )
            if (truncatedAtPageLimit) return

            if (block.level <= 2) {
                val lineY = cursorY + 2.5f
                if (lineY <= MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT) {
                    fillPaint.color = COLOR_HAIRLINE
                    currentCanvas().drawRect(
                        MarkdownPdfLayoutMath.MARGIN_H_PT,
                        lineY,
                        MarkdownPdfLayoutMath.MARGIN_H_PT + MarkdownPdfLayoutMath.CONTENT_WIDTH_PT,
                        lineY + 0.6f,
                        fillPaint
                    )
                }
                cursorY += underlineGap
            }
            cursorY += bottomSpace
        }

        private fun renderParagraph(block: RenderBlock.Paragraph) {
            applyTopSpacing(3.5f)
            textPaint.typeface = baseTypeface
            textPaint.color = COLOR_INK_BLACK
            textPaint.textSize = MarkdownPdfLayoutMath.BODY_TEXT_PT
            val spanned = buildPdfSpanned(block.text, block.spans)
            val layout = buildStaticLayout(
                text = spanned,
                paint = textPaint,
                widthPx = MarkdownPdfLayoutMath.CONTENT_WIDTH_PT.toInt(),
                lineMult = MarkdownPdfLayoutMath.BODY_LINE_MULT
            )
            renderPaginatedStaticLayout(
                layout = layout,
                originX = MarkdownPdfLayoutMath.MARGIN_H_PT,
                spans = block.spans
            )
            cursorY += 6.5f
        }

        private fun renderBlockQuote(block: RenderBlock.BlockQuote) {
            applyTopSpacing(4f)
            val depth = block.depth.coerceIn(1, ReaderTypography.MAX_VISUAL_QUOTE_DEPTH)
            val indent = depth * QUOTE_BAR_STEP_PT + QUOTE_TEXT_GAP_PT
            val textWidth = (MarkdownPdfLayoutMath.CONTENT_WIDTH_PT - indent).coerceAtLeast(80f)

            textPaint.typeface = italicTypeface
            textPaint.color = COLOR_INK_SECONDARY
            textPaint.textSize = MarkdownPdfLayoutMath.BODY_TEXT_PT
            val spanned = buildPdfSpanned(block.text, block.spans)
            val layout = buildStaticLayout(
                text = spanned,
                paint = textPaint,
                widthPx = textWidth.toInt(),
                lineMult = MarkdownPdfLayoutMath.BODY_LINE_MULT
            )

            renderPaginatedStaticLayout(
                layout = layout,
                originX = MarkdownPdfLayoutMath.MARGIN_H_PT + indent,
                spans = block.spans,
                onSliceDrawn = { canvas, sliceTopY, sliceBottomY, _ ->
                    if (sliceBottomY <= sliceTopY + 2f) return@renderPaginatedStaticLayout
                    fillPaint.color = COLOR_ACCENT_PRINT
                    for (d in 0 until depth) {
                        val barLeft = MarkdownPdfLayoutMath.MARGIN_H_PT + d * QUOTE_BAR_STEP_PT
                        canvas.drawRect(
                            barLeft,
                            sliceTopY + 1f,
                            barLeft + QUOTE_BAR_WIDTH_PT,
                            sliceBottomY - 1f,
                            fillPaint
                        )
                    }
                }
            )
            cursorY += 6f
        }

        private fun renderListItem(block: RenderBlock.ListItem) {
            applyTopSpacing(if (block.checked != null) 4.5f else 2.5f)
            val visualDepth = block.depth.coerceIn(0, ReaderTypography.MAX_VISUAL_LIST_DEPTH)
            val depthOffset = visualDepth * LIST_INDENT_STEP_PT
            val markerGutter = if (block.ordered) {
                maxOf(LIST_MARKER_GUTTER_PT, ceil(markerPaint.measureText("${block.ordinal}.")) + 4f)
            } else {
                LIST_MARKER_GUTTER_PT
            }
            val indent = depthOffset + markerGutter
            val textWidth = (MarkdownPdfLayoutMath.CONTENT_WIDTH_PT - indent).coerceAtLeast(80f)

            textPaint.typeface = baseTypeface
            textPaint.color = COLOR_INK_BLACK
            textPaint.textSize = MarkdownPdfLayoutMath.BODY_TEXT_PT
            val spanned = buildPdfSpanned(block.text, block.spans)
            val layout = buildStaticLayout(
                text = spanned,
                paint = textPaint,
                widthPx = textWidth.toInt(),
                lineMult = MarkdownPdfLayoutMath.BODY_LINE_MULT
            )

            val firstLineRelBaseline = if (layout.lineCount > 0) {
                (layout.getLineBaseline(0) - layout.getLineTop(0)).toFloat()
            } else {
                MarkdownPdfLayoutMath.BODY_TEXT_PT
            }
            val markerOriginX = MarkdownPdfLayoutMath.MARGIN_H_PT + depthOffset
            val textOriginX = MarkdownPdfLayoutMath.MARGIN_H_PT + indent

            renderPaginatedStaticLayout(
                layout = layout,
                originX = textOriginX,
                spans = block.spans,
                onSliceDrawn = { canvas, sliceTopY, _, isFirstSlice ->
                    if (!isFirstSlice) return@renderPaginatedStaticLayout
                    val baselineY = sliceTopY + firstLineRelBaseline
                    val capCenterY = baselineY - MarkdownPdfLayoutMath.BODY_TEXT_PT * 0.34f
                    when {
                        block.checked != null -> drawPdfCheckbox(
                            canvas = canvas,
                            left = markerOriginX + 1.5f,
                            centerY = capCenterY,
                            checked = block.checked == true
                        )

                        block.ordered -> {
                            val label = "${block.ordinal}."
                            val w = markerPaint.measureText(label)
                            val x = (textOriginX - w - 3.5f).coerceAtLeast(markerOriginX)
                            canvas.drawText(label, x, baselineY, markerPaint)
                        }

                        else -> {
                            fillPaint.color = COLOR_INK_SECONDARY
                            canvas.drawCircle(markerOriginX + 5f, capCenterY, 1.8f, fillPaint)
                        }
                    }
                }
            )
            cursorY += if (block.checked != null) 4.5f else 3.0f
        }

        private fun drawPdfCheckbox(canvas: Canvas, left: Float, centerY: Float, checked: Boolean) {
            val size = 8.8f
            val top = centerY - size / 2f
            checkboxRect.set(left, top, left + size, top + size)
            val radius = 1.6f
            if (checked) {
                fillPaint.color = COLOR_ACCENT_PRINT
                canvas.drawRoundRect(checkboxRect, radius, radius, fillPaint)

                canvas.drawLine(
                    checkboxRect.left + size * 0.22f,
                    checkboxRect.top + size * 0.52f,
                    checkboxRect.left + size * 0.43f,
                    checkboxRect.top + size * 0.72f,
                    checkmarkPaint
                )
                canvas.drawLine(
                    checkboxRect.left + size * 0.43f,
                    checkboxRect.top + size * 0.72f,
                    checkboxRect.left + size * 0.78f,
                    checkboxRect.top + size * 0.30f,
                    checkmarkPaint
                )
            } else {
                strokePaint.color = COLOR_INK_SECONDARY
                strokePaint.strokeWidth = 0.9f
                canvas.drawRoundRect(checkboxRect, radius, radius, strokePaint)
            }
        }

        private fun renderCodeBlock(block: RenderBlock.CodeBlock) {
            applyTopSpacing(6f)
            val hasLang = block.language.isNotBlank()
            val headerH = if (hasLang) CODE_HEADER_HEIGHT_PT else 0f
            val codeText = block.code.ifEmpty { " " }
            val innerWidth = (MarkdownPdfLayoutMath.CONTENT_WIDTH_PT - CODE_PAD_H_PT * 2f).coerceAtLeast(80f)
            val layout = buildStaticLayout(
                text = codeText,
                paint = codePaint,
                widthPx = innerWidth.toInt(),
                lineMult = MarkdownPdfLayoutMath.CODE_LINE_MULT
            )

            val tops = IntArray(layout.lineCount) { layout.getLineTop(it) }
            val bottoms = IntArray(layout.lineCount) { layout.getLineBottom(it) }
            val firstAvail = (MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT - cursorY - headerH - CODE_PAD_V_PT * 2f)
                .coerceAtLeast(0f)
            val fullAvail = (MarkdownPdfLayoutMath.CONTENT_HEIGHT_PT - CODE_PAD_V_PT * 2f).coerceAtLeast(1f)
            val firstSliceFullAvail = (MarkdownPdfLayoutMath.CONTENT_HEIGHT_PT - headerH - CODE_PAD_V_PT * 2f)
                .coerceAtLeast(1f)
            val plan = MarkdownPdfLayoutMath.planLinePagination(
                lineTops = tops,
                lineBottoms = bottoms,
                firstPageAvailableHeight = firstAvail,
                fullPageHeight = fullAvail,
                firstSliceFullPageHeight = firstSliceFullAvail
            )

            if (plan.startOnNewPage) {
                if (!startNewPage()) return
            }

            plan.slices.forEachIndexed { sliceIdx, range ->
                if (sliceIdx > 0 && !startNewPage()) return
                val isFirst = sliceIdx == 0
                val sliceHeaderH = if (isFirst && hasLang) headerH else 0f
                val clipTop = layout.getLineTop(range.first).toFloat()
                val clipBottom = layout.getLineBottom(range.last).toFloat()
                val textSliceH = (clipBottom - clipTop).coerceAtLeast(0f)
                val boxTop = cursorY
                val boxBottom = (boxTop + sliceHeaderH + CODE_PAD_V_PT * 2f + textSliceH)
                    .coerceAtMost(MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT)
                val boxLeft = MarkdownPdfLayoutMath.MARGIN_H_PT
                val boxRight = boxLeft + MarkdownPdfLayoutMath.CONTENT_WIDTH_PT

                val canvas = currentCanvas()
                fillPaint.color = COLOR_SURFACE_TINT
                canvas.drawRoundRect(boxLeft, boxTop, boxRight, boxBottom, 4f, 4f, fillPaint)

                if (sliceHeaderH > 0f) {
                    val langBaseline = boxTop + sliceHeaderH * 0.68f
                    canvas.drawText(block.language, boxLeft + CODE_PAD_H_PT, langBaseline, codeLangPaint)
                    fillPaint.color = COLOR_HAIRLINE
                    canvas.drawRect(
                        boxLeft,
                        boxTop + sliceHeaderH,
                        boxRight,
                        boxTop + sliceHeaderH + 0.5f,
                        fillPaint
                    )
                }

                val textTopOnPage = boxTop + sliceHeaderH + CODE_PAD_V_PT
                val maxVisibleClipBottom = (clipTop + (boxBottom - CODE_PAD_V_PT - textTopOnPage))
                    .coerceAtMost(clipBottom)
                canvas.withSave {
                    translate(boxLeft + CODE_PAD_H_PT, textTopOnPage - clipTop)
                    clipRect(0f, clipTop, innerWidth + 2f, maxVisibleClipBottom)
                    layout.draw(this)
                }

                strokePaint.color = COLOR_HAIRLINE
                strokePaint.strokeWidth = 0.6f
                canvas.drawRoundRect(boxLeft, boxTop, boxRight, boxBottom, 4f, 4f, strokePaint)

                cursorY = boxBottom
            }
            cursorY += 8f
        }

        private fun renderThematicBreak() {
            applyTopSpacing(8f)
            if (cursorY + 12f > MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT) {
                if (!startNewPage()) return
            }
            val y = cursorY + 4f
            fillPaint.color = COLOR_HAIRLINE
            currentCanvas().drawRect(
                MarkdownPdfLayoutMath.MARGIN_H_PT,
                y,
                MarkdownPdfLayoutMath.MARGIN_H_PT + MarkdownPdfLayoutMath.CONTENT_WIDTH_PT,
                y + 0.75f,
                fillPaint
            )
            cursorY = y + 8.75f
        }

        private fun renderMathBlock(block: RenderBlock.MathBlock) {
            applyTopSpacing(8f)
            val box = MathLayoutEngine.layout(
                node = block.ast,
                baseFontSize = MarkdownPdfLayoutMath.BODY_TEXT_PT * 1.08f,
                isDisplay = true,
                measurer = mathMeasurer
            )
            val maxW = MarkdownPdfLayoutMath.CONTENT_WIDTH_PT
            val verticalPad = 4f
            val maxH = (MarkdownPdfLayoutMath.CONTENT_HEIGHT_PT - verticalPad * 2f).coerceAtLeast(1f)
            val widthScale = if (box.width > maxW && box.width > 0f) maxW / box.width else 1.0f
            val heightScale = if (box.height > maxH && box.height > 0f) maxH / box.height else 1.0f
            val fitScale = minOf(widthScale, heightScale).coerceAtLeast(0.40f)
            val scaledW = box.width * fitScale
            val scaledH = box.height * fitScale
            val originX = MarkdownPdfLayoutMath.MARGIN_H_PT + ((maxW - scaledW) / 2f).coerceAtLeast(0f)

            if (scaledH <= maxH) {
                if (cursorY + scaledH + verticalPad * 2f > MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT &&
                    cursorY > MarkdownPdfLayoutMath.CONTENT_TOP_PT + 0.5f
                ) {
                    if (!startNewPage()) return
                }
                val topY = cursorY + verticalPad
                currentCanvas().withSave {
                    clipRect(
                        MarkdownPdfLayoutMath.MARGIN_H_PT,
                        MarkdownPdfLayoutMath.CONTENT_TOP_PT,
                        MarkdownPdfLayoutMath.MARGIN_H_PT + maxW,
                        MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT
                    )
                    val tagRightPad = 1.5f
                    if (box is MathBox.TaggedBox &&
                        fitScale == 1.0f &&
                        maxW >= box.body.width + (box.tag.width + box.gap + tagRightPad) * 2f
                    ) {
                        val baselineY = topY + box.ascent
                        val bodyOriginX = MarkdownPdfLayoutMath.MARGIN_H_PT + (maxW - box.body.width) / 2f
                        val tagOriginX = MarkdownPdfLayoutMath.MARGIN_H_PT + maxW - box.tag.width - tagRightPad
                        mathPainter.draw(this, box.body, bodyOriginX, baselineY, COLOR_INK_BLACK)
                        mathPainter.draw(this, box.tag, tagOriginX, baselineY, COLOR_INK_BLACK)
                    } else {
                        translate(originX, topY)
                        if (fitScale < 1.0f) {
                            scale(fitScale, fitScale)
                        }
                        mathPainter.draw(
                            canvas = this,
                            box = box,
                            originX = 0f,
                            baselineY = box.ascent,
                            inkColor = COLOR_INK_BLACK
                        )
                    }
                }
                cursorY = (topY + scaledH + verticalPad + 6f).coerceAtMost(MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT)
                return
            }

            // Extremely tall multi-row equation (> full page even at minimum readable scale):
            // paginate vertically across pages so content is never silently truncated.
            if (cursorY > MarkdownPdfLayoutMath.CONTENT_TOP_PT + 0.5f) {
                if (!startNewPage()) return
            }
            var drawnH = 0f
            while (drawnH < scaledH - 0.5f) {
                if (isCancelled()) throw CancellationException("PDF export cancelled")
                if (truncatedAtPageLimit) return
                val availH = (MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT - cursorY - verticalPad).coerceAtLeast(1f)
                val sliceH = (scaledH - drawnH).coerceAtMost(availH)
                val sliceTopY = cursorY + if (drawnH == 0f) verticalPad else 0f
                currentCanvas().withSave {
                    clipRect(
                        MarkdownPdfLayoutMath.MARGIN_H_PT,
                        sliceTopY,
                        MarkdownPdfLayoutMath.MARGIN_H_PT + maxW,
                        (sliceTopY + sliceH).coerceAtMost(MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT)
                    )
                    translate(originX, sliceTopY - drawnH)
                    if (fitScale < 1.0f) {
                        scale(fitScale, fitScale)
                    }
                    mathPainter.draw(
                        canvas = this,
                        box = box,
                        originX = 0f,
                        baselineY = box.ascent,
                        inkColor = COLOR_INK_BLACK
                    )
                }
                drawnH += sliceH
                cursorY = (sliceTopY + sliceH).coerceAtMost(MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT)
                if (drawnH < scaledH - 0.5f) {
                    if (!startNewPage()) return
                }
            }
            cursorY = (cursorY + 6f).coerceAtMost(MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT)
        }

        private fun renderTable(block: RenderBlock.Table) {
            val cols = block.columnCount
            if (cols <= 0 || block.rowCount <= 0) return
            val maxRowsByBudget = (MarkdownPdfLayoutMath.MAX_TABLE_RENDERED_CELLS / cols).coerceAtLeast(1)
            val availableRows = block.cells.size / cols
            val rows = minOf(block.rowCount, availableRows, maxRowsByBudget)
            if (rows <= 0) return

            applyTopSpacing(7f)

            val totalCells = rows * cols
            val spannedCells = arrayOfNulls<CharSequence>(totalCells)
            val desiredWidths = FloatArray(cols) { 36f }
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val cell = block.cells[idx]
                    val paint = if (cell.isHeader) tableHeaderPaint else tableBodyPaint
                    val spanned = buildPdfSpanned(cell.text, cell.spans)
                    spannedCells[idx] = spanned
                    val desired = ceil(Layout.getDesiredWidth(spanned, paint)) + TABLE_CELL_PAD_H_PT * 2f
                    if (desired > desiredWidths[c]) desiredWidths[c] = desired
                }
            }

            val colWidths = MarkdownPdfLayoutMath.computeTableColumnWidths(
                desiredWidths = desiredWidths,
                availableWidth = MarkdownPdfLayoutMath.CONTENT_WIDTH_PT
            )
            val colPadH = FloatArray(cols) { c ->
                minOf(TABLE_CELL_PAD_H_PT, ((colWidths[c] - 2f) / 2f).coerceAtLeast(0f))
            }
            val tableWidth = colWidths.sum()

            val cellLayouts = arrayOfNulls<StaticLayout>(totalCells)
            val rowHeights = FloatArray(rows)
            for (r in 0 until rows) {
                var maxRowH = 18f
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val cell = block.cells[idx]
                    val spanned = spannedCells[idx] ?: continue
                    val paint = if (cell.isHeader) tableHeaderPaint else tableBodyPaint
                    val align = when (block.alignments.getOrNull(c) ?: TableAlignment.NONE) {
                        TableAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                        TableAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                        TableAlignment.LEFT, TableAlignment.NONE -> Layout.Alignment.ALIGN_NORMAL
                    }
                    val availW = (colWidths[c] - colPadH[c] * 2f).coerceAtLeast(1f)
                    val sl = buildStaticLayout(
                        text = spanned,
                        paint = paint,
                        widthPx = availW.toInt(),
                        lineMult = MarkdownPdfLayoutMath.TABLE_LINE_MULT,
                        alignment = align
                    )
                    cellLayouts[idx] = sl
                    val cellH = sl.height + TABLE_CELL_PAD_V_PT * 2f
                    if (cellH > maxRowH) maxRowH = cellH
                }
                rowHeights[r] = maxRowH
            }

            val firstRowIsHeader = (0 until cols).any { c -> block.cells[c].isHeader }
            // Keep header row paired with at least the first data row so headers are never orphaned.
            if (firstRowIsHeader &&
                rows > 1 &&
                cursorY > MarkdownPdfLayoutMath.CONTENT_TOP_PT + 0.5f &&
                cursorY + rowHeights[0] + rowHeights[1] > MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT &&
                rowHeights[0] + rowHeights[1] <= MarkdownPdfLayoutMath.CONTENT_HEIGHT_PT
            ) {
                if (!startNewPage()) return
            }

            for (r in 0 until rows) {
                if (isCancelled()) throw CancellationException("PDF export cancelled")
                if (truncatedAtPageLimit) return
                val rowH = rowHeights[r]
                if (cursorY + rowH > MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT &&
                    cursorY > MarkdownPdfLayoutMath.CONTENT_TOP_PT + 0.5f
                ) {
                    if (!startNewPage()) return
                    // Repeat table header row automatically when a table flows across pages.
                    if (firstRowIsHeader && r > 0 && rowHeights[0] + rowH <= MarkdownPdfLayoutMath.CONTENT_HEIGHT_PT) {
                        drawTableRowPaginated(
                            block,
                            0,
                            cols,
                            colWidths,
                            colPadH,
                            tableWidth,
                            rowHeights[0],
                            cellLayouts
                        )
                    }
                }
                drawTableRowPaginated(block, r, cols, colWidths, colPadH, tableWidth, rowH, cellLayouts)
            }

            if (rows < block.rowCount && !truncatedAtPageLimit) {
                val notice = options.tableTruncatedNotice(rows, block.rowCount)
                val noticeLayout = buildStaticLayout(
                    text = notice,
                    paint = noticePaint,
                    widthPx = MarkdownPdfLayoutMath.CONTENT_WIDTH_PT.toInt(),
                    lineMult = 1.25f
                )
                cursorY += 3f
                renderPaginatedStaticLayout(noticeLayout, MarkdownPdfLayoutMath.MARGIN_H_PT)
            }
            cursorY += 8f
        }

        private fun drawTableRowPaginated(
            block: RenderBlock.Table,
            rowIndex: Int,
            cols: Int,
            colWidths: FloatArray,
            colPadH: FloatArray,
            tableWidth: Float,
            rowHeight: Float,
            cellLayouts: Array<StaticLayout?>
        ) {
            var remainingYOffset = 0f
            while (remainingYOffset < rowHeight - 0.5f) {
                if (isCancelled()) throw CancellationException("PDF export cancelled")
                if (truncatedAtPageLimit) return
                val availH = (MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT - cursorY).coerceAtLeast(1f)
                val sliceH = (rowHeight - remainingYOffset).coerceAtMost(availH)
                drawTableRowSlice(
                    block = block,
                    rowIndex = rowIndex,
                    cols = cols,
                    colWidths = colWidths,
                    colPadH = colPadH,
                    tableWidth = tableWidth,
                    yOffsetInRow = remainingYOffset,
                    sliceHeight = sliceH,
                    cellLayouts = cellLayouts
                )
                remainingYOffset += sliceH
                if (remainingYOffset < rowHeight - 0.5f) {
                    if (!startNewPage()) return
                }
            }
        }

        private fun drawTableRowSlice(
            block: RenderBlock.Table,
            rowIndex: Int,
            cols: Int,
            colWidths: FloatArray,
            colPadH: FloatArray,
            tableWidth: Float,
            yOffsetInRow: Float,
            sliceHeight: Float,
            cellLayouts: Array<StaticLayout?>
        ) {
            val canvas = currentCanvas()
            val topY = cursorY
            val bottomY = topY + sliceHeight
            var x = MarkdownPdfLayoutMath.MARGIN_H_PT

            for (c in 0 until cols) {
                val colW = colWidths[c]
                val idx = rowIndex * cols + c
                val cell = block.cells[idx]
                if (cell.isHeader) {
                    fillPaint.color = COLOR_SURFACE_TINT
                    canvas.drawRect(x, topY, x + colW, bottomY, fillPaint)
                }
                val sl = cellLayouts[idx]
                if (sl != null) {
                    canvas.withSave {
                        clipRect(x + 0.5f, topY + 0.5f, x + colW - 0.5f, bottomY - 0.5f)
                        translate(x + colPadH[c], topY + TABLE_CELL_PAD_V_PT - yOffsetInRow)
                        if (!cell.isHeader) {
                            InlineCodeBackgroundPainter.draw(
                                canvas = this,
                                layout = sl,
                                spans = cell.spans,
                                bgColor = COLOR_SURFACE_TINT,
                                paint = fillPaint,
                                rect = checkboxRect,
                                visibleClipTop = yOffsetInRow - TABLE_CELL_PAD_V_PT,
                                visibleClipBottom = yOffsetInRow - TABLE_CELL_PAD_V_PT + sliceHeight
                            )
                        }
                        sl.draw(this)
                    }
                }
                x += colW
            }

            strokePaint.color = COLOR_HAIRLINE
            strokePaint.strokeWidth = 0.5f
            val leftX = MarkdownPdfLayoutMath.MARGIN_H_PT
            val rightX = leftX + tableWidth
            canvas.drawRect(leftX, topY, rightX, bottomY, strokePaint)
            var dividerX = leftX
            for (c in 0 until cols - 1) {
                dividerX += colWidths[c]
                canvas.drawLine(dividerX, topY, dividerX, bottomY, strokePaint)
            }
            cursorY = bottomY
        }

        private fun renderPaginatedStaticLayout(
            layout: StaticLayout,
            originX: Float,
            spans: List<InlineSpan> = emptyList(),
            onSliceDrawn: ((canvas: Canvas, sliceTopY: Float, sliceBottomY: Float, isFirstSlice: Boolean) -> Unit)? =
                null
        ) {
            if (layout.lineCount <= 0) return
            val tops = IntArray(layout.lineCount) { layout.getLineTop(it) }
            val bottoms = IntArray(layout.lineCount) { layout.getLineBottom(it) }
            val firstAvail = (MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT - cursorY).coerceAtLeast(0f)
            val plan = MarkdownPdfLayoutMath.planLinePagination(
                lineTops = tops,
                lineBottoms = bottoms,
                firstPageAvailableHeight = firstAvail,
                fullPageHeight = MarkdownPdfLayoutMath.CONTENT_HEIGHT_PT
            )

            if (plan.startOnNewPage && !startNewPage()) return

            plan.slices.forEachIndexed { idx, range ->
                if (idx > 0 && !startNewPage()) return
                val clipTop = layout.getLineTop(range.first).toFloat()
                val clipBottom = layout.getLineBottom(range.last).toFloat()
                val rawSliceH = (clipBottom - clipTop).coerceAtLeast(0f)
                val maxAvail = (MarkdownPdfLayoutMath.CONTENT_BOTTOM_PT - cursorY).coerceAtLeast(0f)
                val sliceH = rawSliceH.coerceAtMost(maxAvail)
                val sliceTopY = cursorY
                val sliceBottomY = sliceTopY + sliceH

                val canvas = currentCanvas()
                canvas.withSave {
                    translate(originX, sliceTopY - clipTop)
                    clipRect(-2f, clipTop, layout.width.toFloat() + 2f, clipTop + sliceH)
                    InlineCodeBackgroundPainter.draw(
                        canvas = this,
                        layout = layout,
                        spans = spans,
                        bgColor = COLOR_SURFACE_TINT,
                        paint = fillPaint,
                        rect = checkboxRect,
                        visibleClipTop = clipTop,
                        visibleClipBottom = clipTop + sliceH
                    )
                    layout.draw(this)
                }
                onSliceDrawn?.invoke(canvas, sliceTopY, sliceBottomY, idx == 0)
                cursorY = sliceBottomY
            }
        }

        private fun drawPageFooter(canvas: Canvas, pageNumber: Int) {
            canvas.drawText(
                pageNumber.toString(),
                MarkdownPdfLayoutMath.A4_WIDTH_PT - MarkdownPdfLayoutMath.MARGIN_H_PT,
                MarkdownPdfLayoutMath.FOOTER_BASELINE_Y_PT,
                footerPaint
            )
        }

        private fun buildPdfSpanned(text: String, spans: List<InlineSpan>): CharSequence {
            if (text.isEmpty() || spans.isEmpty()) return text
            val builder = SpannableStringBuilder(text)
            val len = text.length
            for (span in spans) {
                val start = span.startUtf16.coerceIn(0, len)
                val end = span.endUtf16.coerceIn(start, len)
                if (start >= end) continue
                when (span.style) {
                    InlineStyle.STRONG -> builder.setSpan(
                        StyleSpan(Typeface.BOLD),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )

                    InlineStyle.EMPHASIS -> builder.setSpan(
                        StyleSpan(Typeface.ITALIC),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )

                    InlineStyle.STRIKETHROUGH -> builder.setSpan(
                        StrikethroughSpan(),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )

                    InlineStyle.CODE -> {
                        builder.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        builder.setSpan(
                            RelativeSizeSpan(INLINE_CODE_SIZE_MULT),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }

                    InlineStyle.LINK -> {
                        builder.setSpan(
                            ForegroundColorSpan(COLOR_LINK_PRINT),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        builder.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }

                    InlineStyle.MATH -> {
                        val ast = span.mathAst ?: continue
                        builder.setSpan(
                            InlineMathSpan(ast = ast, highlightBgColor = null, inkColorOverride = null),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
            }
            return builder
        }

        private fun buildStaticLayout(
            text: CharSequence,
            paint: TextPaint,
            widthPx: Int,
            lineMult: Float,
            alignment: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL
        ): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(1))
            .setAlignment(alignment)
            .setLineSpacing(0f, lineMult)
            .setIncludePad(false)
            .build()
    }
}
