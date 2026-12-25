package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import app.linum.core.model.ColumnWidthPreference

/**
 * Lightweight horizontal rule view (`---`, `***`, `___`) drawn directly on [Canvas] within
 * Linum's centered editorial column.
 */
@SuppressLint("ViewConstructor")
internal class ThematicBreakView(context: Context, private val palette: ReaderThemePalette) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = palette.docDivider
    }
    private val totalHeightPx: Int = palette.dp(ReaderTypography.THEMATIC_BREAK_SPACING_DP * 2f).coerceAtLeast(1)
    private val lineThicknessPx: Float = palette.dpF(1f)
    private var boundColumnWidth: ColumnWidthPreference = ColumnWidthPreference.STANDARD

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun bind(columnWidth: ColumnWidthPreference) {
        if (boundColumnWidth == columnWidth) return
        boundColumnWidth = columnWidth
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val marginPx = palette.dp(ReaderTypography.HORIZONTAL_MARGIN_DP)
        val rawWidth = MeasureSpec.getSize(widthMeasureSpec)
        val totalWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED && rawWidth == 0) {
            palette.dp(ReaderTypography.MAX_MEASURE_DP) + marginPx * 2
        } else {
            rawWidth.coerceAtLeast(1)
        }
        setMeasuredDimension(totalWidth, totalHeightPx)
    }

    override fun onDraw(canvas: Canvas) {
        val marginPx = palette.dp(ReaderTypography.HORIZONTAL_MARGIN_DP)
        val maxMeasurePx = palette.dp(boundColumnWidth.maxMeasureDp)
        val innerWidth = (width - marginPx * 2).coerceAtLeast(1)
        val columnWidth = innerWidth.coerceAtMost(maxMeasurePx)
        val left = ((width - columnWidth) / 2f).coerceAtLeast(marginPx.toFloat())
        val y = (height - lineThicknessPx) / 2f
        canvas.drawRect(left, y, left + columnWidth, y + lineThicknessPx, linePaint)
    }
}
