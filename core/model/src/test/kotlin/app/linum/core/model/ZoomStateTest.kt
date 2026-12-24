package app.linum.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomStateTest {

    @Test
    fun clampsScaleWithinSafeTypographyBounds() {
        assertEquals(ZoomState.MIN_SCALE, ZoomState(0.10f).clampedScale, 0.0001f)
        assertEquals(ZoomState.MAX_SCALE, ZoomState(5.00f).clampedScale, 0.0001f)
        assertEquals(125, ZoomState(1.25f).toPercent())
    }

    @Test
    fun multiplierRespectsUpperAndLowerBounds() {
        val zoomed = ZoomState(1.50f).withMultiplier(2.0f)
        assertEquals(ZoomState.MAX_SCALE, zoomed.clampedScale, 0.0001f)
    }

    @Test
    fun nonFiniteScaleAndMultiplierFallBackSafely() {
        assertEquals(ZoomState.DEFAULT_SCALE, ZoomState(Float.NaN).clampedScale, 0.0001f)
        assertEquals(100, ZoomState(Float.NaN).toPercent())
        assertEquals(ZoomState.DEFAULT_SCALE, ZoomState(Float.POSITIVE_INFINITY).clampedScale, 0.0001f)
        assertEquals(ZoomState.DEFAULT_SCALE, ZoomState(Float.NEGATIVE_INFINITY).clampedScale, 0.0001f)

        val base = ZoomState(1.20f)
        assertEquals(base.clampedScale, base.withMultiplier(Float.NaN).clampedScale, 0.0001f)
        assertEquals(base.clampedScale, base.withMultiplier(-1.0f).clampedScale, 0.0001f)
    }
}
