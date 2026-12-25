package app.linum.feature.editor

import app.linum.core.model.ScrollAnchor
import kotlin.math.roundToInt

/**
 * Pure, bijective mapping between Android `Layout` vertical pixel coordinates of a wrapped logical
 * source line and Linum MD's source-level [ScrollAnchor], including focal-point preservation across
 * pinch-to-zoom reflows.
 */
internal object EditorScrollMath {

    /**
     * Captures the top-of-viewport [ScrollAnchor] for the topmost visible logical line.
     */
    fun captureAnchor(
        scrollY: Int,
        paddingTopPx: Int,
        logicalLineIndex: Int,
        logicalLineTopPx: Int,
        logicalLineBottomPx: Int
    ): ScrollAnchor = captureFocalAnchor(
        scrollY = scrollY,
        paddingTopPx = paddingTopPx,
        focalViewportYPx = 0f,
        logicalLineIndex = logicalLineIndex,
        logicalLineTopPx = logicalLineTopPx,
        logicalLineBottomPx = logicalLineBottomPx
    )

    /**
     * Captures the [ScrollAnchor] lying directly underneath [focalViewportYPx] (measured relative
     * to the top of the editor scroll viewport).
     */
    fun captureFocalAnchor(
        scrollY: Int,
        paddingTopPx: Int,
        focalViewportYPx: Float,
        logicalLineIndex: Int,
        logicalLineTopPx: Int,
        logicalLineBottomPx: Int
    ): ScrollAnchor {
        val safeFocalY = focalViewportYPx.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
        val focalContentY = (scrollY.toFloat() + safeFocalY - paddingTopPx.toFloat()).coerceAtLeast(0f)
        val lineHeight = (logicalLineBottomPx - logicalLineTopPx).coerceAtLeast(1)
        val fraction = ((focalContentY - logicalLineTopPx.toFloat()) / lineHeight.toFloat())
            .takeIf { it.isFinite() }
            ?.coerceIn(0f, 1f)
            ?: 0f
        return ScrollAnchor(
            lineIndex = logicalLineIndex.coerceAtLeast(0),
            lineProgressFraction = fraction
        )
    }

    /**
     * Computes the exact vertical `ScrollView.scrollY` that places [anchor] at [focalViewportYPx],
     * strictly clamped to `[0, maxScrollY]` so short documents never develop a blank void.
     */
    fun computeTargetScrollY(
        anchor: ScrollAnchor,
        paddingTopPx: Int,
        logicalLineTopPx: Int,
        logicalLineBottomPx: Int,
        maxScrollY: Int,
        focalViewportYPx: Float = 0f
    ): Int {
        val safeFraction = anchor.lineProgressFraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val safeFocalY = focalViewportYPx.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
        val lineHeight = (logicalLineBottomPx - logicalLineTopPx).coerceAtLeast(0)
        val anchorDocumentY = paddingTopPx.toFloat() +
            logicalLineTopPx.toFloat() +
            lineHeight.toFloat() * safeFraction
        val rawScrollY = (anchorDocumentY - safeFocalY).roundToInt()
        return rawScrollY.coerceIn(0, maxScrollY.coerceAtLeast(0))
    }

    /**
     * Determines whether switching from Reading into Editing mode should relocate the editor's
     * caret to the start of [anchorLine].
     *
     * If the user already had a caret within `[anchorLine, anchorLine + visibleLineSpan]`
     * (defaulting to [PRESERVE_CURSOR_WINDOW_LINES] before layout), the existing caret column is
     * preserved cleanly.
     */
    fun shouldRepositionCursorForAnchor(
        currentCursorLine: Int,
        anchorLine: Int,
        hasValidSelection: Boolean,
        visibleLineSpan: Int = PRESERVE_CURSOR_WINDOW_LINES
    ): Boolean {
        if (!hasValidSelection || currentCursorLine < 0) return true
        val safeAnchor = anchorLine.coerceAtLeast(0)
        val safeSpan = visibleLineSpan.coerceAtLeast(PRESERVE_CURSOR_WINDOW_LINES)
        val maxPreservedLine = (safeAnchor.toLong() + safeSpan.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        return currentCursorLine !in safeAnchor..maxPreservedLine
    }

    const val PRESERVE_CURSOR_WINDOW_LINES: Int = 8
}
