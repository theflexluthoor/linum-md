package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.withTranslation
import androidx.core.view.isVisible
import app.linum.core.model.RenderBlock
import app.linum.core.model.ZoomState
import kotlin.math.ceil

/**
 * Native monospace code-block renderer with horizontal scrolling (zero line wrapping corruption)
 * and a clean language tag header, capped to Linum's `680 dp` centered editorial measure.
 */
@SuppressLint("ViewConstructor")
internal class CodeBlockView(context: Context, private val palette: ReaderThemePalette) : FrameLayout(context) {

    private val cardContainer: LinearLayout
    private val languageText: TextView
    private val dividerView: View
    private val horizontalScroll: HorizontalScrollView
    private val codeCanvas: MonospaceCodeCanvasView

    private val topPadPx: Int
    private val bottomPadPx: Int
    private var measuredSidePadPx: Int = 0

    private var boundBlock: RenderBlock.CodeBlock? = null
    private var boundZoom: ZoomState = ZoomState()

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
            setPadding(palette.dp(14f), palette.dp(8f), palette.dp(14f), palette.dp(6f))
            isVisible = false
        }

        dividerView = View(context).apply {
            setBackgroundColor(palette.docDivider)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                palette.dp(1f)
            )
            isVisible = false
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
            languageText,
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

    fun bind(block: RenderBlock.CodeBlock, zoom: ZoomState) {
        val isNewBlock = boundBlock != block
        if (!isNewBlock && boundZoom == zoom) return
        boundBlock = block
        boundZoom = zoom

        val hasLang = block.language.isNotBlank()
        languageText.isVisible = hasLang
        dividerView.isVisible = hasLang
        if (hasLang) {
            languageText.text = block.language
            languageText.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_LANG_TEXT_SP * zoom.clampedScale)
        }

        codeCanvas.bind(block.code, zoom)
        if (isNewBlock) {
            horizontalScroll.scrollTo(0, 0)
        }
        contentDescription = block.code
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val marginPx = palette.dp(ReaderTypography.HORIZONTAL_MARGIN_DP)
        val maxMeasurePx = palette.dp(ReaderTypography.MAX_MEASURE_DP)
        val rawWidth = MeasureSpec.getSize(widthMeasureSpec)
        val totalWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED && rawWidth == 0) {
            maxMeasurePx + marginPx * 2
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

    private class MonospaceCodeCanvasView(context: Context, private val palette: ReaderThemePalette) : View(context) {
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            color = palette.docText
            density = context.resources.displayMetrics.density
        }
        private var code: String = ""
        private var cachedMaxLineWidthPx: Int = 1
        private var layout: StaticLayout? = null
        private var layoutWidth: Int = -1
        private val padH = palette.dp(14f)
        private val padV = palette.dp(12f)
        private val maxCodeLineWidthPx = palette.dp(MAX_CODE_LINE_WIDTH_DP)

        fun bind(codeText: String, zoom: ZoomState) {
            code = codeText
            paint.textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                ReaderTypography.codeTextSp(zoom),
                resources.displayMetrics
            )
            cachedMaxLineWidthPx = computeMaxLineWidthPx()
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

        private fun computeMaxLineWidthPx(): Int {
            if (code.isEmpty()) return 1
            var maxW = 0f
            var start = 0
            while (start <= code.length) {
                val nl = code.indexOf('\n', start)
                val end = if (nl >= 0) nl else code.length
                if (end > start) {
                    val w = Layout.getDesiredWidth(code, start, end, paint)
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
            val built = StaticLayout.Builder.obtain(code, 0, code.length, paint, widthPx)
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
    }
}
