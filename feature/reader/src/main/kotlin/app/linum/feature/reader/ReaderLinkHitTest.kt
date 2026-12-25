package app.linum.feature.reader

import android.text.Layout
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle

/**
 * Shared, glyph-accurate inline link hit-testing helper for `StaticLayout`-backed Canvas views.
 *
 * Enforces horizontal line bounds (`getLineLeft..getLineRight`) so centered/right-aligned
 * whitespace never triggers links, and maps Android's nearest-caret offset back to the actual
 * tapped glyph index so the trailing half of the final character in short links remains tappable.
 */
internal object ReaderLinkHitTest {

    fun findLinkInLayout(layout: Layout, relX: Float, relY: Float, spans: List<InlineSpan>): String? {
        if (spans.isEmpty() || layout.lineCount == 0) return null
        if (relY < 0f || relY >= layout.height) return null

        val line = layout.getLineForVertical(relY.toInt()).coerceIn(0, layout.lineCount - 1)
        if (relX < layout.getLineLeft(line) || relX > layout.getLineRight(line)) return null

        val lineStart = layout.getLineStart(line)
        val lineEnd = layout.getLineEnd(line)
        val textLength = layout.text.length
        val caret = layout.getOffsetForHorizontal(line, relX)

        val tapPrecedesCaret = if (caret >= lineEnd || caret >= textLength) {
            true
        } else {
            val caretX = layout.getPrimaryHorizontal(caret)
            val isRtl = layout.isRtlCharAt(caret)
            if (isRtl) relX > caretX else relX < caretX
        }

        val charIndex = resolveGlyphIndex(
            caretOffset = caret,
            tapPrecedesCaret = tapPrecedesCaret,
            lineStart = lineStart,
            lineEnd = lineEnd,
            textLength = textLength
        )
        return findLinkTargetAtChar(charIndex, spans)
    }

    /**
     * Pure JVM-testable caret-to-glyph index conversion.
     */
    internal fun resolveGlyphIndex(
        caretOffset: Int,
        tapPrecedesCaret: Boolean,
        lineStart: Int,
        lineEnd: Int,
        textLength: Int
    ): Int {
        if (textLength <= 0 || lineStart >= lineEnd) return -1
        val clampedEnd = lineEnd.coerceAtMost(textLength)
        val candidate = if (caretOffset >= clampedEnd || (tapPrecedesCaret && caretOffset > lineStart)) {
            caretOffset - 1
        } else {
            caretOffset
        }
        return if (candidate in lineStart until clampedEnd) candidate else -1
    }

    /**
     * Pure JVM-testable span lookup skipping any malformed `LINK` span with a `null` target.
     */
    internal fun findLinkTargetAtChar(charIndex: Int, spans: List<InlineSpan>): String? {
        if (charIndex < 0) return null
        for (span in spans) {
            val target = span.linkTarget
            if (span.style == InlineStyle.LINK && target != null && charIndex in span.startUtf16 until span.endUtf16) {
                return target
            }
        }
        return null
    }
}
