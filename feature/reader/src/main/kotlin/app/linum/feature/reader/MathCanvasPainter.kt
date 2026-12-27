package app.linum.feature.reader

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.TextPaint
import androidx.annotation.ColorInt
import app.linum.core.model.AccentKind
import app.linum.core.model.MathTextStyle
import kotlin.math.max
import kotlin.math.min

/**
 * Skia [TextPaint]-backed [MathTextMeasurer] using native Android system Serif/Sans/Monospace
 * typefaces with zero bundled `.ttf` assets.
 */
internal class AndroidMathTextMeasurer : MathTextMeasurer {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fm = Paint.FontMetrics()

    override fun measure(text: String, style: MathTextStyle, fontSize: Float): MathTextMetrics {
        applyMathTextStyle(paint, style, fontSize)
        paint.getFontMetrics(fm)
        val width = paint.measureText(text)
        // Use tighter visual ascent/descent than raw top/bottom so fractions and scripts sit snugly.
        val ascent = (-fm.ascent * 0.92f).coerceAtLeast(fontSize * 0.62f)
        val descent = (fm.descent * 0.85f).coerceAtLeast(fontSize * 0.14f)
        return MathTextMetrics(width = width, ascent = ascent, descent = descent)
    }

    companion object {
        val SERIF_NORMAL: Typeface = Typeface.SERIF
        val SERIF_ITALIC: Typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        val SERIF_BOLD: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        val SERIF_BOLD_ITALIC: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)

        fun applyMathTextStyle(paint: Paint, style: MathTextStyle, fontSize: Float) {
            paint.textSize = fontSize
            paint.typeface = when (style) {
                MathTextStyle.ITALIC -> SERIF_ITALIC

                MathTextStyle.BOLD -> SERIF_BOLD

                MathTextStyle.BOLD_ITALIC -> SERIF_BOLD_ITALIC

                MathTextStyle.MONOSPACE -> Typeface.MONOSPACE

                MathTextStyle.SANS_SERIF -> Typeface.SANS_SERIF

                MathTextStyle.NORMAL,
                MathTextStyle.BINARY_OP,
                MathTextStyle.RELATION,
                MathTextStyle.PUNCTUATION -> SERIF_NORMAL
            }
        }
    }
}

/**
 * Stateless Skia vector painter rendering any measured [MathBox] onto an Android [Canvas]
 * (shared identically by [MathBlockView], [InlineMathSpan], and [MarkdownPdfExporter]).
 *
 * Produces pure vector glyphs and Skia [Path] strokes so both on-screen zoom and exported A4 PDFs
 * stay razor-sharp at arbitrary magnification.
 */
internal class MathCanvasPainter {
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val vectorPath = Path()

    fun draw(canvas: Canvas, box: MathBox, originX: Float, baselineY: Float, @ColorInt inkColor: Int) {
        textPaint.color = inkColor
        fillPaint.color = inkColor
        strokePaint.color = inkColor
        drawRecursive(canvas, box, originX, baselineY)
    }

    private fun drawRecursive(canvas: Canvas, box: MathBox, x: Float, baselineY: Float) {
        when (box) {
            is MathBox.Empty -> Unit

            is MathBox.TextRun -> {
                AndroidMathTextMeasurer.applyMathTextStyle(textPaint, box.style, box.fontSize)
                canvas.drawText(box.text, x, baselineY, textPaint)
            }

            is MathBox.HLine -> {
                val half = box.thickness / 2f
                canvas.drawRect(x, baselineY - half, x + box.ruleWidth, baselineY + half, fillPaint)
            }

            is MathBox.Group -> {
                for (child in box.children) {
                    drawRecursive(canvas, child.box, x + child.x, baselineY + child.baselineYOffset)
                }
            }

            is MathBox.RadicalBox -> drawRadical(canvas, box, x, baselineY)

            is MathBox.DelimiterBox -> drawDelimiter(canvas, box, x, baselineY)

            is MathBox.AccentBox -> drawAccent(canvas, box, x, baselineY)

            is MathBox.PrimeBox -> drawPrimes(canvas, box, x, baselineY)

            is MathBox.TaggedBox -> {
                drawRecursive(canvas, box.body, x, baselineY)
                drawRecursive(canvas, box.tag, x + box.body.width + box.gap, baselineY)
            }
        }
    }

    private fun drawPrimes(canvas: Canvas, box: MathBox.PrimeBox, x: Float, baselineY: Float) {
        val h = box.ascent
        val safeCount = box.count.coerceAtLeast(1)
        val singleW = max(h * 0.50f, box.strokeWidth * 2.2f)
        val gap = box.gap
        val topW = singleW * 0.52f
        val tiltX = singleW - topW
        val tipR = max(topW * 0.18f, box.strokeWidth * 0.30f)
        val topY = baselineY - h
        val bottomY = baselineY

        for (i in 0 until safeCount) {
            val leftEdge = x + i * (singleW + gap)
            val topLeftX = leftEdge + tiltX
            val topRightX = topLeftX + topW
            val topCenterX = (topLeftX + topRightX) * 0.5f
            val tipX = leftEdge + tipR

            vectorPath.reset()
            vectorPath.moveTo(tipX - tipR * 0.65f, bottomY)
            vectorPath.cubicTo(
                leftEdge + tiltX * 0.35f,
                bottomY - h * 0.38f,
                topLeftX - topW * 0.08f,
                topY + h * 0.32f,
                topLeftX,
                topY + topW * 0.42f
            )
            vectorPath.quadTo(topCenterX, topY - topW * 0.18f, topRightX, topY + topW * 0.42f)
            vectorPath.cubicTo(
                topRightX - topW * 0.06f,
                topY + h * 0.38f,
                leftEdge + tiltX * 0.60f + tipR * 1.15f,
                bottomY - h * 0.36f,
                tipX + tipR * 0.65f,
                bottomY
            )
            vectorPath.close()
            canvas.drawPath(vectorPath, fillPaint)
        }
    }

    private fun drawRadical(canvas: Canvas, box: MathBox.RadicalBox, x: Float, baselineY: Float) {
        box.index?.let { idx ->
            drawRecursive(canvas, idx.box, x + idx.x, baselineY + idx.baselineYOffset)
        }
        drawRecursive(canvas, box.radicand.box, x + box.radicand.x, baselineY + box.radicand.baselineYOffset)

        val barY = baselineY + box.barYOffset
        val bottomY = baselineY + box.bottomYOffset
        val hookStart = x + box.barLeftX - box.hookWidth
        val barStart = x + box.barLeftX
        val barEnd = (x + box.width - box.strokeWidth * 0.5f).coerceAtLeast(barStart)
        val kneeY = baselineY + box.kneeYOffset

        strokePaint.strokeWidth = box.strokeWidth
        vectorPath.reset()
        vectorPath.moveTo(hookStart, kneeY + box.hookWidth * 0.12f)
        vectorPath.lineTo(hookStart + box.hookWidth * 0.24f, kneeY)
        vectorPath.lineTo(hookStart + box.hookWidth * 0.56f, bottomY)
        vectorPath.lineTo(barStart, barY)
        vectorPath.lineTo(barEnd, barY)
        canvas.drawPath(vectorPath, strokePaint)
    }

    private fun drawDelimiter(canvas: Canvas, box: MathBox.DelimiterBox, x: Float, baselineY: Float) {
        if (!box.stretched) {
            AndroidMathTextMeasurer.applyMathTextStyle(textPaint, MathTextStyle.NORMAL, box.fontSize)
            canvas.drawText(box.glyph, x, baselineY, textPaint)
            return
        }

        val top = baselineY - box.ascent
        val bottom = baselineY + box.descent
        val midY = (top + bottom) / 2f
        val left = x
        val right = x + box.width
        val midX = (left + right) / 2f
        val inset = min(box.strokeWidth * 0.8f, box.width * 0.32f)

        strokePaint.strokeWidth = box.strokeWidth
        vectorPath.reset()

        when (box.glyph) {
            "(" -> {
                val ctrlX = (2f * (left + inset) - (right - inset))
                vectorPath.moveTo(right - inset, top)
                vectorPath.quadTo(ctrlX, midY, right - inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            ")" -> {
                val ctrlX = (2f * (right - inset) - (left + inset))
                vectorPath.moveTo(left + inset, top)
                vectorPath.quadTo(ctrlX, midY, left + inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "[" -> {
                vectorPath.moveTo(right - inset, top)
                vectorPath.lineTo(left + inset, top)
                vectorPath.lineTo(left + inset, bottom)
                vectorPath.lineTo(right - inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "]" -> {
                vectorPath.moveTo(left + inset, top)
                vectorPath.lineTo(right - inset, top)
                vectorPath.lineTo(right - inset, bottom)
                vectorPath.lineTo(left + inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "{" -> drawVerticalCurlyBrace(canvas, left + inset, right - inset, top, bottom, pointsLeft = true)

            "}" -> drawVerticalCurlyBrace(canvas, left + inset, right - inset, top, bottom, pointsLeft = false)

            "|" -> canvas.drawLine(midX, top, midX, bottom, strokePaint)

            "‖" -> {
                val maxOffset = ((box.width - box.strokeWidth) / 2f).coerceAtLeast(0f)
                val offset = min(max(box.strokeWidth * 1.3f, box.width * 0.22f), maxOffset)
                canvas.drawLine(midX - offset, top, midX - offset, bottom, strokePaint)
                canvas.drawLine(midX + offset, top, midX + offset, bottom, strokePaint)
            }

            "⟨" -> {
                vectorPath.moveTo(right - inset, top)
                vectorPath.lineTo(left + inset, midY)
                vectorPath.lineTo(right - inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "⟩" -> {
                vectorPath.moveTo(left + inset, top)
                vectorPath.lineTo(right - inset, midY)
                vectorPath.lineTo(left + inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "⌊" -> {
                vectorPath.moveTo(left + inset, top)
                vectorPath.lineTo(left + inset, bottom)
                vectorPath.lineTo(right - inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "⌋" -> {
                vectorPath.moveTo(right - inset, top)
                vectorPath.lineTo(right - inset, bottom)
                vectorPath.lineTo(left + inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "⌈" -> {
                vectorPath.moveTo(right - inset, top)
                vectorPath.lineTo(left + inset, top)
                vectorPath.lineTo(left + inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "⌉" -> {
                vectorPath.moveTo(left + inset, top)
                vectorPath.lineTo(right - inset, top)
                vectorPath.lineTo(right - inset, bottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            "/" -> canvas.drawLine(right - inset, top, left + inset, bottom, strokePaint)

            "\\" -> canvas.drawLine(left + inset, top, right - inset, bottom, strokePaint)

            else -> {
                AndroidMathTextMeasurer.applyMathTextStyle(textPaint, MathTextStyle.NORMAL, box.fontSize)
                canvas.drawText(box.glyph, x, baselineY, textPaint)
            }
        }
    }

    private fun drawVerticalCurlyBrace(
        canvas: Canvas,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        pointsLeft: Boolean
    ) {
        val midY = (top + bottom) / 2f
        val midX = (left + right) / 2f
        val tipX = if (pointsLeft) left else right
        val endX = if (pointsLeft) right else left
        val curve = min((bottom - top).coerceAtLeast(0f) * 0.16f, (right - left).coerceAtLeast(0f) * 1.1f)
            .coerceAtLeast(0f)

        vectorPath.reset()
        vectorPath.moveTo(endX, top)
        vectorPath.quadTo(midX, top, midX, top + curve)
        vectorPath.lineTo(midX, midY - curve)
        vectorPath.quadTo(midX, midY, tipX, midY)
        vectorPath.quadTo(midX, midY, midX, midY + curve)
        vectorPath.lineTo(midX, bottom - curve)
        vectorPath.quadTo(midX, bottom, endX, bottom)
        canvas.drawPath(vectorPath, strokePaint)
    }

    private fun drawAccent(canvas: Canvas, box: MathBox.AccentBox, x: Float, baselineY: Float) {
        drawRecursive(canvas, box.body.box, x + box.body.x, baselineY + box.body.baselineYOffset)

        val axLeft = x + box.accentLeftX
        val axRight = axLeft + box.accentWidth
        val axMidX = (axLeft + axRight) / 2f
        val axTop = baselineY + box.accentTopOffset
        val axBottom = axTop + box.accentHeight
        val axMidY = (axTop + axBottom) / 2f

        strokePaint.strokeWidth = box.strokeWidth
        vectorPath.reset()

        when (box.kind) {
            AccentKind.BAR, AccentKind.UNDERLINE -> {
                canvas.drawLine(axLeft, axMidY, axRight, axMidY, strokePaint)
            }

            AccentKind.HAT -> {
                vectorPath.moveTo(axLeft + box.accentWidth * 0.08f, axBottom)
                vectorPath.lineTo(axMidX, axTop)
                vectorPath.lineTo(axRight - box.accentWidth * 0.08f, axBottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            AccentKind.VEC -> {
                val headLen = min(box.accentWidth * 0.34f, box.accentHeight * 0.9f)
                canvas.drawLine(axLeft, axMidY, axRight, axMidY, strokePaint)
                vectorPath.moveTo(axRight - headLen, axTop)
                vectorPath.lineTo(axRight, axMidY)
                vectorPath.lineTo(axRight - headLen, axBottom)
                canvas.drawPath(vectorPath, strokePaint)
            }

            AccentKind.TILDE -> {
                vectorPath.moveTo(axLeft, axMidY + box.accentHeight * 0.25f)
                vectorPath.cubicTo(
                    axLeft + box.accentWidth * 0.33f,
                    axTop - box.accentHeight * 0.30f,
                    axLeft + box.accentWidth * 0.67f,
                    axBottom + box.accentHeight * 0.30f,
                    axRight,
                    axMidY - box.accentHeight * 0.25f
                )
                canvas.drawPath(vectorPath, strokePaint)
            }

            AccentKind.DOT -> {
                val r = max(box.strokeWidth * 0.9f, box.accentHeight * 0.38f)
                canvas.drawCircle(axMidX, axMidY, r, fillPaint)
            }

            AccentKind.DDOT -> {
                val r = max(box.strokeWidth * 0.85f, box.accentHeight * 0.36f)
                val sep = max(r * 2.2f, box.accentWidth * 0.20f)
                canvas.drawCircle(axMidX - sep / 2f, axMidY, r, fillPaint)
                canvas.drawCircle(axMidX + sep / 2f, axMidY, r, fillPaint)
            }

            AccentKind.DDDOT -> {
                val r = max(box.strokeWidth * 0.80f, box.accentHeight * 0.34f)
                val sep = max(r * 2.3f, box.accentWidth * 0.19f)
                canvas.drawCircle(axMidX - sep, axMidY, r, fillPaint)
                canvas.drawCircle(axMidX, axMidY, r, fillPaint)
                canvas.drawCircle(axMidX + sep, axMidY, r, fillPaint)
            }

            AccentKind.CANCEL -> {
                canvas.drawLine(axLeft, axBottom, axRight, axTop, strokePaint)
            }

            AccentKind.OVERBRACE -> drawHorizontalCurlyBrace(canvas, axLeft, axRight, axTop, axBottom, pointsUp = true)

            AccentKind.UNDERBRACE -> drawHorizontalCurlyBrace(
                canvas,
                axLeft,
                axRight,
                axTop,
                axBottom,
                pointsUp = false
            )

            AccentKind.BOXED -> {
                canvas.drawRect(axLeft, axTop, axRight, axBottom, strokePaint)
            }
        }
    }

    private fun drawHorizontalCurlyBrace(
        canvas: Canvas,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        pointsUp: Boolean
    ) {
        val midX = (left + right) / 2f
        val midY = (top + bottom) / 2f
        val tipY = if (pointsUp) top else bottom
        val endY = if (pointsUp) bottom else top
        val curve = min((right - left) * 0.16f, (bottom - top) * 1.1f)

        vectorPath.reset()
        vectorPath.moveTo(left, endY)
        vectorPath.quadTo(left, midY, left + curve, midY)
        vectorPath.lineTo(midX - curve, midY)
        vectorPath.quadTo(midX, midY, midX, tipY)
        vectorPath.quadTo(midX, midY, midX + curve, midY)
        vectorPath.lineTo(right - curve, midY)
        vectorPath.quadTo(right, midY, right, endY)
        canvas.drawPath(vectorPath, strokePaint)
    }
}
