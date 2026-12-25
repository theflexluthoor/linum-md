package app.linum.feature.reader

import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure, bijective mapping between a rendered [RenderBlock]'s vertical viewport fraction and
 * source-level [ScrollAnchor] `(lineIndex, lineProgressFraction)`, including focal-point
 * anchoring across pinch-to-zoom typographic reflows.
 */
internal object ReaderScrollMath {

    /**
     * Encodes how far into [block] the anchor sits (`0f..1f`) as a source [ScrollAnchor].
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

    /**
     * Computes the fractional vertical position (`0f..1f`) inside a laid-out block child at [focalYPx].
     */
    fun captureFocalBlockFraction(childTopPx: Int, childHeightPx: Int, focalYPx: Float): Float {
        if (childHeightPx <= 0 || !focalYPx.isFinite()) return 0f
        return ((focalYPx - childTopPx.toFloat()) / childHeightPx.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Computes the `LinearLayoutManager.scrollToPositionWithOffset(blockIndex, offset)` offset so
     * that `blockFraction` of the reflowed block lands directly at [focalYPx].
     *
     * When [focalYPx] equals [paddingTopPx], reduces cleanly to top-of-viewport anchoring.
     * Clamps block `0` so no artificial void is introduced above the start of the document.
     */
    fun computeFocalLayoutOffsetPx(
        blockIndex: Int,
        childHeightPx: Int,
        blockFraction: Float,
        focalYPx: Float,
        paddingTopPx: Int
    ): Int {
        val safeFraction = blockFraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val safeFocalY = focalYPx.takeIf { it.isFinite() } ?: paddingTopPx.toFloat()
        val safeHeight = childHeightPx.coerceAtLeast(0)
        val rawOffset = (safeFocalY - paddingTopPx.toFloat() - safeHeight * safeFraction).roundToInt()
        return if (blockIndex == 0) rawOffset.coerceAtMost(0) else rawOffset
    }
}
