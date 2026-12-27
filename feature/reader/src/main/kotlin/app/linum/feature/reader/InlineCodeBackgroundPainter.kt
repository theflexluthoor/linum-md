package app.linum.feature.reader

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.StaticLayout
import androidx.annotation.ColorInt
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle

/**
 * Draws tight, rounded inline-code pill backgrounds strictly around font glyph metrics
 * (`ascent..descent`) rather than `StaticLayout`'s expanded `lineBottom` (which includes
 * `1.55x` inter-line leading and makes `BackgroundColorSpan` hang far below the baseline).
 *
 * Shared identically by [StaticTextBlockView], [TableBlockView], and [MarkdownPdfExporter] so
 * inline code keeps native multi-line wrapping while looking crisp on screen and in A4 PDFs.
 */
internal object InlineCodeBackgroundPainter {

    fun draw(
        canvas: Canvas,
        layout: StaticLayout,
        spans: List<InlineSpan>,
        @ColorInt bgColor: Int,
        paint: Paint,
        rect: RectF,
        visibleClipTop: Float = Float.NEGATIVE_INFINITY,
        visibleClipBottom: Float = Float.POSITIVE_INFINITY
    ) {
        if (spans.isEmpty() || layout.lineCount <= 0) return
        val textLen = layout.text.length
        if (textLen <= 0) return

        val textSize = layout.paint.textSize
        val fm = layout.paint.fontMetrics
        val padH = textSize * 0.08f
        val padV = textSize * 0.05f
        val radius = textSize * 0.18f
        val relAscent = fm.ascent * 0.94f - padV
        val relDescent = fm.descent * 0.95f + padV
        val maxWidth = layout.width.toFloat()

        val prevColor = paint.color
        val prevStyle = paint.style
        paint.color = bgColor
        paint.style = Paint.Style.FILL

        try {
            for (span in spans) {
                if (span.style != InlineStyle.CODE) continue
                val start = span.startUtf16.coerceIn(0, textLen)
                val end = span.endUtf16.coerceIn(start, textLen)
                if (start >= end) continue

                val startLine = layout.getLineForOffset(start)
                val endLine = layout.getLineForOffset((end - 1).coerceAtLeast(start))

                for (line in startLine..endLine) {
                    val baseline = layout.getLineBaseline(line).toFloat()
                    val top = baseline + relAscent
                    val bottom = baseline + relDescent
                    if (bottom <= visibleClipTop || top >= visibleClipBottom) continue

                    val lineStart = layout.getLineStart(line)
                    val lineEnd = layout.getLineEnd(line)
                    val segStart = if (line == startLine) start else lineStart
                    val segEnd = if (line == endLine) end else layout.getLineVisibleEnd(line)
                    if (segStart >= segEnd) continue

                    val xStart = if (segStart <= lineStart && line > startLine) {
                        layout.getLineLeft(line)
                    } else {
                        layout.getPrimaryHorizontal(segStart)
                    }
                    val xEnd = if (segEnd >= lineEnd) {
                        layout.getLineRight(line)
                    } else {
                        layout.getPrimaryHorizontal(segEnd)
                    }

                    val left = (minOf(xStart, xEnd) - padH).coerceAtLeast(0f)
                    val right = (maxOf(xStart, xEnd) + padH).coerceAtMost(maxWidth)
                    if (right <= left) continue

                    rect.set(left, top, right, bottom)
                    canvas.drawRoundRect(rect, radius, radius, paint)
                }
            }
        } finally {
            paint.color = prevColor
            paint.style = prevStyle
        }
    }
}
