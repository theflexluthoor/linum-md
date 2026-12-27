package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.RenderBlock
import app.linum.core.model.ZoomState
import kotlin.math.ceil

/**
 * Native Skia vector renderer for display-mode LaTeX mathematical blocks (`$$...$$`, `\[...\]`).
 *
 * Centers equations cleanly inside the user's [ColumnWidthPreference] measure on the strict
 * `#FFFFFF`/`#000000` document canvas (pinning `\tag{...}` labels flush-right when room permits),
 * scrolls smoothly horizontally when wide equations exceed the viewport width, reflows crisply on
 * pinch-to-zoom, highlights search hits, and supports long-press copy of the raw LaTeX source.
 */
@SuppressLint("ViewConstructor")
internal class MathBlockView(
    context: Context,
    private val palette: ReaderThemePalette,
    private val onCopyLatex: (String) -> Boolean
) : FrameLayout(context) {

    private val horizontalScroll: HorizontalScrollView
    private val mathCanvas: VectorMathCanvasView

    private val topPadPx: Int = palette.dp(ReaderTypography.MATH_TOP_SPACING_DP)
    private val bottomPadPx: Int = palette.dp(ReaderTypography.MATH_BOTTOM_SPACING_DP)
    private var measuredSidePadPx: Int = 0

    private var boundBlock: RenderBlock.MathBlock? = null
    private var boundZoom: ZoomState = ZoomState()
    private var boundSearch: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY
    private var boundIsActiveSearchMatch: Boolean = false
    private var boundColumnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD

    init {
        mathCanvas = VectorMathCanvasView(context, palette, onCopyLatex)
        horizontalScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = true
            addView(
                mathCanvas,
                LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        addView(
            horizontalScroll,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun bind(
        block: RenderBlock.MathBlock,
        zoom: ZoomState,
        searchHighlight: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY,
        isActiveMatchBlock: Boolean = false,
        columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
    ) {
        val isNewBlock = boundBlock != block
        val sameSearch = boundSearch.query == searchHighlight.query &&
            boundSearch.caseSensitive == searchHighlight.caseSensitive &&
            boundIsActiveSearchMatch == isActiveMatchBlock
        if (!isNewBlock && boundZoom == zoom && sameSearch && boundColumnWidth == columnWidth) {
            return
        }
        val contentChanged = isNewBlock || boundZoom != zoom || !sameSearch
        val columnChanged = boundColumnWidth != columnWidth
        boundBlock = block
        boundZoom = zoom
        boundSearch = searchHighlight
        boundIsActiveSearchMatch = isActiveMatchBlock
        boundColumnWidth = columnWidth

        if (contentChanged) {
            mathCanvas.bind(block, zoom, searchHighlight, isActiveMatchBlock)
            if (isNewBlock) {
                horizontalScroll.scrollTo(0, 0)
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

        horizontalScroll.measure(
            MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        setMeasuredDimension(totalWidth, topPadPx + horizontalScroll.measuredHeight + bottomPadPx)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        horizontalScroll.layout(
            measuredSidePadPx,
            topPadPx,
            measuredSidePadPx + horizontalScroll.measuredWidth,
            topPadPx + horizontalScroll.measuredHeight
        )
    }

    private class VectorMathCanvasView(
        context: Context,
        private val palette: ReaderThemePalette,
        private val onCopyLatex: (String) -> Boolean
    ) : View(context) {
        private val measurer = AndroidMathTextMeasurer()
        private val painter = MathCanvasPainter()
        private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val padH: Float = palette.dpF(12f)
        private val padV: Float = palette.dpF(10f)

        private var layoutBox: MathBox = MathBox.Empty()
        private var currentLatex: String = ""
        private var highlightColor: Int? = null

        init {
            isLongClickable = true
            setOnLongClickListener { view ->
                if (currentLatex.isNotEmpty() && onCopyLatex(currentLatex)) {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    true
                } else {
                    false
                }
            }
            ViewCompat.replaceAccessibilityAction(
                this,
                AccessibilityActionCompat.ACTION_LONG_CLICK,
                context.getString(R.string.reader_copy_latex_action),
                null
            )
        }

        fun bind(
            block: RenderBlock.MathBlock,
            zoom: ZoomState,
            searchHighlight: ReaderSearchHighlight,
            isActiveMatchBlock: Boolean
        ) {
            currentLatex = block.latex
            val baseSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                ReaderTypography.mathDisplayTextSp(zoom),
                resources.displayMetrics
            )
            layoutBox = MathLayoutEngine.layout(
                node = block.ast,
                baseFontSize = baseSizePx,
                isDisplay = true,
                measurer = measurer
            )
            val matchedSearch = searchHighlight.isActive &&
                ReaderSearchNavigator.findHighlightRangesInText(
                    text = block.latex,
                    query = searchHighlight.query,
                    caseSensitive = searchHighlight.caseSensitive,
                    maxMatchesPerBlock = 1
                ).isNotEmpty()
            highlightColor = when {
                matchedSearch && isActiveMatchBlock -> palette.docSearchHighlightActive
                matchedSearch -> palette.docSearchHighlight
                else -> null
            }
            contentDescription = context.getString(
                R.string.reader_math_formula_cd,
                block.latex.take(MAX_A11Y_MATH_CHARS)
            )
            requestLayout()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val naturalW = ceil(layoutBox.width + padH * 2f).toInt().coerceAtLeast(1)
            val naturalH = ceil(layoutBox.height + padV * 2f).toInt().coerceAtLeast(1)
            val resolvedW = when (MeasureSpec.getMode(widthMeasureSpec)) {
                MeasureSpec.EXACTLY -> MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(naturalW)
                MeasureSpec.AT_MOST -> maxOf(naturalW, MeasureSpec.getSize(widthMeasureSpec))
                else -> naturalW
            }
            setMeasuredDimension(resolvedW, naturalH)
        }

        override fun onDraw(canvas: Canvas) {
            val box = layoutBox
            val baselineY = padV + box.ascent
            val hl = highlightColor

            if (box is MathBox.TaggedBox) {
                val sideClearance = box.tag.width + box.gap + padH
                if (width >= box.body.width + sideClearance * 2f) {
                    val bodyOriginX = (width - box.body.width) / 2f
                    val tagOriginX = width - padH - box.tag.width
                    if (hl != null) {
                        highlightPaint.color = hl
                        canvas.drawRoundRect(
                            (bodyOriginX - padH).coerceAtLeast(0f),
                            padV * 0.4f,
                            (tagOriginX + box.tag.width + padH).coerceAtMost(width.toFloat()),
                            height - padV * 0.4f,
                            palette.dpF(6f),
                            palette.dpF(6f),
                            highlightPaint
                        )
                    }
                    painter.draw(canvas, box.body, bodyOriginX, baselineY, palette.docText)
                    painter.draw(canvas, box.tag, tagOriginX, baselineY, palette.docText)
                    return
                }
            }

            val contentW = box.width + padH * 2f
            val leftOffset = ((width - contentW) / 2f).coerceAtLeast(0f)
            val originX = leftOffset + padH

            if (hl != null) {
                highlightPaint.color = hl
                canvas.drawRoundRect(
                    leftOffset,
                    padV * 0.4f,
                    leftOffset + contentW,
                    height - padV * 0.4f,
                    palette.dpF(6f),
                    palette.dpF(6f),
                    highlightPaint
                )
            }

            painter.draw(
                canvas = canvas,
                box = box,
                originX = originX,
                baselineY = baselineY,
                inkColor = palette.docText
            )
        }
    }

    private companion object {
        const val MAX_A11Y_MATH_CHARS: Int = 240
    }
}
