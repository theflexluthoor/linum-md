package app.linum.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchZoomStateMachineTest {

    @Test
    fun handlesNonStickyStartMagneticDefaultSnapAndInstantBoundReversal() {
        val sm = PinchZoomStateMachine()

        // Starting at 100%: zooming away must not stick to 100%.
        sm.onGestureStart(ZoomState(1.0f))
        assertTrue(sm.isActive)
        val tinyZoomIn = sm.onScaleFactor(1.02f)
        assertEquals(1.02f, tinyZoomIn.targetZoom.clampedScale, 0.001f)
        assertEquals(1.02f, tinyZoomIn.visualScaleRatio, 0.001f)
        assertFalse(tinyZoomIn.triggerHaptic)

        // Zooming past MAX_SCALE clamps immediately and triggers a one-shot boundary haptic.
        sm.onScaleFactor(1.8f)
        val hitMax = sm.onScaleFactor(1.5f)
        assertEquals(ZoomState.MAX_SCALE, hitMax.targetZoom.clampedScale, 0.001f)
        assertTrue(hitMax.triggerHaptic)

        // Continuing past MAX_SCALE must not spam haptics.
        val stillMax = sm.onScaleFactor(1.2f)
        assertEquals(ZoomState.MAX_SCALE, stillMax.targetZoom.clampedScale, 0.001f)
        assertFalse(stillMax.triggerHaptic)

        // Reversing immediately reduces scale with zero dead-travel.
        val reversed = sm.onScaleFactor(0.90f)
        assertEquals(ZoomState.MAX_SCALE * 0.90f, reversed.targetZoom.clampedScale, 0.001f)
        assertFalse(reversed.triggerHaptic)

        // Pinching back near 100% magnetically snaps cleanly with one-shot haptic.
        val snapFrame = sm.onScaleFactor(1.01f / reversed.targetZoom.clampedScale)
        assertEquals(ZoomState.DEFAULT_SCALE, snapFrame.targetZoom.clampedScale, 0.001f)
        assertTrue(snapFrame.triggerHaptic)

        // Staying inside the snap window (including hysteresis exit band) avoids haptic chatter.
        val insideSnap = sm.onScaleFactor(0.995f)
        assertEquals(ZoomState.DEFAULT_SCALE, insideSnap.targetZoom.clampedScale, 0.001f)
        assertFalse(insideSnap.triggerHaptic)

        val jitterFrame = sm.onScaleFactor(1.028f / 1.00495f)
        assertEquals(ZoomState.DEFAULT_SCALE, jitterFrame.targetZoom.clampedScale, 0.001f)
        assertFalse(jitterFrame.triggerHaptic)

        // Exiting beyond DEFAULT_SNAP_EXIT_WINDOW releases the magnetic snap cleanly.
        val exitedSnap = sm.onScaleFactor(1.06f)
        assertTrue(exitedSnap.targetZoom.clampedScale > 1.05f)
        assertFalse(exitedSnap.triggerHaptic)

        // Non-finite and non-positive factors are ignored safely.
        val ignoredNan = sm.onScaleFactor(Float.NaN)
        assertEquals(exitedSnap.targetZoom.clampedScale, ignoredNan.targetZoom.clampedScale, 0.0001f)
        val ignoredNeg = sm.onScaleFactor(-0.5f)
        assertEquals(exitedSnap.targetZoom.clampedScale, ignoredNeg.targetZoom.clampedScale, 0.0001f)

        val finalZoom = sm.onGestureEnd()
        assertFalse(sm.isActive)
        assertEquals(exitedSnap.targetZoom.clampedScale, finalZoom.clampedScale, 0.0001f)

        // Calling onScaleFactor when inactive is a safe no-op.
        assertFalse(sm.onScaleFactor(1.5f).triggerHaptic)

        // Starting AT MIN_SCALE: continuing below MIN does not spam haptic; reversing & returning triggers once.
        sm.onGestureStart(ZoomState(ZoomState.MIN_SCALE))
        assertFalse(sm.onScaleFactor(0.8f).triggerHaptic)
        val movedUp = sm.onScaleFactor(1.2f)
        assertTrue(movedUp.targetZoom.clampedScale > ZoomState.MIN_SCALE)
        assertFalse(movedUp.triggerHaptic)
        val backToMin = sm.onScaleFactor(0.7f)
        assertEquals(ZoomState.MIN_SCALE, backToMin.targetZoom.clampedScale, 0.001f)
        assertTrue(backToMin.triggerHaptic)
        sm.onGestureEnd()
    }

    @Test
    fun gestureCancelRestoresStartScaleAndShouldCommitFiltersTinyJitter() {
        val sm = PinchZoomStateMachine()
        sm.onGestureStart(ZoomState(1.25f))
        assertEquals(1.25f, sm.onScaleFactor(Float.POSITIVE_INFINITY).targetZoom.clampedScale, 0.0001f)
        assertEquals(1.25f, sm.onScaleFactor(0f).targetZoom.clampedScale, 0.0001f)
        // Extreme single-frame spike (10x) clamps to MAX_FRAME_FACTOR then MAX_SCALE.
        assertEquals(ZoomState.MAX_SCALE, sm.onScaleFactor(10.0f).targetZoom.clampedScale, 0.0001f)
        val cancelled = sm.onGestureCancel()
        assertFalse(sm.isActive)
        assertEquals(1.25f, cancelled.clampedScale, 0.0001f)

        assertFalse(PinchZoomStateMachine.shouldCommitReflow(ZoomState(1.00f), ZoomState(1.002f)))
        assertTrue(PinchZoomStateMachine.shouldCommitReflow(ZoomState(1.00f), ZoomState(1.01f)))
        // Delta < 0.005 yet rounds to a different displayed percent (100% -> 101%) must commit.
        assertTrue(PinchZoomStateMachine.shouldCommitReflow(ZoomState(1.004f), ZoomState(1.006f)))
    }
}
