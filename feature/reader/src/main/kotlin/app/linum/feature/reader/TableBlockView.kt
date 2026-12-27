package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import androidx.core.view.ViewCompat
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.RenderBlock
import app.linum.core.model.TableAlignment
import app.linum.core.model.ZoomState
import kotlin.math.abs
import kotlin.math.ceil

/**
 * High-speed single-Canvas GFM [RenderBlock.Table] renderer inside a [HorizontalScrollView].
 *
 * Draws cells with `StaticLayout`, column alignments, per-cell header tinting, crisp `1 dp`
 * borders, glyph-accurate link hit-testing, TalkBack summaries/link actions, and safe cell-count
 * bounding against oversized tables.
 */
@SuppressLint("ViewConstructor")
internal class TableBlockView(
    context: Context,
    private val palette: ReaderThemePalette,
    private val onLinkTapped: (String) -> Unit
) : FrameLayout(context) {

    private val scrollView: HorizontalScrollView
    private val gridView: TableGridCanvasView

    private val topPadPx: Int
    private val bottomPadPx: Int
    private var measuredSidePadPx: Int = 0

    private var boundTable: RenderBlock.Table? = null
    private var boundZoom: ZoomState = ZoomState()
    private var boundSearch: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY
    private var boundIsActiveSearchMatch: Boolean = false
    private var boundTypeface: ReaderTypeface = ReaderTypeface.SANS
    private var boundColumnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD

    init {
        topPadPx = palette.dp(ReaderTypography.TABLE_TOP_SPACING_DP)
        bottomPadPx = palette.dp(ReaderTypography.TABLE_BOTTOM_SPACING_DP)

        gridView = TableGridCanvasView(context, palette, onLinkTapped)
        scrollView = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = true
            addView(
                gridView,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        addView(
            scrollView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun bind(
        table: RenderBlock.Table,
        zoom: ZoomState,
        searchHighlight: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY,
        isActiveMatchBlock: Boolean = false,
        readerTypeface: ReaderTypeface = ReaderTypeface.SANS,
        columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
    ) {
        val isNewTable = boundTable != table
        val sameSearch = boundSearch.query == searchHighlight.query &&
            boundSearch.caseSensitive == searchHighlight.caseSensitive &&
            boundIsActiveSearchMatch == isActiveMatchBlock
        if (!isNewTable &&
            boundZoom == zoom &&
            sameSearch &&
            boundTypeface == readerTypeface &&
            boundColumnWidth == columnWidth
        ) {
            return
        }
        val gridChanged = isNewTable || boundZoom != zoom || !sameSearch || boundTypeface != readerTypeface
        val columnChanged = boundColumnWidth != columnWidth
        boundTable = table
        boundZoom = zoom
        boundSearch = searchHighlight
        boundIsActiveSearchMatch = isActiveMatchBlock
        boundTypeface = readerTypeface
        boundColumnWidth = columnWidth
        if (gridChanged) {
            gridView.bind(table, zoom, searchHighlight, isActiveMatchBlock, readerTypeface)
            if (isNewTable) {
                scrollView.scrollTo(0, 0)
            }
        }
        if (columnChanged) {
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val marginPx = palette.dp(ReaderTypography.HORIZONTAL_MARGIN_DP)
        val maxMeasurePx = palette.dp(boundColumnWidth.maxMeasureDp)
        val rawWidth = MeasureSpec.getSize(widthMeasureSpec)
        val totalWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED && rawWidth == 0) {
            palette.dp(ReaderTypography.MAX_MEASURE_DP) + marginPx * 2
        } else {
            rawWidth.coerceAtLeast(1)
        }
        val innerWidth = (totalWidth - marginPx * 2).coerceAtLeast(1)
        val targetWidth = innerWidth.coerceAtMost(maxMeasurePx)
        measuredSidePadPx = ((totalWidth - targetWidth) / 2).coerceAtLeast(marginPx)

        scrollView.measure(
            MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        setMeasuredDimension(totalWidth, topPadPx + scrollView.measuredHeight + bottomPadPx)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        scrollView.layout(
            measuredSidePadPx,
            topPadPx,
            measuredSidePadPx + scrollView.measuredWidth,
            topPadPx + scrollView.measuredHeight
        )
    }

    private class TableGridCanvasView(
        context: Context,
        private val palette: ReaderThemePalette,
        private val onLinkTapped: (String) -> Unit
    ) : View(context) {
        private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT
            color = palette.docText
            density = context.resources.displayMetrics.density
        }
        private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            color = palette.docText
            density = context.resources.displayMetrics.density
        }
        private val noticePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT
            color = palette.docTextSecondary
            density = context.resources.displayMetrics.density
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = palette.dpF(1f)
            color = palette.docDivider
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = palette.docCodeBackground
        }
        private val inlineCodeBgRect = RectF()
        private val cellPadH = palette.dp(12f)
        private val cellPadV = palette.dp(8f)
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val linkActionIds = ArrayList<Int>()

        private var table: RenderBlock.Table? = null
        private var currentZoomScale: Float = 1.0f
        private var currentSearch: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY
        private var currentIsActiveSearchMatch: Boolean = false
        private var renderedRows: Int = 0
        private var hasLinks: Boolean = false
        private var columnWidths: IntArray = IntArray(0)
        private var rowHeights: IntArray = IntArray(0)
        private var cellLayouts: Array<StaticLayout?> = emptyArray()
        private var truncationNoticeLayout: StaticLayout? = null
        private var gridHeightPx: Int = 0
        private var layoutBuilt: Boolean = false

        private var downX: Float = 0f
        private var downY: Float = 0f
        private var trackingTap: Boolean = false

        fun bind(
            model: RenderBlock.Table,
            zoom: ZoomState,
            searchHighlight: ReaderSearchHighlight,
            isActiveMatchBlock: Boolean,
            readerTypeface: ReaderTypeface
        ) {
            trackingTap = false
            table = model
            currentZoomScale = zoom.clampedScale
            currentSearch = searchHighlight
            currentIsActiveSearchMatch = isActiveMatchBlock
            val baseTf = when (readerTypeface) {
                ReaderTypeface.SANS -> Typeface.SANS_SERIF
                ReaderTypeface.SERIF -> Typeface.SERIF
                ReaderTypeface.MONOSPACE -> Typeface.MONOSPACE
            }
            val boldTf = when (readerTypeface) {
                ReaderTypeface.SANS -> BOLD_SANS
                ReaderTypeface.SERIF -> BOLD_SERIF
                ReaderTypeface.MONOSPACE -> BOLD_MONO
            }
            bodyPaint.typeface = baseTf
            headerPaint.typeface = boldTf
            noticePaint.typeface = baseTf
            val textSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                ReaderTypography.bodyTextSp(zoom) * 0.92f,
                resources.displayMetrics
            )
            bodyPaint.textSize = textSizePx
            headerPaint.textSize = textSizePx
            noticePaint.textSize = textSizePx * 0.88f

            renderedRows = computeRenderedRowCount(model)
            val renderedCellLimit = (renderedRows * model.columnCount).coerceAtMost(model.cells.size)
            hasLinks = false
            for (i in 0 until renderedCellLimit) {
                if (model.cells[i].spans.any { it.style == InlineStyle.LINK && it.linkTarget != null }) {
                    hasLinks = true
                    break
                }
            }

            contentDescription = buildTableContentDescription(model)
            updateLinkAccessibilityActions(model, renderedCellLimit)

            layoutBuilt = false
            requestLayout()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val model = table
            if (model == null || model.columnCount == 0 || renderedRows == 0) {
                setMeasuredDimension(1, 1)
                return
            }
            if (!layoutBuilt) {
                buildGridLayouts(model)
            }
            val totalW = columnWidths.sum().coerceAtLeast(1)
            val noticeH = truncationNoticeLayout?.let { it.height + cellPadV * 2 } ?: 0
            val totalH = (gridHeightPx + noticeH).coerceAtLeast(1)
            setMeasuredDimension(totalW, totalH)
        }

        override fun onDraw(canvas: Canvas) {
            val model = table ?: return
            if (!layoutBuilt || model.columnCount == 0 || renderedRows == 0) return

            val cols = model.columnCount
            val rows = renderedRows
            val totalW = width.toFloat()
            val gridH = gridHeightPx.toFloat()

            // Draw cells + per-cell header tinting.
            var y = 0f
            for (r in 0 until rows) {
                val rowH = rowHeights[r].toFloat()
                var x = 0f
                for (c in 0 until cols) {
                    val colW = columnWidths[c].toFloat()
                    val idx = r * cols + c
                    val cell = model.cells.getOrNull(idx)
                    if (cell?.isHeader == true) {
                        canvas.drawRect(x, y, x + colW, y + rowH, fillPaint)
                    }
                    val cellLayout = cellLayouts.getOrNull(idx)
                    if (cellLayout != null) {
                        canvas.withSave {
                            clipRect(x, y, x + colW, y + rowH)
                            translate(x + cellPadH, y + cellPadV)
                            if (cell != null && !cell.isHeader) {
                                InlineCodeBackgroundPainter.draw(
                                    canvas = this,
                                    layout = cellLayout,
                                    spans = cell.spans,
                                    bgColor = palette.docCodeBackground,
                                    paint = fillPaint,
                                    rect = inlineCodeBgRect
                                )
                            }
                            cellLayout.draw(this)
                        }
                    }
                    x += colW
                }
                y += rowH
                if (r < rows - 1) {
                    canvas.drawLine(0f, y, totalW, y, borderPaint)
                }
            }

            // Vertical column dividers.
            var colX = 0f
            for (c in 0 until cols - 1) {
                colX += columnWidths[c]
                canvas.drawLine(colX, 0f, colX, gridH, borderPaint)
            }

            // Outer hairline frame.
            val half = borderPaint.strokeWidth / 2f
            canvas.drawRect(half, half, totalW - half, gridH - half, borderPaint)

            // Optional truncation footer when oversized table rows were capped.
            truncationNoticeLayout?.let { notice ->
                canvas.withTranslation(cellPadH.toFloat(), gridH + cellPadV.toFloat()) {
                    notice.draw(this)
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!hasLinks) return false

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (findLinkAt(event.x, event.y) != null) {
                        downX = event.x
                        downY = event.y
                        trackingTap = true
                        return true
                    }
                    trackingTap = false
                    return false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (trackingTap && (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)) {
                        trackingTap = false
                    }
                    return trackingTap
                }

                MotionEvent.ACTION_UP -> {
                    if (trackingTap) {
                        trackingTap = false
                        val url = findLinkAt(event.x, event.y)
                        if (url != null) {
                            performClick()
                            onLinkTapped(url)
                            return true
                        }
                    }
                    return false
                }

                MotionEvent.ACTION_CANCEL -> {
                    trackingTap = false
                    return false
                }
            }
            return false
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun findLinkAt(x: Float, y: Float): String? {
            val model = table ?: return null
            if (!layoutBuilt || y < 0f || y >= gridHeightPx) return null

            var rowY = 0f
            var hitRow = -1
            for (r in rowHeights.indices) {
                if (y >= rowY && y < rowY + rowHeights[r]) {
                    hitRow = r
                    break
                }
                rowY += rowHeights[r]
            }
            if (hitRow < 0) return null

            var colX = 0f
            var hitCol = -1
            for (c in columnWidths.indices) {
                if (x >= colX && x < colX + columnWidths[c]) {
                    hitCol = c
                    break
                }
                colX += columnWidths[c]
            }
            if (hitCol < 0) return null

            val cellIdx = hitRow * model.columnCount + hitCol
            val cellLayout = cellLayouts.getOrNull(cellIdx) ?: return null
            val spans: List<InlineSpan> = model.cells.getOrNull(cellIdx)?.spans ?: return null
            return ReaderLinkHitTest.findLinkInLayout(
                layout = cellLayout,
                relX = x - (colX + cellPadH),
                relY = y - (rowY + cellPadV),
                spans = spans
            )
        }

        private fun buildGridLayouts(model: RenderBlock.Table) {
            val cols = model.columnCount
            val rows = renderedRows
            val minColW = palette.dp(BASE_MIN_COL_WIDTH_DP * currentZoomScale)
            val maxColW = palette.dp(BASE_MAX_COL_WIDTH_DP * currentZoomScale)
            val widths = IntArray(cols) { minColW }
            val totalCells = rows * cols
            val spannedCells = arrayOfNulls<CharSequence>(totalCells)

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val cell = model.cells.getOrNull(idx) ?: continue
                    val paint = if (cell.isHeader) headerPaint else bodyPaint
                    val spanned = ReaderSpanBuilder.build(
                        cell.text,
                        cell.spans,
                        palette,
                        currentSearch.copy(activeOccurrenceInBlock = -1),
                        currentIsActiveSearchMatch
                    )
                    spannedCells[idx] = spanned
                    val desired = ceil(Layout.getDesiredWidth(spanned, paint)).toInt() + cellPadH * 2
                    val clamped = desired.coerceIn(minColW, maxColW)
                    if (clamped > widths[c]) widths[c] = clamped
                }
            }

            val layouts = arrayOfNulls<StaticLayout>(totalCells)
            val heights = IntArray(rows)
            val minRowH = palette.dp(34f * currentZoomScale.coerceAtLeast(1f))
            for (r in 0 until rows) {
                var maxRowH = minRowH
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val cell = model.cells.getOrNull(idx) ?: continue
                    val spanned = spannedCells[idx] ?: continue
                    val paint = if (cell.isHeader) headerPaint else bodyPaint
                    val align = when (model.alignments.getOrNull(c) ?: TableAlignment.NONE) {
                        TableAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
                        TableAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                        TableAlignment.LEFT, TableAlignment.NONE -> Layout.Alignment.ALIGN_NORMAL
                    }
                    val availW = (widths[c] - cellPadH * 2).coerceAtLeast(1)
                    val sl = StaticLayout.Builder.obtain(spanned, 0, spanned.length, paint, availW)
                        .setAlignment(align)
                        .setLineSpacing(0f, 1.35f)
                        .setIncludePad(false)
                        .build()
                    layouts[idx] = sl
                    val cellH = sl.height + cellPadV * 2
                    if (cellH > maxRowH) maxRowH = cellH
                }
                heights[r] = maxRowH
            }

            val totalW = widths.sum().coerceAtLeast(1)
            truncationNoticeLayout = if (rows < model.rowCount) {
                val msg = context.getString(R.string.reader_table_truncated, rows, model.rowCount)
                val availNoticeW = (totalW - cellPadH * 2).coerceAtLeast(1)
                StaticLayout.Builder.obtain(msg, 0, msg.length, noticePaint, availNoticeW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(false)
                    .build()
            } else {
                null
            }

            columnWidths = widths
            rowHeights = heights
            gridHeightPx = heights.sum().coerceAtLeast(1)
            cellLayouts = layouts
            layoutBuilt = true
        }

        private fun computeRenderedRowCount(model: RenderBlock.Table): Int {
            if (model.columnCount <= 0 || model.rowCount <= 0) return 0
            val maxRowsByBudget = (MAX_RENDERED_CELLS / model.columnCount).coerceAtLeast(1)
            val availableRows = model.cells.size / model.columnCount
            return minOf(model.rowCount, availableRows, maxRowsByBudget)
        }

        private fun buildTableContentDescription(model: RenderBlock.Table): String {
            val preview = buildString {
                val previewRows = minOf(renderedRows, MAX_A11Y_PREVIEW_ROWS)
                for (r in 0 until previewRows) {
                    if (isNotEmpty()) append("; ")
                    for (c in 0 until model.columnCount) {
                        val cellText = model.cells.getOrNull(r * model.columnCount + c)?.text.orEmpty().trim()
                        if (c > 0) append(", ")
                        append(cellText)
                    }
                    if (length >= MAX_A11Y_PREVIEW_CHARS) break
                }
            }.take(MAX_A11Y_PREVIEW_CHARS)
            return context.getString(R.string.reader_table_summary, model.rowCount, model.columnCount, preview)
        }

        private fun updateLinkAccessibilityActions(model: RenderBlock.Table, cellLimit: Int) {
            for (actionId in linkActionIds) {
                ViewCompat.removeAccessibilityAction(this, actionId)
            }
            linkActionIds.clear()
            if (!hasLinks) return

            var added = 0
            for (i in 0 until cellLimit) {
                val cell = model.cells[i]
                for (span in cell.spans) {
                    val target = span.linkTarget ?: continue
                    if (span.style != InlineStyle.LINK) continue
                    val start = span.startUtf16.coerceIn(0, cell.text.length)
                    val end = span.endUtf16.coerceIn(start, cell.text.length)
                    val label = cell.text.substring(start, end).ifBlank { target }
                    val actionLabel = context.getString(R.string.reader_open_link_action, label)
                    val id = ViewCompat.addAccessibilityAction(this, actionLabel) { _, _ ->
                        onLinkTapped(target)
                        true
                    }
                    linkActionIds.add(id)
                    added += 1
                    if (added >= MAX_ACCESSIBILITY_LINK_ACTIONS) return
                }
            }
        }
    }

    private companion object {
        const val BASE_MIN_COL_WIDTH_DP: Float = 72f
        const val BASE_MAX_COL_WIDTH_DP: Float = 240f
        const val MAX_RENDERED_CELLS: Int = 4_000
        const val MAX_A11Y_PREVIEW_ROWS: Int = 6
        const val MAX_A11Y_PREVIEW_CHARS: Int = 400
        const val MAX_ACCESSIBILITY_LINK_ACTIONS: Int = 16
        val BOLD_SANS: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        val BOLD_SERIF: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        val BOLD_MONO: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
}
