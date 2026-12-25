package app.linum.feature.reader

import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import kotlin.math.floor

/**
 * Pure, bijective mapping between a rendered [RenderBlock]'s vertical viewport fraction and
 * source-level [ScrollAnchor] `(lineIndex, lineProgressFraction)`.
 *
 * Preserves `ScrollAnchor`'s intra-line progress contract so anchors captured in Reading mode
 * round-trip accurately across zoom reflows, rotation, and Reading <-> Editing switches.
 */
internal object ReaderScrollMath {

    /**
     * Encodes how far into [block] the viewport top sits (`0f..1f`) as a source [ScrollAnchor].
     */
    fun encodeAnchor(block: RenderBlock, blockHiddenFraction: Float): ScrollAnchor {
        val clamped = blockHiddenFraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val lineCount = (block.endLine - block.startLine + 1).coerceAtLeast(1)
        val exactOffset = clamped * lineCount.toFloat()
        val lineDelta = floor(exactOffset).toInt().coerceIn(0, lineCount - 1)
        val intraLine = (exactOffset - lineDelta.toFloat()).coerceIn(0f, 1f)
        return ScrollAnchor(
            lineIndex = (block.startLine + lineDelta).coerceAtLeast(0),
            lineProgressFraction = intraLine
        )
    }

    /**
     * Decodes a source [ScrollAnchor] back into the vertical fraction (`0f..1f`) inside [block].
     */
    fun decodeBlockFraction(block: RenderBlock, anchor: ScrollAnchor): Float {
        if (anchor.lineIndex < block.startLine) return 0f
        if (anchor.lineIndex > block.endLine) return 1f
        val lineCount = (block.endLine - block.startLine + 1).coerceAtLeast(1)
        val intraLine = anchor.lineProgressFraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val offsetInBlock = (anchor.lineIndex - block.startLine).toFloat() + intraLine
        return (offsetInBlock / lineCount.toFloat()).coerceIn(0f, 1f)
    }
}
