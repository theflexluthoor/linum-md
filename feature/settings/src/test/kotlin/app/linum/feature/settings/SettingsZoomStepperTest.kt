package app.linum.feature.settings

import app.linum.core.model.ZoomState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsZoomStepperTest {

    @Test
    fun stepsInCleanFivePercentIncrementsAndClampsBounds() {
        assertTrue(SettingsZoomStepper.isDefault(ZoomState(1.00f)))
        assertTrue(SettingsZoomStepper.canStepUp(ZoomState(1.00f)))
        assertTrue(SettingsZoomStepper.canStepDown(ZoomState(1.00f)))

        assertEquals(105, SettingsZoomStepper.stepUp(ZoomState(1.00f)).toPercent())
        assertEquals(95, SettingsZoomStepper.stepDown(ZoomState(1.00f)).toPercent())

        // Non-multiple pinch scales snap cleanly to the next/previous 5% increment.
        assertEquals(115, SettingsZoomStepper.stepUp(ZoomState(1.13f)).toPercent())
        assertEquals(110, SettingsZoomStepper.stepDown(ZoomState(1.13f)).toPercent())

        // Clamped strictly at 70% and 220%.
        assertFalse(SettingsZoomStepper.canStepDown(ZoomState(ZoomState.MIN_SCALE)))
        assertEquals(70, SettingsZoomStepper.stepDown(ZoomState(ZoomState.MIN_SCALE)).toPercent())

        assertFalse(SettingsZoomStepper.canStepUp(ZoomState(ZoomState.MAX_SCALE)))
        assertEquals(220, SettingsZoomStepper.stepUp(ZoomState(ZoomState.MAX_SCALE)).toPercent())
    }
}
