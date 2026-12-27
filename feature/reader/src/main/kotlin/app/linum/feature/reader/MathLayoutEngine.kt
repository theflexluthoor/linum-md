package app.linum.feature.reader

import app.linum.core.model.AccentKind
import app.linum.core.model.FracStyle
import app.linum.core.model.MathNode
import app.linum.core.model.MathTextStyle
import app.linum.core.model.MatrixKind
import kotlin.math.max

/**
 * Text measurement snapshot returned by a [MathTextMeasurer] for a single math text run.
 *
 * [ascent] and [descent] are both positive magnitudes measured from the typographic baseline.
 */
data class MathTextMetrics(val width: Float, val ascent: Float, val descent: Float)

/**
 * Abstraction over platform font measurement so [MathLayoutEngine] stays 100% pure Kotlin and
 * JVM unit-testable without Robolectric or Android framework stubs.
 */
fun interface MathTextMeasurer {
    fun measure(text: String, style: MathTextStyle, fontSize: Float): MathTextMetrics
}

/**
 * Child [MathBox] positioned relative to its parent's `(0, baselineY)` origin.
 *
 * Negative [baselineYOffset] moves the child upward; positive moves downward.
 */
data class MathPlacedBox(val x: Float, val baselineYOffset: Float, val box: MathBox)

/**
 * Immutable measured vector layout tree produced by [MathLayoutEngine] and rendered identically
 * by [MathCanvasPainter] on both live Android `Canvas` and A4 `PdfDocument` pages.
 */
sealed interface MathBox {
    val width: Float
    val ascent: Float
    val descent: Float
    val height: Float
        get() = ascent + descent

    data class Empty(
        override val width: Float = 0f,
        override val ascent: Float = 0f,
        override val descent: Float = 0f
    ) : MathBox

    data class TextRun(
        val text: String,
        val style: MathTextStyle,
        val fontSize: Float,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float
    ) : MathBox

    data class HLine(
        val ruleWidth: Float,
        val thickness: Float,
        override val width: Float = ruleWidth,
        override val ascent: Float = thickness / 2f,
        override val descent: Float = thickness / 2f
    ) : MathBox

    data class Group(
        val children: List<MathPlacedBox>,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float
    ) : MathBox

    data class RadicalBox(
        val hookWidth: Float,
        val strokeWidth: Float,
        val index: MathPlacedBox?,
        val radicand: MathPlacedBox,
        val barYOffset: Float,
        val kneeYOffset: Float,
        val bottomYOffset: Float,
        val barLeftX: Float,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float
    ) : MathBox

    data class DelimiterBox(
        val glyph: String,
        val strokeWidth: Float,
        val fontSize: Float,
        val stretched: Boolean,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float
    ) : MathBox

    data class AccentBox(
        val kind: AccentKind,
        val body: MathPlacedBox,
        val accentLeftX: Float,
        val accentWidth: Float,
        val accentTopOffset: Float,
        val accentHeight: Float,
        val strokeWidth: Float,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float
    ) : MathBox

    data class PrimeBox(
        val count: Int,
        val strokeWidth: Float,
        val gap: Float,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float = 0f
    ) : MathBox

    data class TaggedBox(
        val body: MathBox,
        val tag: MathBox,
        val gap: Float,
        override val width: Float,
        override val ascent: Float,
        override val descent: Float
    ) : MathBox
}

/**
 * Pure TeX-inspired mathematical layout engine converting a [MathNode] AST into positioned
 * vector [MathBox] primitives with math-axis alignment, script-level scaling, collision-free
 * subscripts/superscripts, stretched delimiters, radicals, accents, and matrix/aligned grids.
 */
object MathLayoutEngine {

    private const val AXIS_RATIO: Float = 0.28f
    private const val SCRIPT_SCALE_L1: Float = 0.72f
    private const val SCRIPT_SCALE_L2: Float = 0.56f
    private const val MIN_SCRIPT_FLOOR_RATIO: Float = 0.48f

    private const val THIN_SPACE_EM: Float = 0.16f
    private const val MED_SPACE_EM: Float = 0.22f
    private const val THICK_SPACE_EM: Float = 0.28f

    private const val MAX_LAYOUT_DEPTH: Int = 40
    private const val MAX_PRIME_COUNT: Int = 8
    private const val PRIME_HEIGHT_EM: Float = 0.38f
    private const val PRIME_GAP_EM: Float = 0.055f
    private const val TAG_MIN_GAP_EM: Float = 1.2f

    private val INTEGRAL_GLYPHS: Set<String> = setOf("∫", "∬", "∭", "∮")
    private val SYMBOL_BIG_OPS: Set<String> = setOf("∑", "∏", "∐", "⋃", "⋂", "⋁", "⋀", "⨁", "⨂", "⨀", "⨄", "⨆")
    private val OPENING_DELIMITERS: Set<String> = setOf("(", "[", "{", "⟨", "⌊", "⌈")

    private const val MIN_STROKE_WIDTH: Float = 0.5f

    fun layout(node: MathNode, baseFontSize: Float, isDisplay: Boolean, measurer: MathTextMeasurer): MathBox {
        val safeBaseSize = if (!baseFontSize.isFinite()) 16f else baseFontSize.coerceAtLeast(1f)
        val minFontSize = safeBaseSize * MIN_SCRIPT_FLOOR_RATIO
        return layoutNode(
            node = node,
            fontSize = safeBaseSize,
            minFontSize = minFontSize,
            isDisplay = isDisplay,
            scriptLevel = 0,
            depth = 0,
            measurer = measurer
        )
    }

    private fun layoutNode(
        node: MathNode,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer,
        implicitLeadingBase: Boolean = false
    ): MathBox {
        if (depth > MAX_LAYOUT_DEPTH) {
            return MathBox.Empty()
        }
        return when (node) {
            is MathNode.Row -> layoutRow(
                node.items,
                fontSize,
                minFontSize,
                isDisplay,
                scriptLevel,
                depth + 1,
                measurer,
                implicitLeadingBase
            )

            is MathNode.Atom -> {
                val atomBox = layoutAtom(node.text, node.style, fontSize, measurer)
                if (implicitLeadingBase && scriptLevel == 0) {
                    val lead = leadingSpacing(
                        item = node,
                        prev = null,
                        fontSize = fontSize,
                        implicitLeadingBase = true,
                        spaceScale = 1.0f
                    )
                    if (lead > 0f) {
                        MathBox.Group(
                            children = listOf(MathPlacedBox(x = lead, baselineYOffset = 0f, box = atomBox)),
                            width = lead + atomBox.width,
                            ascent = atomBox.ascent,
                            descent = atomBox.descent
                        )
                    } else {
                        atomBox
                    }
                } else {
                    atomBox
                }
            }

            is MathNode.Space -> layoutSpace(node.widthEmHundredths, fontSize)

            is MathNode.Frac -> layoutFrac(node, fontSize, minFontSize, isDisplay, scriptLevel, depth + 1, measurer)

            is MathNode.Sqrt -> layoutSqrt(node, fontSize, minFontSize, isDisplay, scriptLevel, depth + 1, measurer)

            is MathNode.Scripts -> layoutScripts(
                node,
                fontSize,
                minFontSize,
                isDisplay,
                scriptLevel,
                depth + 1,
                measurer
            )

            is MathNode.BigOp -> layoutBigOp(node, fontSize, isDisplay, measurer)

            is MathNode.Delimited -> layoutDelimited(
                node,
                fontSize,
                minFontSize,
                isDisplay,
                scriptLevel,
                depth + 1,
                measurer
            )

            is MathNode.Accent -> layoutAccent(node, fontSize, minFontSize, isDisplay, scriptLevel, depth + 1, measurer)

            is MathNode.Matrix -> layoutMatrix(node, fontSize, minFontSize, isDisplay, scriptLevel, depth + 1, measurer)

            is MathNode.Tagged -> layoutTagged(node, fontSize, minFontSize, isDisplay, scriptLevel, depth + 1, measurer)

            is MathNode.Fallback -> layoutAtom(node.raw, MathTextStyle.MONOSPACE, fontSize * 0.90f, measurer)
        }
    }

    private fun layoutAtom(text: String, style: MathTextStyle, fontSize: Float, measurer: MathTextMeasurer): MathBox {
        if (text.isEmpty()) {
            val fallbackAscent = fontSize * 0.72f
            return MathBox.Empty(width = 0f, ascent = fallbackAscent, descent = fontSize * 0.18f)
        }
        val primeCount = if (style == MathTextStyle.NORMAL) countPrimeChars(text) else null
        if (primeCount != null) {
            return buildPrimeBox(primeCount, fontSize)
        }
        val m = measurer.measure(text, style, fontSize)
        return MathBox.TextRun(
            text = text,
            style = style,
            fontSize = fontSize,
            width = m.width.coerceAtLeast(0f),
            ascent = m.ascent.coerceAtLeast(0f),
            descent = m.descent.coerceAtLeast(0f)
        )
    }

    private fun countPrimeChars(text: String): Int? {
        if (text.isEmpty()) return null
        var count = 0
        for (ch in text) {
            count += when (ch) {
                '′' -> 1
                '″' -> 2
                '‴' -> 3
                else -> return null
            }
        }
        return count.coerceIn(1, MAX_PRIME_COUNT)
    }

    private fun extractLeadingPrimes(node: MathNode): Pair<Int, MathNode?>? = when (node) {
        is MathNode.Atom -> {
            if (node.style != MathTextStyle.NORMAL) {
                null
            } else {
                countPrimeChars(node.text)?.let { it to null }
            }
        }

        is MathNode.Row -> {
            var totalCount = 0
            var idx = 0
            while (idx < node.items.size) {
                val atom = node.items[idx] as? MathNode.Atom ?: break
                if (atom.style != MathTextStyle.NORMAL) break
                val c = countPrimeChars(atom.text) ?: break
                totalCount += c
                idx += 1
            }
            if (totalCount == 0) return null
            val clamped = totalCount.coerceIn(1, MAX_PRIME_COUNT)
            val rest = when (node.items.size - idx) {
                0 -> null
                1 -> node.items[idx]
                else -> MathNode.Row(node.items.subList(idx, node.items.size))
            }
            clamped to rest
        }

        else -> null
    }

    private fun buildPrimeBox(count: Int, fontSize: Float): MathBox.PrimeBox {
        val safeCount = count.coerceIn(1, MAX_PRIME_COUNT)
        val primeH = fontSize * PRIME_HEIGHT_EM
        val strokeW = max(fontSize * 0.06f, MIN_STROKE_WIDTH)
        val singleW = max(primeH * 0.50f, strokeW * 2.2f)
        val gap = fontSize * PRIME_GAP_EM
        val totalW = safeCount * singleW + (safeCount - 1) * gap + fontSize * 0.02f
        return MathBox.PrimeBox(
            count = safeCount,
            strokeWidth = strokeW,
            gap = gap,
            width = totalW,
            ascent = primeH,
            descent = 0f
        )
    }

    private fun layoutTagged(
        node: MathNode.Tagged,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        val bodyBox = layoutNode(node.body, fontSize, minFontSize, isDisplay, scriptLevel, depth, measurer)
        val tagNode = if (node.starred) {
            node.tag
        } else {
            MathNode.Row(
                listOf(
                    MathNode.Atom("(", MathTextStyle.NORMAL),
                    node.tag,
                    MathNode.Atom(")", MathTextStyle.NORMAL)
                )
            )
        }
        val tagBox = layoutNode(tagNode, fontSize, minFontSize, false, scriptLevel, depth, measurer)
        val gap = fontSize * TAG_MIN_GAP_EM
        return MathBox.TaggedBox(
            body = bodyBox,
            tag = tagBox,
            gap = gap,
            width = bodyBox.width + gap + tagBox.width,
            ascent = max(bodyBox.ascent, tagBox.ascent),
            descent = max(bodyBox.descent, tagBox.descent)
        )
    }

    private fun layoutSpace(widthEmHundredths: Int, fontSize: Float): MathBox {
        val clampedEm = widthEmHundredths.coerceIn(-100, 600) / 100f
        return MathBox.Empty(width = clampedEm * fontSize, ascent = 0f, descent = 0f)
    }

    private fun layoutRow(
        items: List<MathNode>,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer,
        implicitLeadingBase: Boolean = false
    ): MathBox {
        if (items.isEmpty()) return MathBox.Empty()
        val children = ArrayList<MathPlacedBox>(items.size)
        var cursorX = 0f
        var maxRight = 0f
        var maxAscent = 0f
        var maxDescent = 0f
        val spaceScale = when (scriptLevel) {
            0 -> 1.0f
            1 -> 0.50f
            else -> 0f
        }

        var lastItalicItem: MathNode? = null
        var lastItalicRightEdge = 0f

        for (i in items.indices) {
            val item = items[i]
            val prev = items.getOrNull(i - 1)
            val next = items.getOrNull(i + 1)

            if (spaceScale > 0f) {
                val leadSpace = leadingSpacing(
                    item = item,
                    prev = prev,
                    fontSize = fontSize,
                    implicitLeadingBase = i == 0 && implicitLeadingBase,
                    spaceScale = spaceScale
                )
                cursorX = (cursorX + leadSpace).coerceAtLeast(0f)
            }

            // Ensure negative TeX kerning (`\!`) authored for Computer Modern fonts never pulls a
            // delimiter into the overhanging ascender of a preceding italic letter (`f\!\left(`).
            if (lastItalicItem != null && item !is MathNode.Space) {
                val requiredGap = italicCorrectionBefore(lastItalicItem, item, fontSize)
                if (requiredGap > 0f) {
                    cursorX = max(cursorX, lastItalicRightEdge + requiredGap)
                }
                lastItalicItem = null
            }

            val childBox = layoutNode(item, fontSize, minFontSize, isDisplay, scriptLevel, depth, measurer)
            if (childBox is MathBox.Empty && childBox.width != 0f) {
                cursorX = (cursorX + childBox.width).coerceAtLeast(0f)
            } else {
                children.add(MathPlacedBox(x = cursorX, baselineYOffset = 0f, box = childBox))
                cursorX += childBox.width
                if (cursorX > maxRight) maxRight = cursorX
                if (childBox.ascent > maxAscent) maxAscent = childBox.ascent
                if (childBox.descent > maxDescent) maxDescent = childBox.descent
                if (item is MathNode.Atom &&
                    (item.style == MathTextStyle.ITALIC || item.style == MathTextStyle.BOLD_ITALIC)
                ) {
                    lastItalicItem = item
                    lastItalicRightEdge = cursorX
                } else {
                    lastItalicItem = null
                }
            }

            if (spaceScale > 0f && next != null) {
                cursorX += trailingSpacing(
                    item = item,
                    prev = prev,
                    next = next,
                    fontSize = fontSize,
                    implicitLeadingBase = i == 0 && implicitLeadingBase,
                    spaceScale = spaceScale
                )
            }
        }
        return MathBox.Group(
            children = children,
            width = max(cursorX, maxRight).coerceAtLeast(0f),
            ascent = maxAscent,
            descent = maxDescent
        )
    }

    private fun leadingSpacing(
        item: MathNode,
        prev: MathNode?,
        fontSize: Float,
        implicitLeadingBase: Boolean,
        spaceScale: Float
    ): Float {
        if (prev is MathNode.Space) return 0f
        if (prev == null && !implicitLeadingBase) return 0f
        val atom = unwrapSpacingAtom(item) ?: return 0f
        return when (atom.style) {
            MathTextStyle.RELATION -> THICK_SPACE_EM * spaceScale * fontSize

            MathTextStyle.BINARY_OP -> {
                if (prev != null && isUnaryContext(prev)) 0f else MED_SPACE_EM * spaceScale * fontSize
            }

            else -> 0f
        }
    }

    private fun trailingSpacing(
        item: MathNode,
        prev: MathNode?,
        next: MathNode,
        fontSize: Float,
        implicitLeadingBase: Boolean,
        spaceScale: Float
    ): Float {
        if (next is MathNode.Space) return 0f
        if (isCloseDelimiterAtom(next)) return 0f
        if (isBigOpNode(item) && spaceScale >= 1.0f) {
            return THIN_SPACE_EM * fontSize
        }
        val atom = unwrapSpacingAtom(item) ?: return 0f
        return when (atom.style) {
            MathTextStyle.RELATION -> THICK_SPACE_EM * spaceScale * fontSize

            MathTextStyle.BINARY_OP -> {
                if (!implicitLeadingBase && isUnaryContext(prev)) 0f else MED_SPACE_EM * spaceScale * fontSize
            }

            MathTextStyle.PUNCTUATION -> if (spaceScale >= 1.0f) THIN_SPACE_EM * fontSize else 0f

            MathTextStyle.NORMAL -> {
                // Thin space after upright multi-letter function names like `sin x` or `log n`.
                if (spaceScale >= 1.0f &&
                    atom.text.length >= 2 &&
                    atom.text.all { it.isLetter() || it == ' ' } &&
                    !isOpenDelimiterAtom(next)
                ) {
                    THIN_SPACE_EM * fontSize
                } else {
                    0f
                }
            }

            else -> 0f
        }
    }

    /**
     * Adds TeX-style right overhang clearance after slanted serif italic letters (especially `f`,
     * whose hooked top ascender projects well past `TextPaint.measureText()` advance width) before
     * tall delimiters (`\left(...\right)`), plain `(`, `[`, or closing delimiters.
     */
    private fun italicCorrectionBefore(item: MathNode, next: MathNode, fontSize: Float): Float {
        if (item !is MathNode.Atom) return 0f
        if (item.style != MathTextStyle.ITALIC && item.style != MathTextStyle.BOLD_ITALIC) return 0f
        val lastCh = item.text.lastOrNull() ?: return 0f
        val isBeforeDelimiter = next is MathNode.Delimited || isOpenDelimiterAtom(next) || isCloseDelimiterAtom(next)
        if (!isBeforeDelimiter) return 0f
        return when (lastCh) {
            'f' -> if (next is MathNode.Delimited) 0.24f * fontSize else 0.14f * fontSize

            'd', 'j', 'y', 'g', 'F', 'P', 'T', 'V', 'W', 'Y' -> if (next is MathNode.Delimited) {
                0.12f * fontSize
            } else {
                0.06f *
                    fontSize
            }

            else -> if (next is MathNode.Delimited) 0.08f * fontSize else 0f
        }
    }

    private fun unwrapSpacingAtom(node: MathNode): MathNode.Atom? = when (node) {
        is MathNode.Atom -> node
        is MathNode.Scripts -> node.base as? MathNode.Atom
        else -> null
    }

    private fun isBigOpNode(node: MathNode): Boolean =
        node is MathNode.BigOp || (node is MathNode.Scripts && node.base is MathNode.BigOp)

    private fun isUnaryContext(prev: MathNode?): Boolean {
        if (prev == null) return true
        if (isBigOpNode(prev)) return true
        val atom = unwrapSpacingAtom(prev) ?: return false
        return atom.style == MathTextStyle.BINARY_OP ||
            atom.style == MathTextStyle.RELATION ||
            atom.style == MathTextStyle.PUNCTUATION ||
            atom.text in OPENING_DELIMITERS
    }

    private fun isOpenDelimiterAtom(node: MathNode): Boolean = node is MathNode.Atom && node.text in OPENING_DELIMITERS

    private fun isCloseDelimiterAtom(node: MathNode): Boolean =
        node is MathNode.Atom && (node.text == ")" || node.text == "]" || node.text == "}" || node.text == "⟩")

    private fun layoutFrac(
        node: MathNode.Frac,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        val childScale = when (node.style) {
            FracStyle.DISPLAY -> 0.92f
            FracStyle.TEXT -> 0.74f
            FracStyle.AUTO, FracStyle.BINOM -> if (isDisplay && scriptLevel == 0) 0.88f else 0.74f
        }
        val childSize = (fontSize * childScale).coerceAtLeast(minFontSize)
        val childDisplay = node.style == FracStyle.DISPLAY
        val nextLevel = (scriptLevel + 1).coerceAtMost(2)

        val numBox = layoutNode(node.numerator, childSize, minFontSize, childDisplay, nextLevel, depth, measurer)
        val denBox = layoutNode(node.denominator, childSize, minFontSize, childDisplay, nextLevel, depth, measurer)

        val axisY = fontSize * AXIS_RATIO
        val barThickness = if (node.style == FracStyle.BINOM) 0f else max(fontSize * 0.055f, MIN_STROKE_WIDTH)
        val gap = if (node.style == FracStyle.BINOM) fontSize * 0.14f else max(barThickness * 2.2f, fontSize * 0.14f)
        val overhang = if (node.style == FracStyle.BINOM) 0f else fontSize * 0.10f
        val outerPad = fontSize * 0.08f

        val innerWidth = max(numBox.width, denBox.width) + overhang * 2f
        val totalWidth = innerWidth + outerPad * 2f

        val numX = outerPad + (innerWidth - numBox.width) / 2f
        val denX = outerPad + (innerWidth - denBox.width) / 2f
        val numBaselineY = -axisY - barThickness / 2f - gap - numBox.descent
        val denBaselineY = -axisY + barThickness / 2f + gap + denBox.ascent

        val children = ArrayList<MathPlacedBox>(3)
        children.add(MathPlacedBox(x = numX, baselineYOffset = numBaselineY, box = numBox))
        if (barThickness > 0f) {
            children.add(
                MathPlacedBox(
                    x = outerPad,
                    baselineYOffset = -axisY,
                    box = MathBox.HLine(ruleWidth = innerWidth, thickness = barThickness)
                )
            )
        }
        children.add(MathPlacedBox(x = denX, baselineYOffset = denBaselineY, box = denBox))

        val ascent = max(axisY + barThickness / 2f, -numBaselineY + numBox.ascent)
        val descent = max(0f, denBaselineY + denBox.descent)
        return MathBox.Group(children = children, width = totalWidth, ascent = ascent, descent = descent)
    }

    private fun layoutSqrt(
        node: MathNode.Sqrt,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        val radBox = layoutNode(node.radicand, fontSize, minFontSize, isDisplay, scriptLevel, depth, measurer)
        val strokeW = max(fontSize * 0.055f, MIN_STROKE_WIDTH)
        val topGap = fontSize * 0.14f
        val rightPad = fontSize * 0.08f
        val radAscent = max(radBox.ascent, fontSize * 0.65f)
        val radDescent = max(radBox.descent, fontSize * 0.10f)
        val contentHeight = radAscent + radDescent
        val barYOffset = -radAscent - topGap - strokeW * 0.5f
        val bottomYOffset = radDescent
        val kneeYOffset = barYOffset + (bottomYOffset - barYOffset) * 0.56f

        val hookWidth = (fontSize * 0.52f + (contentHeight - fontSize).coerceAtLeast(0f) * 0.14f)
            .coerceIn(fontSize * 0.52f, fontSize * 1.10f)

        var leftLead = 0f
        var placedIndex: MathPlacedBox? = null
        val indexNode = node.index
        if (indexNode != null) {
            val idxSize = (fontSize * SCRIPT_SCALE_L2).coerceAtLeast(minFontSize)
            val idxBox = layoutNode(indexNode, idxSize, minFontSize, false, 2, depth, measurer)
            val availableAboveHook = hookWidth * 0.55f
            leftLead = (idxBox.width - availableAboveHook).coerceAtLeast(0f)
            val idxX = leftLead + availableAboveHook - idxBox.width
            // Seat the root degree neatly above the exact same radical hook knee drawn by MathCanvasPainter.
            val idxBaselineY = kneeYOffset - fontSize * 0.08f - idxBox.descent
            placedIndex = MathPlacedBox(x = idxX, baselineYOffset = idxBaselineY, box = idxBox)
        }

        val barLeftX = leftLead + hookWidth
        val radX = barLeftX + strokeW * 0.8f

        val totalWidth = radX + radBox.width + rightPad
        val indexAscent = placedIndex?.let { -it.baselineYOffset + it.box.ascent } ?: 0f
        val ascent = max(-barYOffset + strokeW * 0.6f, indexAscent)
        val descent = bottomYOffset + strokeW * 0.6f

        return MathBox.RadicalBox(
            hookWidth = hookWidth,
            strokeWidth = strokeW,
            index = placedIndex,
            radicand = MathPlacedBox(x = radX, baselineYOffset = 0f, box = radBox),
            barYOffset = barYOffset,
            kneeYOffset = kneeYOffset,
            bottomYOffset = bottomYOffset,
            barLeftX = barLeftX,
            width = totalWidth,
            ascent = ascent,
            descent = descent
        )
    }

    private fun layoutScripts(
        node: MathNode.Scripts,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        val baseBox = layoutNode(node.base, fontSize, minFontSize, isDisplay, scriptLevel, depth, measurer)
        val nextLevel = (scriptLevel + 1).coerceAtMost(2)
        val scriptScale = if (scriptLevel == 0) SCRIPT_SCALE_L1 else SCRIPT_SCALE_L2
        val scriptSize = (fontSize * scriptScale).coerceAtLeast(minFontSize)

        val subBox = node.sub?.let { layoutNode(it, scriptSize, minFontSize, false, nextLevel, depth, measurer) }
        val primeExtraction = node.sup?.let(::extractLeadingPrimes)
        val supBox: MathBox? = if (primeExtraction != null) {
            val (primeCount, restSup) = primeExtraction
            val primeBox = buildPrimeBox(primeCount, fontSize)
            if (restSup == null) {
                primeBox
            } else {
                val restBox = layoutNode(restSup, scriptSize, minFontSize, false, nextLevel, depth, measurer)
                val joinGap = fontSize * 0.04f
                val totalSupW = primeBox.width + joinGap + restBox.width
                MathBox.Group(
                    children = listOf(
                        MathPlacedBox(x = 0f, baselineYOffset = 0f, box = primeBox),
                        MathPlacedBox(x = primeBox.width + joinGap, baselineYOffset = 0f, box = restBox)
                    ),
                    width = totalSupW,
                    ascent = max(primeBox.ascent, restBox.ascent),
                    descent = max(primeBox.descent, restBox.descent)
                )
            }
        } else {
            node.sup?.let { layoutNode(it, scriptSize, minFontSize, false, nextLevel, depth, measurer) }
        }

        val baseNode = node.base
        val forceStacked = baseNode is MathNode.Accent &&
            (baseNode.kind == AccentKind.OVERBRACE || baseNode.kind == AccentKind.UNDERBRACE)
        if (node.limits && (isDisplay || forceStacked)) {
            return layoutStackedLimits(baseBox, subBox, supBox, fontSize)
        }

        val scriptX = baseBox.width + fontSize * 0.04f
        var supBaselineY = supBox?.let {
            if (primeExtraction != null) {
                -max(fontSize * 0.36f, baseBox.ascent - fontSize * 0.24f)
            } else {
                -max(fontSize * 0.42f, baseBox.ascent - fontSize * 0.36f)
            }
        } ?: 0f
        var subBaselineY = subBox?.let {
            max(fontSize * 0.24f, baseBox.descent + it.ascent * 0.18f - fontSize * 0.10f)
        } ?: 0f

        if (supBox != null && subBox != null) {
            val supBottom = supBaselineY + supBox.descent
            val subTop = subBaselineY - subBox.ascent
            val minClearance = fontSize * 0.10f
            if (subTop - supBottom < minClearance) {
                val push = (minClearance - (subTop - supBottom)) / 2f
                supBaselineY -= push
                subBaselineY += push
            }
        }

        val children = ArrayList<MathPlacedBox>(3)
        children.add(MathPlacedBox(x = 0f, baselineYOffset = 0f, box = baseBox))
        var maxWidth = baseBox.width
        var maxAscent = baseBox.ascent
        var maxDescent = baseBox.descent

        if (supBox != null) {
            children.add(MathPlacedBox(x = scriptX, baselineYOffset = supBaselineY, box = supBox))
            maxWidth = max(maxWidth, scriptX + supBox.width)
            maxAscent = max(maxAscent, -supBaselineY + supBox.ascent)
            maxDescent = max(maxDescent, supBaselineY + supBox.descent)
        }
        if (subBox != null) {
            children.add(MathPlacedBox(x = scriptX, baselineYOffset = subBaselineY, box = subBox))
            maxWidth = max(maxWidth, scriptX + subBox.width)
            maxAscent = max(maxAscent, -subBaselineY + subBox.ascent)
            maxDescent = max(maxDescent, subBaselineY + subBox.descent)
        }

        return MathBox.Group(children = children, width = maxWidth, ascent = maxAscent, descent = maxDescent)
    }

    private fun layoutStackedLimits(baseBox: MathBox, subBox: MathBox?, supBox: MathBox?, fontSize: Float): MathBox {
        val totalW = maxOf(baseBox.width, subBox?.width ?: 0f, supBox?.width ?: 0f)
        val gap = fontSize * 0.12f
        val children = ArrayList<MathPlacedBox>(3)

        children.add(MathPlacedBox(x = (totalW - baseBox.width) / 2f, baselineYOffset = 0f, box = baseBox))
        var maxAscent = baseBox.ascent
        var maxDescent = baseBox.descent

        if (supBox != null) {
            val supY = -baseBox.ascent - gap - supBox.descent
            children.add(MathPlacedBox(x = (totalW - supBox.width) / 2f, baselineYOffset = supY, box = supBox))
            maxAscent = max(maxAscent, -supY + supBox.ascent)
        }
        if (subBox != null) {
            val subY = baseBox.descent + gap + subBox.ascent
            children.add(MathPlacedBox(x = (totalW - subBox.width) / 2f, baselineYOffset = subY, box = subBox))
            maxDescent = max(maxDescent, subY + subBox.descent)
        }

        return MathBox.Group(children = children, width = totalW, ascent = maxAscent, descent = maxDescent)
    }

    private fun layoutBigOp(
        node: MathNode.BigOp,
        fontSize: Float,
        isDisplay: Boolean,
        measurer: MathTextMeasurer
    ): MathBox {
        val isIntegral = node.symbol in INTEGRAL_GLYPHS
        val isSymbolOp = node.symbol in SYMBOL_BIG_OPS
        if (!isIntegral && !isSymbolOp) {
            return layoutAtom(node.symbol, MathTextStyle.NORMAL, fontSize, measurer)
        }

        val opScale = when {
            isIntegral && isDisplay -> 1.65f
            isIntegral -> 1.22f
            isDisplay -> 1.48f
            else -> 1.16f
        }
        val opFontSize = fontSize * opScale
        val m = measurer.measure(node.symbol, MathTextStyle.NORMAL, opFontSize)
        val run = MathBox.TextRun(
            text = node.symbol,
            style = MathTextStyle.NORMAL,
            fontSize = opFontSize,
            width = m.width.coerceAtLeast(0f),
            ascent = m.ascent.coerceAtLeast(0f),
            descent = m.descent.coerceAtLeast(0f)
        )
        // Center the glyph vertically on the surrounding math axis.
        val axisY = fontSize * AXIS_RATIO
        val glyphCenterAboveBaseline = (run.ascent - run.descent) / 2f
        val yShift = glyphCenterAboveBaseline - axisY
        val ascent = max(0f, -yShift + run.ascent)
        val descent = max(0f, yShift + run.descent)
        return MathBox.Group(
            children = listOf(MathPlacedBox(x = 0f, baselineYOffset = yShift, box = run)),
            width = run.width,
            ascent = ascent,
            descent = descent
        )
    }

    private fun layoutDelimited(
        node: MathNode.Delimited,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        val bodyBox = layoutNode(node.body, fontSize, minFontSize, isDisplay, scriptLevel, depth, measurer)
        return wrapWithDelimiters(node.left, node.right, bodyBox, fontSize, measurer)
    }

    private fun wrapWithDelimiters(
        left: String,
        right: String,
        bodyBox: MathBox,
        fontSize: Float,
        measurer: MathTextMeasurer
    ): MathBox {
        val axisY = fontSize * AXIS_RATIO
        val pad = fontSize * 0.08f
        val halfSpan = max(bodyBox.ascent - axisY, bodyBox.descent + axisY) + pad
        val minHalfSpan = fontSize * 0.56f
        val targetHalf = max(halfSpan, minHalfSpan)
        val delimAscent = (targetHalf + axisY).coerceAtLeast(bodyBox.ascent)
        val delimDescent = (targetHalf - axisY).coerceAtLeast(bodyBox.descent)
        val isTall = (delimAscent + delimDescent) > fontSize * 1.38f

        val children = ArrayList<MathPlacedBox>(3)
        var x = 0f
        var maxAscent = bodyBox.ascent
        var maxDescent = bodyBox.descent

        if (left.isNotEmpty()) {
            if (isTall) x += fontSize * 0.05f
            val lBox = buildDelimiterBox(left, delimAscent, delimDescent, isTall, fontSize, measurer)
            children.add(MathPlacedBox(x = x, baselineYOffset = 0f, box = lBox))
            x += lBox.width + fontSize * 0.06f
            maxAscent = max(maxAscent, lBox.ascent)
            maxDescent = max(maxDescent, lBox.descent)
        }

        children.add(MathPlacedBox(x = x, baselineYOffset = 0f, box = bodyBox))
        x += bodyBox.width

        if (right.isNotEmpty()) {
            x += fontSize * 0.06f
            val rBox = buildDelimiterBox(right, delimAscent, delimDescent, isTall, fontSize, measurer)
            children.add(MathPlacedBox(x = x, baselineYOffset = 0f, box = rBox))
            x += rBox.width + if (isTall) fontSize * 0.05f else 0f
            maxAscent = max(maxAscent, rBox.ascent)
            maxDescent = max(maxDescent, rBox.descent)
        }

        return MathBox.Group(children = children, width = x, ascent = maxAscent, descent = maxDescent)
    }

    private fun buildDelimiterBox(
        glyph: String,
        ascent: Float,
        descent: Float,
        isTall: Boolean,
        fontSize: Float,
        measurer: MathTextMeasurer
    ): MathBox {
        val strokeW = max(fontSize * 0.06f, MIN_STROKE_WIDTH)
        if (!isTall) {
            val m = measurer.measure(glyph, MathTextStyle.NORMAL, fontSize)
            return MathBox.DelimiterBox(
                glyph = glyph,
                strokeWidth = strokeW,
                fontSize = fontSize,
                stretched = false,
                width = m.width.coerceAtLeast(fontSize * 0.28f),
                ascent = m.ascent.coerceAtLeast(fontSize * 0.65f),
                descent = m.descent.coerceAtLeast(fontSize * 0.15f)
            )
        }
        val totalH = ascent + descent
        val widthRatio = when (glyph) {
            "|" -> 0.24f
            "‖" -> 0.40f
            "{", "}" -> 0.50f
            "⟨", "⟩" -> 0.44f
            else -> 0.40f
        }
        val delimW = (fontSize * widthRatio + (totalH - fontSize * 1.4f).coerceAtLeast(0f) * 0.04f)
            .coerceIn(fontSize * 0.24f, fontSize * 0.72f)
        return MathBox.DelimiterBox(
            glyph = glyph,
            strokeWidth = strokeW,
            fontSize = fontSize,
            stretched = true,
            width = delimW,
            ascent = ascent,
            descent = descent
        )
    }

    private fun layoutAccent(
        node: MathNode.Accent,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        val body = layoutNode(node.body, fontSize, minFontSize, isDisplay, scriptLevel, depth, measurer)
        val strokeW = max(fontSize * 0.055f, MIN_STROKE_WIDTH)

        if (node.kind == AccentKind.BOXED) {
            val pad = fontSize * 0.26f
            val totalW = body.width + pad * 2f
            val ascent = body.ascent + pad
            val descent = body.descent + pad
            return MathBox.AccentBox(
                kind = AccentKind.BOXED,
                body = MathPlacedBox(x = pad, baselineYOffset = 0f, box = body),
                accentLeftX = strokeW / 2f,
                accentWidth = (totalW - strokeW).coerceAtLeast(1f),
                accentTopOffset = -ascent + strokeW / 2f,
                accentHeight = (ascent + descent - strokeW).coerceAtLeast(1f),
                strokeWidth = strokeW,
                width = totalW,
                ascent = ascent,
                descent = descent
            )
        }

        if (node.kind == AccentKind.CANCEL) {
            val padH = fontSize * 0.08f
            val padV = fontSize * 0.04f
            val totalW = body.width + padH * 2f
            val ascent = body.ascent + padV
            val descent = body.descent + padV
            val inset = strokeW * 0.5f
            return MathBox.AccentBox(
                kind = AccentKind.CANCEL,
                body = MathPlacedBox(x = padH, baselineYOffset = 0f, box = body),
                accentLeftX = inset,
                accentWidth = (totalW - strokeW).coerceAtLeast(1f),
                accentTopOffset = -ascent + inset,
                accentHeight = (ascent + descent - strokeW).coerceAtLeast(1f),
                strokeWidth = strokeW,
                width = totalW,
                ascent = ascent,
                descent = descent
            )
        }

        val gap = fontSize * 0.12f
        val accentW = when (node.kind) {
            AccentKind.DDDOT -> max(body.width, fontSize * 0.56f)
            else -> max(body.width, fontSize * 0.42f)
        }
        val bodyX = (accentW - body.width) / 2f

        return when (node.kind) {
            AccentKind.UNDERLINE -> {
                val accH = strokeW
                val topOff = body.descent + gap
                MathBox.AccentBox(
                    kind = node.kind,
                    body = MathPlacedBox(x = bodyX, baselineYOffset = 0f, box = body),
                    accentLeftX = 0f,
                    accentWidth = accentW,
                    accentTopOffset = topOff,
                    accentHeight = accH,
                    strokeWidth = strokeW,
                    width = accentW,
                    ascent = body.ascent,
                    descent = topOff + accH + strokeW * 0.5f
                )
            }

            AccentKind.UNDERBRACE -> {
                val accH = fontSize * 0.24f
                val topOff = body.descent + gap
                MathBox.AccentBox(
                    kind = node.kind,
                    body = MathPlacedBox(x = bodyX, baselineYOffset = 0f, box = body),
                    accentLeftX = 0f,
                    accentWidth = accentW,
                    accentTopOffset = topOff,
                    accentHeight = accH,
                    strokeWidth = strokeW,
                    width = accentW,
                    ascent = body.ascent,
                    descent = topOff + accH + strokeW * 0.5f
                )
            }

            else -> {
                val accH = when (node.kind) {
                    AccentKind.BAR -> strokeW
                    AccentKind.DOT, AccentKind.DDOT, AccentKind.DDDOT -> fontSize * 0.14f
                    AccentKind.VEC -> fontSize * 0.20f
                    AccentKind.HAT, AccentKind.TILDE -> fontSize * 0.18f
                    AccentKind.OVERBRACE -> fontSize * 0.24f
                    else -> fontSize * 0.16f
                }
                val topOff = -body.ascent - gap - accH
                MathBox.AccentBox(
                    kind = node.kind,
                    body = MathPlacedBox(x = bodyX, baselineYOffset = 0f, box = body),
                    accentLeftX = 0f,
                    accentWidth = accentW,
                    accentTopOffset = topOff,
                    accentHeight = accH,
                    strokeWidth = strokeW,
                    width = accentW,
                    ascent = -topOff + strokeW * 0.5f,
                    descent = body.descent
                )
            }
        }
    }

    private fun layoutMatrix(
        node: MathNode.Matrix,
        fontSize: Float,
        minFontSize: Float,
        isDisplay: Boolean,
        scriptLevel: Int,
        depth: Int,
        measurer: MathTextMeasurer
    ): MathBox {
        if (node.rows.isEmpty()) return MathBox.Empty()
        val rowCount = node.rows.size
        val colCount = node.rows.maxOfOrNull { it.size } ?: 0
        if (colCount == 0) return MathBox.Empty()

        val cellDisplay = node.kind == MatrixKind.ALIGNED || node.kind == MatrixKind.GATHERED
        val cellSize = if (node.kind == MatrixKind.CASES && !isDisplay) {
            (fontSize * 0.90f).coerceAtLeast(minFontSize)
        } else {
            fontSize
        }

        val grid = Array(rowCount) { r ->
            val row = node.rows[r]
            Array(colCount) { c ->
                val cellNode = row.getOrNull(c)
                if (cellNode != null) {
                    val implicitLead = node.kind == MatrixKind.ALIGNED && c % 2 == 1
                    layoutNode(cellNode, cellSize, minFontSize, cellDisplay, scriptLevel, depth, measurer, implicitLead)
                } else {
                    MathBox.Empty()
                }
            }
        }

        val colWidths = FloatArray(colCount)
        val rowAscents = FloatArray(rowCount) { fontSize * 0.72f }
        val rowDescents = FloatArray(rowCount) { fontSize * 0.22f }
        for (r in 0 until rowCount) {
            for (c in 0 until colCount) {
                val box = grid[r][c]
                if (box.width > colWidths[c]) colWidths[c] = box.width
                if (box.ascent > rowAscents[r]) rowAscents[r] = box.ascent
                if (box.descent > rowDescents[r]) rowDescents[r] = box.descent
            }
        }

        val rowGap = when (node.kind) {
            MatrixKind.ALIGNED, MatrixKind.GATHERED, MatrixKind.CASES -> fontSize * 0.42f
            else -> fontSize * 0.34f
        }
        val totalHeight = (0 until rowCount).sumOf { (rowAscents[it] + rowDescents[it]).toDouble() }.toFloat() +
            rowGap * (rowCount - 1).coerceAtLeast(0)

        val axisY = fontSize * AXIS_RATIO
        val topY = -axisY - totalHeight / 2f

        val colX = FloatArray(colCount)
        var xCursor = 0f
        for (c in 0 until colCount) {
            colX[c] = xCursor
            val gapAfter = if (c == colCount - 1) {
                0f
            } else {
                when (node.kind) {
                    MatrixKind.ALIGNED -> if (c % 2 == 0) 0f else fontSize * 1.4f
                    MatrixKind.CASES -> fontSize * 1.1f
                    else -> fontSize * 0.85f
                }
            }
            xCursor += colWidths[c] + gapAfter
        }

        val children = ArrayList<MathPlacedBox>(rowCount * colCount)
        var yCursor = topY
        for (r in 0 until rowCount) {
            val rowBaseline = yCursor + rowAscents[r]
            for (c in 0 until colCount) {
                val cell = grid[r][c]
                val cellX = when (node.kind) {
                    MatrixKind.CASES -> colX[c]
                    MatrixKind.ALIGNED -> if (c % 2 == 0) colX[c] + (colWidths[c] - cell.width) else colX[c]
                    else -> colX[c] + (colWidths[c] - cell.width) / 2f
                }
                children.add(MathPlacedBox(x = cellX, baselineYOffset = rowBaseline, box = cell))
            }
            yCursor += rowAscents[r] + rowDescents[r] + rowGap
        }

        val gridAscent = max(0f, -topY)
        val gridDescent = max(0f, topY + totalHeight)
        val gridBox = MathBox.Group(
            children = children,
            width = xCursor,
            ascent = gridAscent,
            descent = gridDescent
        )

        val (leftDelim, rightDelim) = when (node.kind) {
            MatrixKind.PLAIN, MatrixKind.ALIGNED, MatrixKind.GATHERED -> "" to ""
            MatrixKind.PAREN -> "(" to ")"
            MatrixKind.BRACKET -> "[" to "]"
            MatrixKind.BRACE -> "{" to "}"
            MatrixKind.PIPE -> "|" to "|"
            MatrixKind.DOUBLE_PIPE -> "‖" to "‖"
            MatrixKind.CASES -> "{" to ""
        }
        return if (leftDelim.isEmpty() && rightDelim.isEmpty()) {
            gridBox
        } else {
            wrapWithDelimiters(leftDelim, rightDelim, gridBox, fontSize, measurer)
        }
    }
}
