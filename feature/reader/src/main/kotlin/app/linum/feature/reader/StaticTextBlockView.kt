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
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.withTranslation
import androidx.core.view.ViewCompat
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.RenderBlock
import app.linum.core.model.ZoomState
import kotlin.math.abs
import kotlin.math.ceil

/**
 * High-speed, zero-child-view `StaticLayout` Canvas renderer for text-bearing Markdown blocks:
 * [RenderBlock.Heading], [RenderBlock.Paragraph], [RenderBlock.BlockQuote], and [RenderBlock.ListItem].
 *
 * Caches its [StaticLayout] across repeated measure passes, draws quote bars / list bullets /
 * interactive task checkboxes / heading hairlines directly on [Canvas], hit-tests checkboxes
 * and inline link taps with glyph accuracy, highlights search matches, and exposes TalkBack
 * headings, task actions, and link actions.
 */
@SuppressLint("ViewConstructor")
internal class StaticTextBlockView(
    context: Context,
    private val palette: ReaderThemePalette,
    private val onLinkTapped: (String) -> Unit,
    private val onTaskToggled: (blockIndex: Int, item: RenderBlock.ListItem, newChecked: Boolean) -> Unit
) : View(context) {

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        density = context.resources.displayMetrics.density
    }
    private val decorationPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        density = context.resources.displayMetrics.density
    }
    private val checkboxRect = RectF()
    private val checkboxHitRect = RectF()
    private val inlineCodeBgRect = RectF()
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val customActionIds = ArrayList<Int>()

    private var boundBlockIndex: Int = -1
    private var boundBlock: RenderBlock? = null
    private var boundZoom: ZoomState = ZoomState()
    private var boundSearch: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY
    private var boundIsActiveSearchMatch: Boolean = false
    private var boundReadOnly: Boolean = false
    private var boundTypeface: ReaderTypeface = ReaderTypeface.SANS
    private var boundColumnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD

    private var renderedText: CharSequence = ""
    private var activeSpans: List<InlineSpan> = emptyList()
    private var hasLinks: Boolean = false
    private var hasTaskCheckbox: Boolean = false
    private var lineSpacingMult: Float = LinumTokens.READER_LINE_HEIGHT_MULTIPLIER

    private var cachedLayout: StaticLayout? = null
    private var cachedLayoutWidth: Int = -1

    private var columnWidthPx: Int = 1
    private var contentLeftPx: Float = 0f
    private var appliedExtraIndentPx: Int = 0
    private var textOriginXPx: Float = 0f
    private var textOriginYPx: Float = 0f
    private var topPadPx: Int = 0
    private var bottomPadPx: Int = 0
    private var drawHeadingRule: Boolean = false

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var trackingLinkTap: Boolean = false
    private var trackingCheckboxTap: Boolean = false

    init {
        isFocusable = false
        isClickable = false
    }

    fun bind(
        blockIndex: Int,
        block: RenderBlock,
        zoom: ZoomState,
        searchHighlight: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY,
        isActiveMatchBlock: Boolean = false,
        isReadOnly: Boolean = false,
        readerTypeface: ReaderTypeface = ReaderTypeface.SANS,
        columnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD
    ) {
        trackingLinkTap = false
        trackingCheckboxTap = false
        if (boundBlockIndex == blockIndex &&
            boundBlock == block &&
            boundZoom == zoom &&
            boundSearch == searchHighlight &&
            boundIsActiveSearchMatch == isActiveMatchBlock &&
            boundReadOnly == isReadOnly &&
            boundTypeface == readerTypeface &&
            boundColumnWidth == columnWidth &&
            cachedLayout != null
        ) {
            return
        }
        boundBlockIndex = blockIndex
        boundBlock = block
        boundZoom = zoom
        boundSearch = searchHighlight
        boundIsActiveSearchMatch = isActiveMatchBlock
        boundReadOnly = isReadOnly
        boundTypeface = readerTypeface
        boundColumnWidth = columnWidth
        cachedLayout = null
        cachedLayoutWidth = -1
        checkboxHitRect.setEmpty()

        val (topDp, bottomDp) = ReaderTypography.verticalSpacingDp(block)
        topPadPx = palette.dp(topDp)
        bottomPadPx = palette.dp(bottomDp)
        drawHeadingRule = false
        hasTaskCheckbox = false

        val regularTf = resolveTypeface(readerTypeface, Typeface.NORMAL)
        val boldTf = resolveTypeface(readerTypeface, Typeface.BOLD)
        val italicTf = resolveTypeface(readerTypeface, Typeface.ITALIC)

        var plainText = ""
        when (block) {
            is RenderBlock.Heading -> {
                plainText = block.text
                textPaint.typeface = boldTf
                textPaint.color = if (block.level == 6) palette.docTextSecondary else palette.docText
                textPaint.textSize = spToPx(ReaderTypography.headingTextSp(block.level, zoom))
                lineSpacingMult = ReaderTypography.headingLineMultiplier(block.level)
                renderedText = ReaderSpanBuilder.build(
                    block.text,
                    block.spans,
                    palette,
                    searchHighlight,
                    isActiveMatchBlock
                )
                activeSpans = block.spans
                drawHeadingRule = block.level <= 2
                if (drawHeadingRule) {
                    bottomPadPx += palette.dp(8f)
                }
                contentDescription = block.text
                ViewCompat.setAccessibilityHeading(this, true)
            }

            is RenderBlock.Paragraph -> {
                plainText = block.text
                textPaint.typeface = regularTf
                textPaint.color = palette.docText
                textPaint.textSize = spToPx(ReaderTypography.bodyTextSp(zoom))
                lineSpacingMult = LinumTokens.READER_LINE_HEIGHT_MULTIPLIER
                renderedText = ReaderSpanBuilder.build(
                    block.text,
                    block.spans,
                    palette,
                    searchHighlight,
                    isActiveMatchBlock
                )
                activeSpans = block.spans
                contentDescription = block.text
                ViewCompat.setAccessibilityHeading(this, false)
            }

            is RenderBlock.BlockQuote -> {
                plainText = block.text
                textPaint.typeface = italicTf
                textPaint.color = palette.docTextSecondary
                textPaint.textSize = spToPx(ReaderTypography.bodyTextSp(zoom))
                lineSpacingMult = LinumTokens.READER_LINE_HEIGHT_MULTIPLIER
                renderedText = ReaderSpanBuilder.build(
                    block.text,
                    block.spans,
                    palette,
                    searchHighlight,
                    isActiveMatchBlock
                )
                activeSpans = block.spans
                contentDescription = block.text
                ViewCompat.setAccessibilityHeading(this, false)
            }

            is RenderBlock.ListItem -> {
                plainText = block.text
                textPaint.typeface = regularTf
                textPaint.color = palette.docText
                textPaint.textSize = spToPx(ReaderTypography.bodyTextSp(zoom))
                lineSpacingMult = LinumTokens.READER_LINE_HEIGHT_MULTIPLIER
                renderedText = ReaderSpanBuilder.build(
                    block.text,
                    block.spans,
                    palette,
                    searchHighlight,
                    isActiveMatchBlock
                )
                activeSpans = block.spans
                hasTaskCheckbox = block.checked != null
                contentDescription = when {
                    block.checked == true -> context.getString(R.string.reader_task_checked, block.text)
                    block.checked == false -> context.getString(R.string.reader_task_unchecked, block.text)
                    block.ordered -> "${block.ordinal}. ${block.text}"
                    else -> block.text
                }
                ViewCompat.setAccessibilityHeading(this, false)
            }

            else -> {
                renderedText = ""
                activeSpans = emptyList()
                contentDescription = null
                ViewCompat.setAccessibilityHeading(this, false)
            }
        }

        hasLinks = activeSpans.any { it.style == InlineStyle.LINK && it.linkTarget != null }
        updateAccessibilityActions(blockIndex, block, plainText, activeSpans, isReadOnly)

        markerPaint.textSize = textPaint.textSize
        markerPaint.typeface = regularTf
        markerPaint.color = palette.docTextSecondary

        requestLayout()
        invalidate()
    }

    private fun resolveTypeface(family: ReaderTypeface, style: Int): Typeface = when (family) {
        ReaderTypeface.SANS -> when (style) {
            Typeface.BOLD -> SANS_BOLD
            Typeface.ITALIC -> SANS_ITALIC
            else -> Typeface.SANS_SERIF
        }

        ReaderTypeface.SERIF -> when (style) {
            Typeface.BOLD -> SERIF_BOLD
            Typeface.ITALIC -> SERIF_ITALIC
            else -> Typeface.SERIF
        }

        ReaderTypeface.MONOSPACE -> when (style) {
            Typeface.BOLD -> MONO_BOLD
            Typeface.ITALIC -> MONO_ITALIC
            else -> Typeface.MONOSPACE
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
        val usableWidth = (totalWidth - marginPx * 2).coerceAtLeast(1)
        val columnWidth = usableWidth.coerceAtMost(maxMeasurePx)
        columnWidthPx = columnWidth
        contentLeftPx = ((totalWidth - columnWidth) / 2f).coerceAtLeast(marginPx.toFloat())

        val maxIndentPx = (columnWidth - palette.dp(MIN_TEXT_COLUMN_DP)).coerceAtLeast(0)
        val extraIndentPx = computeExtraLeftIndentPx().coerceAtMost(maxIndentPx)
        appliedExtraIndentPx = extraIndentPx
        textOriginXPx = contentLeftPx + extraIndentPx
        textOriginYPx = topPadPx.toFloat()

        val textWidth = (columnWidth - extraIndentPx).coerceAtLeast(1)
        val layout = ensureStaticLayout(textWidth)
        val measuredHeight = (topPadPx + layout.height + bottomPadPx).coerceAtLeast(1)
        updateCheckboxHitRect(layout, measuredHeight)
        setMeasuredDimension(totalWidth, measuredHeight)
    }

    override fun onDraw(canvas: Canvas) {
        val layout = cachedLayout ?: return
        val block = boundBlock ?: return

        when (block) {
            is RenderBlock.BlockQuote -> drawBlockQuoteBars(canvas, block.depth, layout.height)
            is RenderBlock.ListItem -> drawListMarker(canvas, block, layout)
            else -> Unit
        }

        canvas.withTranslation(textOriginXPx, textOriginYPx) {
            InlineCodeBackgroundPainter.draw(
                canvas = this,
                layout = layout,
                spans = activeSpans,
                bgColor = palette.docCodeBackground,
                paint = decorationPaint,
                rect = inlineCodeBgRect
            )
            layout.draw(this)
        }

        if (drawHeadingRule) {
            decorationPaint.style = Paint.Style.FILL
            decorationPaint.color = palette.docDivider
            val ruleY = (height - palette.dpF(4f)).coerceAtLeast(0f)
            val columnRight = contentLeftPx + columnWidthPx
            canvas.drawRect(contentLeftPx, ruleY, columnRight, ruleY + palette.dpF(1f), decorationPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!hasLinks && !hasTaskCheckbox) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                trackingCheckboxTap = false
                trackingLinkTap = false
                if (hasTaskCheckbox && checkboxHitRect.contains(event.x, event.y)) {
                    downX = event.x
                    downY = event.y
                    trackingCheckboxTap = true
                    return true
                }
                if (hasLinks && findLinkAt(event.x, event.y) != null) {
                    downX = event.x
                    downY = event.y
                    trackingLinkTap = true
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if ((trackingCheckboxTap || trackingLinkTap) &&
                    (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)
                ) {
                    trackingCheckboxTap = false
                    trackingLinkTap = false
                }
                return trackingCheckboxTap || trackingLinkTap
            }

            MotionEvent.ACTION_UP -> {
                if (trackingCheckboxTap) {
                    trackingCheckboxTap = false
                    val item = boundBlock as? RenderBlock.ListItem
                    val currentChecked = item?.checked
                    if (item != null && currentChecked != null && checkboxHitRect.contains(event.x, event.y)) {
                        performClick()
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onTaskToggled(boundBlockIndex, item, !currentChecked)
                        return true
                    }
                    return false
                }
                if (trackingLinkTap) {
                    trackingLinkTap = false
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
                trackingCheckboxTap = false
                trackingLinkTap = false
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
        val layout = cachedLayout ?: return null
        return ReaderLinkHitTest.findLinkInLayout(
            layout = layout,
            relX = x - textOriginXPx,
            relY = y - textOriginYPx,
            spans = activeSpans
        )
    }

    private fun updateAccessibilityActions(
        blockIndex: Int,
        block: RenderBlock,
        text: String,
        spans: List<InlineSpan>,
        isReadOnly: Boolean
    ) {
        for (actionId in customActionIds) {
            ViewCompat.removeAccessibilityAction(this, actionId)
        }
        customActionIds.clear()

        if (block is RenderBlock.ListItem && block.checked != null && !isReadOnly) {
            val currentChecked = block.checked ?: return
            val labelRes = if (currentChecked) {
                R.string.reader_uncheck_task_action
            } else {
                R.string.reader_check_task_action
            }
            val id = ViewCompat.addAccessibilityAction(this, context.getString(labelRes)) { _, _ ->
                onTaskToggled(blockIndex, block, !currentChecked)
                true
            }
            customActionIds.add(id)
        }

        if (!hasLinks) return
        var added = 0
        for (span in spans) {
            val target = span.linkTarget ?: continue
            if (span.style != InlineStyle.LINK) continue
            val start = span.startUtf16.coerceIn(0, text.length)
            val end = span.endUtf16.coerceIn(start, text.length)
            val label = text.substring(start, end).ifBlank { target }
            val actionLabel = context.getString(R.string.reader_open_link_action, label)
            val id = ViewCompat.addAccessibilityAction(this, actionLabel) { _, _ ->
                onLinkTapped(target)
                true
            }
            customActionIds.add(id)
            added += 1
            if (added >= MAX_ACCESSIBILITY_LINK_ACTIONS) break
        }
    }

    private fun updateCheckboxHitRect(layout: StaticLayout, measuredHeightPx: Int) {
        val item = boundBlock as? RenderBlock.ListItem
        if (item == null || item.checked == null || layout.lineCount == 0 || appliedExtraIndentPx <= 0) {
            checkboxHitRect.setEmpty()
            return
        }
        val depthPx = palette.dpF(item.depth.coerceAtMost(ReaderTypography.MAX_VISUAL_LIST_DEPTH) * 20f)
        val boxSize = checkboxBoxSizePx()
        val maxLeft = (textOriginXPx - boxSize - palette.dpF(4f)).coerceAtLeast(contentLeftPx)
        val markerLeft = (contentLeftPx + depthPx).coerceAtMost(maxLeft)
        val firstBaseline = textOriginYPx + layout.getLineBaseline(0)
        val fm = textPaint.fontMetrics
        val centerY = firstBaseline + (fm.ascent + fm.descent) / 2f
        val halfTarget = palette.dpF(24f)

        val left = (markerLeft + boxSize / 2f - halfTarget).coerceAtLeast(0f)
        val right = (markerLeft + boxSize / 2f + halfTarget).coerceAtMost(textOriginXPx + palette.dpF(4f))
        val top = (centerY - halfTarget).coerceAtLeast(0f)
        val bottom = (centerY + halfTarget).coerceAtMost(measuredHeightPx.toFloat())
        checkboxHitRect.set(left, top, right, bottom)
    }

    @SuppressLint("WrongConstant") // LineBreaker constants require API 29+; Layout constants match on minSdk 26.
    private fun ensureStaticLayout(widthPx: Int): StaticLayout {
        val existing = cachedLayout
        if (existing != null && cachedLayoutWidth == widthPx) {
            return existing
        }
        val built = StaticLayout.Builder.obtain(renderedText, 0, renderedText.length, textPaint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, lineSpacingMult)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()
        cachedLayout = built
        cachedLayoutWidth = widthPx
        return built
    }

    private fun checkboxBoxSizePx(): Float = (textPaint.textSize * 0.85f).coerceIn(palette.dpF(13f), palette.dpF(22f))

    private fun computeExtraLeftIndentPx(): Int = when (val block = boundBlock) {
        is RenderBlock.BlockQuote -> {
            val depth = block.depth.coerceIn(1, ReaderTypography.MAX_VISUAL_QUOTE_DEPTH)
            palette.dp(depth * 14f)
        }

        is RenderBlock.ListItem -> {
            val depthPx = palette.dp(block.depth.coerceAtMost(ReaderTypography.MAX_VISUAL_LIST_DEPTH) * 20f)
            val gutterPx = when {
                block.checked != null -> maxOf(palette.dp(24f), ceil(checkboxBoxSizePx() + palette.dpF(8f)).toInt())

                block.ordered -> {
                    val labelWidth = ceil(markerPaint.measureText("${block.ordinal}. ")).toInt()
                    maxOf(palette.dp(26f), labelWidth + palette.dp(4f))
                }

                else -> palette.dp(24f)
            }
            depthPx + gutterPx
        }

        else -> 0
    }

    private fun drawBlockQuoteBars(canvas: Canvas, depth: Int, textHeightPx: Int) {
        if (appliedExtraIndentPx <= 0) return
        val clamped = depth.coerceIn(1, ReaderTypography.MAX_VISUAL_QUOTE_DEPTH)
        val barWidth = palette.dpF(2.5f)
        val step = palette.dpF(14f)
        val radius = barWidth / 2f
        val barTop = textOriginYPx + palette.dpF(2f)
        val barBottom = maxOf(barTop + barWidth, textOriginYPx + textHeightPx - palette.dpF(2f))
        val maxBarLeft = (textOriginXPx - barWidth - palette.dpF(4f)).coerceAtLeast(contentLeftPx)

        decorationPaint.style = Paint.Style.FILL
        decorationPaint.color = palette.docDivider

        for (level in 0 until clamped) {
            val left = contentLeftPx + level * step
            if (left > maxBarLeft) break
            canvas.drawRoundRect(
                left,
                barTop,
                left + barWidth,
                barBottom,
                radius,
                radius,
                decorationPaint
            )
        }
    }

    private fun drawListMarker(canvas: Canvas, item: RenderBlock.ListItem, layout: StaticLayout) {
        if (layout.lineCount == 0 || appliedExtraIndentPx <= 0) return
        val depthPx = palette.dpF(item.depth.coerceAtMost(ReaderTypography.MAX_VISUAL_LIST_DEPTH) * 20f)
        val firstBaseline = textOriginYPx + layout.getLineBaseline(0)
        val fm = textPaint.fontMetrics
        // Font-metrics midpoint stays identical for single-line and multi-line list items regardless of 1.55x leading.
        val centerY = firstBaseline + (fm.ascent + fm.descent) / 2f
        val checked = item.checked

        when {
            checked != null -> {
                val boxSize = checkboxBoxSizePx()
                val maxLeft = (textOriginXPx - boxSize - palette.dpF(4f)).coerceAtLeast(contentLeftPx)
                val markerLeft = (contentLeftPx + depthPx).coerceAtMost(maxLeft)
                val top = centerY - boxSize / 2f
                val corner = palette.dpF(3.5f)
                checkboxRect.set(markerLeft, top, markerLeft + boxSize, top + boxSize)

                if (checked) {
                    decorationPaint.style = Paint.Style.FILL
                    decorationPaint.color = palette.accentPrimary
                    canvas.drawRoundRect(checkboxRect, corner, corner, decorationPaint)

                    // Crisp vector checkmark inside filled box.
                    decorationPaint.style = Paint.Style.STROKE
                    decorationPaint.strokeWidth = palette.dpF(1.8f)
                    decorationPaint.strokeCap = Paint.Cap.ROUND
                    decorationPaint.strokeJoin = Paint.Join.ROUND
                    decorationPaint.color = palette.docBackground
                    val x1 = checkboxRect.left + boxSize * 0.24f
                    val y1 = checkboxRect.top + boxSize * 0.52f
                    val x2 = checkboxRect.left + boxSize * 0.43f
                    val y2 = checkboxRect.top + boxSize * 0.72f
                    val x3 = checkboxRect.left + boxSize * 0.76f
                    val y3 = checkboxRect.top + boxSize * 0.30f
                    canvas.drawLine(x1, y1, x2, y2, decorationPaint)
                    canvas.drawLine(x2, y2, x3, y3, decorationPaint)
                } else {
                    decorationPaint.style = Paint.Style.STROKE
                    decorationPaint.strokeWidth = palette.dpF(1.5f)
                    decorationPaint.color = palette.docTextSecondary
                    canvas.drawRoundRect(checkboxRect, corner, corner, decorationPaint)
                }
            }

            item.ordered -> {
                val label = "${item.ordinal}."
                val labelWidth = markerPaint.measureText(label)
                val maxLeft = (textOriginXPx - labelWidth - palette.dpF(4f)).coerceAtLeast(contentLeftPx)
                val markerLeft = (contentLeftPx + depthPx).coerceAtMost(maxLeft)
                canvas.drawText(label, markerLeft, firstBaseline, markerPaint)
            }

            else -> {
                val radius = (textPaint.textSize * 0.14f).coerceIn(palette.dpF(2f), palette.dpF(4f))
                val maxLeft = (textOriginXPx - radius * 2f - palette.dpF(6f)).coerceAtLeast(contentLeftPx)
                val markerLeft = (contentLeftPx + depthPx).coerceAtMost(maxLeft)
                decorationPaint.style = Paint.Style.FILL
                decorationPaint.color = palette.docTextSecondary
                canvas.drawCircle(markerLeft + palette.dpF(6f), centerY, radius, decorationPaint)
            }
        }
    }

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

    private companion object {
        const val MIN_TEXT_COLUMN_DP: Float = 120f
        const val MAX_ACCESSIBILITY_LINK_ACTIONS: Int = 16
        val SANS_BOLD: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        val SANS_ITALIC: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
        val SERIF_BOLD: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        val SERIF_ITALIC: Typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        val MONO_BOLD: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        val MONO_ITALIC: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    }
}
