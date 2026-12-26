package app.linum.feature.reader

import android.graphics.Canvas
import android.graphics.Paint
import android.text.style.ReplacementSpan
import androidx.annotation.ColorInt
import app.linum.core.model.MathNode
import kotlin.math.ceil

/**
 * Native Skia vector [ReplacementSpan] rendering inline LaTeX math (`$...$`) seamlessly inside
 * `StaticLayout` paragraphs, headings, blockquotes, list items, table cells, and A4 PDF pages.
 *
 * Automatically inherits the host `Paint`'s text size (so pinch-to-zoom, heading scale, and print
 * `pt` sizing work identically), expands line `FontMetricsInt` for tall fractions/radicals so
 * adjacent lines never clip, and honors optional search-highlight backgrounds.
 */
internal class InlineMathSpan(
    private val ast: MathNode,
    @param:ColorInt private val highlightBgColor: Int? = null,
    @param:ColorInt private val inkColorOverride: Int? = null
) : ReplacementSpan() {

    private var cachedSize: Float = -1f
    private var cachedBox: MathBox? = null

    private fun ensureBox(textSize: Float, measurer: AndroidMathTextMeasurer): MathBox {
        val existing = cachedBox
        if (existing != null && cachedSize == textSize) return existing
        val built = MathLayoutEngine.layout(
            node = ast,
            baseFontSize = textSize,
            isDisplay = false,
            measurer = measurer
        )
        cachedSize = textSize
        cachedBox = built
        return built
    }

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val drawers = sharedDrawers()
        val box = ensureBox(paint.textSize, drawers.measurer)
        val padH = paint.textSize * HORIZONTAL_PAD_RATIO
        if (fm != null) {
            val baseFm = paint.fontMetricsInt
            val padV = ceil(paint.textSize * VERTICAL_PAD_RATIO).toInt()
            val reqAscent = minOf(baseFm.ascent, -ceil(box.ascent).toInt() - padV)
            val reqDescent = maxOf(baseFm.descent, ceil(box.descent).toInt() + padV)
            if (reqAscent < fm.ascent) fm.ascent = reqAscent
            if (reqAscent < fm.top) fm.top = minOf(baseFm.top, reqAscent)
            if (reqDescent > fm.descent) fm.descent = reqDescent
            if (reqDescent > fm.bottom) fm.bottom = maxOf(baseFm.bottom, reqDescent)
        }
        return ceil(box.width + padH * 2f).toInt().coerceAtLeast(1)
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint
    ) {
        val drawers = sharedDrawers()
        val box = ensureBox(paint.textSize, drawers.measurer)
        val padH = paint.textSize * HORIZONTAL_PAD_RATIO
        val totalW = box.width + padH * 2f

        val bg = highlightBgColor
        if (bg != null) {
            drawers.bgPaint.color = bg
            val bgPad = paint.textSize * 0.08f
            canvas.drawRoundRect(
                x,
                y - box.ascent - bgPad,
                x + totalW,
                y + box.descent + bgPad,
                paint.textSize * 0.16f,
                paint.textSize * 0.16f,
                drawers.bgPaint
            )
        }

        val ink = inkColorOverride ?: paint.color
        drawers.painter.draw(canvas = canvas, box = box, originX = x + padH, baselineY = y.toFloat(), inkColor = ink)
    }

    private class SharedMathDrawers {
        val measurer = AndroidMathTextMeasurer()
        val painter = MathCanvasPainter()
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    }

    private companion object {
        const val HORIZONTAL_PAD_RATIO: Float = 0.08f
        const val VERTICAL_PAD_RATIO: Float = 0.06f

        val THREAD_DRAWERS: ThreadLocal<SharedMathDrawers> = ThreadLocal.withInitial { SharedMathDrawers() }

        fun sharedDrawers(): SharedMathDrawers = THREAD_DRAWERS.get() ?: SharedMathDrawers()
    }
}
