package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.withTranslation
import androidx.core.view.isVisible
import app.linum.core.designsystem.R as DesignR
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.RenderBlock
import app.linum.core.model.ZoomState
import kotlin.math.ceil

/**
 * Native monospace code-block renderer with horizontal scrolling (zero line wrapping corruption),
 * a clean header with language tag + one-tap `48 dp` copy button, and optional search match
 * highlighting, aligned to Linum's configurable centered editorial column width.
 */
@SuppressLint("ViewConstructor")
internal class CodeBlockView(
    context: Context,
    private val palette: ReaderThemePalette,
    private val onCopyCode: (String) -> Boolean
) : FrameLayout(context) {

    private val cardContainer: LinearLayout
    private val headerRow: LinearLayout
    private val languageText: TextView
    private val copyButton: ImageButton
    private val dividerView: View
    private val horizontalScroll: HorizontalScrollView
    private val codeCanvas: MonospaceCodeCanvasView

    private val topPadPx: Int
    private val bottomPadPx: Int
    private var measuredSidePadPx: Int = 0
    private var resetCopyIconRunnable: Runnable? = null

    private var boundBlock: RenderBlock.CodeBlock? = null
    private var boundZoom: ZoomState = ZoomState()
    private var boundSearch: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY
    private var boundIsActiveSearchMatch: Boolean = false
    private var boundColumnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD

    init {
        topPadPx = palette.dp(ReaderTypography.CODE_TOP_SPACING_DP)
        bottomPadPx = palette.dp(ReaderTypography.CODE_BOTTOM_SPACING_DP)

        cardContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(palette.docCodeBackground)
                cornerRadius = palette.dpF(10f)
                setStroke(palette.dp(1f), palette.docDivider)
            }
        }

        languageText = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(palette.docTextSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_LANG_TEXT_SP)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPaddingRelative(palette.dp(14f), palette.dp(8f), palette.dp(8f), palette.dp(8f))
        }

        val selectableBgRes = TypedValue().also { tv ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        }.resourceId

        copyButton = ImageButton(context).apply {
            if (selectableBgRes != 0) setBackgroundResource(selectableBgRes)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(DesignR.drawable.ic_linum_copy)
            setColorFilter(palette.docTextSecondary)
            contentDescription = context.getString(R.string.reader_copy_code_cd)
            setOnClickListener { view ->
                val codeToCopy = boundBlock?.code.orEmpty()
                if (codeToCopy.isNotEmpty() && onCopyCode(codeToCopy)) {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showCopiedCheckmark()
                }
            }
        }

        headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = palette.dp(48f)
            setPaddingRelative(0, 0, palette.dp(4f), 0)
            addView(
                languageText,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(
                copyButton,
                LinearLayout.LayoutParams(palette.dp(48f), palette.dp(48f))
            )
        }

        dividerView = View(context).apply {
            setBackgroundColor(palette.docDivider)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                palette.dp(1f)
            )
        }

        codeCanvas = MonospaceCodeCanvasView(context, palette)
        horizontalScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = false
            addView(
                codeCanvas,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }

        cardContainer.addView(
            headerRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        cardContainer.addView(dividerView)
        cardContainer.addView(
            horizontalScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        addView(
            cardContainer,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun bind(
        block: RenderBlock.CodeBlock,
        zoom: ZoomState,
        searchHighlight: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY,
        isActiveMatchBlock: Boolean = false,
        columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
    ) {
        val isNewBlock = boundBlock != block
        val sameSearch = boundSearch.query == searchHighlight.query &&
            boundSearch.caseSensitive == searchHighlight.caseSensitive &&
            boundIsActiveSearchMatch == isActiveMatchBlock &&
            (!isActiveMatchBlock || boundSearch.activeOccurrenceInBlock == searchHighlight.activeOccurrenceInBlock)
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
            if (isNewBlock) {
                resetCopyIconImmediately()
            }

            val hasLang = block.language.isNotBlank()
            val hasCode = block.code.isNotEmpty()
            val showHeader = hasLang || hasCode
            headerRow.isVisible = showHeader
            dividerView.isVisible = showHeader
            languageText.text = if (hasLang) block.language else ""
            languageText.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_LANG_TEXT_SP * zoom.clampedScale)
            copyButton.isVisible = hasCode

            codeCanvas.bind(block.language, block.code, zoom, searchHighlight, isActiveMatchBlock)
            if (isNewBlock) {
                horizontalScroll.scrollTo(0, 0)
            }
        }
        if (columnChanged) {
            requestLayout()
        }
    }

    override fun onDetachedFromWindow() {
        resetCopyIconImmediately()
        super.onDetachedFromWindow()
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

        cardContainer.measure(
            MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        setMeasuredDimension(totalWidth, topPadPx + cardContainer.measuredHeight + bottomPadPx)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        cardContainer.layout(
            measuredSidePadPx,
            topPadPx,
            measuredSidePadPx + cardContainer.measuredWidth,
            topPadPx + cardContainer.measuredHeight
        )
    }

    private fun showCopiedCheckmark() {
        resetCopyIconRunnable?.let { copyButton.removeCallbacks(it) }
        copyButton.setImageResource(DesignR.drawable.ic_linum_check)
        copyButton.setColorFilter(palette.accentPrimary)
        copyButton.contentDescription = context.getString(R.string.reader_code_copied_cd)
        val revert = Runnable {
            resetCopyIconRunnable = null
            copyButton.setImageResource(DesignR.drawable.ic_linum_copy)
            copyButton.setColorFilter(palette.docTextSecondary)
            copyButton.contentDescription = context.getString(R.string.reader_copy_code_cd)
        }
        resetCopyIconRunnable = revert
        copyButton.postDelayed(revert, COPY_CHECKMARK_DURATION_MS)
    }

    private fun resetCopyIconImmediately() {
        resetCopyIconRunnable?.let { copyButton.removeCallbacks(it) }
        resetCopyIconRunnable = null
        copyButton.setImageResource(DesignR.drawable.ic_linum_copy)
        copyButton.setColorFilter(palette.docTextSecondary)
        copyButton.contentDescription = context.getString(R.string.reader_copy_code_cd)
    }

    private class MonospaceCodeCanvasView(context: Context, private val palette: ReaderThemePalette) : View(context) {
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            color = palette.docText
            density = context.resources.displayMetrics.density
        }
        private var rawCode: String = ""
        private var displayCode: CharSequence = ""
        private var cachedMaxLineWidthPx: Int = 1
        private var layout: StaticLayout? = null
        private var layoutWidth: Int = -1
        private val padH = palette.dp(14f)
        private val padV = palette.dp(12f)
        private val maxCodeLineWidthPx = palette.dp(MAX_CODE_LINE_WIDTH_DP)

        fun bind(
            language: String,
            codeText: String,
            zoom: ZoomState,
            searchHighlight: ReaderSearchHighlight,
            isActiveMatchBlock: Boolean
        ) {
            val textOrSizeChanged = rawCode != codeText ||
                paint.textSize != TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    ReaderTypography.codeTextSp(zoom),
                    resources.displayMetrics
                )
            rawCode = codeText
            paint.textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                ReaderTypography.codeTextSp(zoom),
                resources.displayMetrics
            )
            displayCode = buildHighlightedCode(codeText, searchHighlight, isActiveMatchBlock)
            val preview = codeText.take(MAX_A11Y_CODE_PREVIEW_CHARS)
            contentDescription = if (language.isNotBlank()) "$language: $preview" else preview
            if (textOrSizeChanged) {
                cachedMaxLineWidthPx = computeMaxLineWidthPx()
            }
            layout = null
            layoutWidth = -1
            requestLayout()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val contentWidth = cachedMaxLineWidthPx.coerceAtLeast(1)
            val built = ensureLayout(contentWidth)
            val minLineHeight = ceil(paint.fontSpacing).toInt().coerceAtLeast(1)
            setMeasuredDimension(
                contentWidth + padH * 2,
                built.height.coerceAtLeast(minLineHeight) + padV * 2
            )
        }

        override fun onDraw(canvas: Canvas) {
            val l = layout ?: return
            canvas.withTranslation(padH.toFloat(), padV.toFloat()) {
                l.draw(this)
            }
        }

        private fun buildHighlightedCode(
            code: String,
            searchHighlight: ReaderSearchHighlight,
            isActiveMatchBlock: Boolean
        ): CharSequence {
            if (!searchHighlight.isActive || code.isEmpty()) return code
            val ranges = ReaderSearchNavigator.findHighlightRangesInText(
                text = code,
                query = searchHighlight.query,
                caseSensitive = searchHighlight.caseSensitive
            )
            if (ranges.isEmpty()) return code
            val activeOrd = if (isActiveMatchBlock) searchHighlight.activeOccurrenceInBlock else -1
            val highlightAllActive = isActiveMatchBlock && activeOrd !in ranges.indices
            val ssb = SpannableStringBuilder(code)
            for (idx in ranges.indices) {
                val range = ranges[idx]
                val start = range.first.coerceIn(0, code.length)
                val end = (range.last + 1).coerceIn(start, code.length)
                if (start < end) {
                    val isActiveSpan = highlightAllActive || (isActiveMatchBlock && idx == activeOrd)
                    val bgColor = if (isActiveSpan) palette.docSearchHighlightActive else palette.docSearchHighlight
                    ssb.setSpan(BackgroundColorSpan(bgColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (isActiveSpan) {
                        ssb.setSpan(ForegroundColorSpan(palette.docText), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
            return ssb
        }

        private fun computeMaxLineWidthPx(): Int {
            if (rawCode.isEmpty()) return 1
            var maxW = 0f
            var start = 0
            while (start <= rawCode.length) {
                val nl = rawCode.indexOf('\n', start)
                val end = if (nl >= 0) nl else rawCode.length
                if (end > start) {
                    val w = Layout.getDesiredWidth(rawCode, start, end, paint)
                    if (w > maxW) maxW = w
                    if (maxW >= maxCodeLineWidthPx) {
                        return maxCodeLineWidthPx
                    }
                }
                if (nl < 0) break
                start = nl + 1
            }
            return ceil(maxW).toInt().coerceIn(1, maxCodeLineWidthPx)
        }

        private fun ensureLayout(widthPx: Int): StaticLayout {
            val existing = layout
            if (existing != null && layoutWidth == widthPx) return existing
            val built = StaticLayout.Builder.obtain(displayCode, 0, displayCode.length, paint, widthPx)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, ReaderTypography.CODE_LINE_SPACING_MULT)
                .setIncludePad(false)
                .build()
            layout = built
            layoutWidth = widthPx
            return built
        }
    }

    private companion object {
        const val BASE_LANG_TEXT_SP: Float = 12f
        const val MAX_CODE_LINE_WIDTH_DP: Float = 16_384f
        const val COPY_CHECKMARK_DURATION_MS: Long = 1_500L
        const val MAX_A11Y_CODE_PREVIEW_CHARS: Int = 400
    }
}
