package app.linum.feature.editor

import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.ZoomState

/**
 * Pure, JVM-testable typographic metrics and layout constants for Linum MD's Editing surface.
 *
 * Follows `docs/DESIGN_SYSTEM.md`: 16 sp base body, 1.45x editing line rhythm, and centered
 * 680 dp max editorial measure with 20 dp minimum phone margins.
 */
object EditorTypography {
    const val MAX_MEASURE_DP: Float = 680f
    const val HORIZONTAL_MARGIN_DP: Float = 20f
    const val TOP_PADDING_DP: Float = 20f
    const val BOTTOM_PADDING_DP: Float = 140f

    /**
     * Returns the scaled editor text size in `sp` for the given [zoom].
     */
    fun textSizeSp(zoom: ZoomState): Float = LinumTokens.BASE_BODY_TEXT_SP * zoom.clampedScale

    /**
     * Computes symmetric horizontal padding in pixels to center the editorial column (capped at
     * [maxMeasureDp]) on wide screens while preserving comfortable 20 dp phone margins.
     */
    fun computeHorizontalPaddingPx(viewportWidthPx: Int, density: Float, maxMeasureDp: Float = MAX_MEASURE_DP): Int {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val safeMeasure = maxMeasureDp.takeIf { it.isFinite() && it > 0f } ?: MAX_MEASURE_DP
        val minMarginPx = (HORIZONTAL_MARGIN_DP * safeDensity + 0.5f).toInt().coerceAtLeast(0)
        val maxMeasurePx = (safeMeasure * safeDensity + 0.5f).toInt().coerceAtLeast(1)
        if (viewportWidthPx <= 0) return minMarginPx
        return ((viewportWidthPx - maxMeasurePx) / 2).coerceAtLeast(minMarginPx)
    }
}
