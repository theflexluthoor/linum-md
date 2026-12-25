package app.linum.feature.reader

import app.linum.core.model.ZoomState
import kotlin.math.abs

/**
 * Snapshot emitted on each frame of an active two-finger pinch gesture.
 *
 * [visualScaleRatio] drives the GPU preview transform (`scaleX`/`scaleY`) relative to the
 * committed scale at gesture start, keeping frame times flat at 120 fps without per-frame
 * `StaticLayout` reflows.
 */
internal data class PinchFrame(val targetZoom: ZoomState, val visualScaleRatio: Float, val triggerHaptic: Boolean)

/**
 * Pure, JVM-testable state machine for Linum MD's two-finger pinch-to-zoom gesture.
 *
 * Enforces `[ZoomState.MIN_SCALE, ZoomState.MAX_SCALE]` clamping with zero dead-travel on reversal,
 * non-sticky magnetic snapping back to `100%` with hysteresis to prevent boundary chatter,
 * one-shot boundary haptics, and reflow dead-zone filtering.
 */
internal class ReaderPinchStateMachine {

    private enum class Boundary {
        NONE,
        MIN,
        MAX,
        DEFAULT_SNAP
    }

    var isActive: Boolean = false
        private set

    private var startScale: Float = ZoomState.DEFAULT_SCALE
    private var rawCumulativeScale: Float = ZoomState.DEFAULT_SCALE
    private var currentTargetScale: Float = ZoomState.DEFAULT_SCALE
    private var allowDefaultSnap: Boolean = false
    private var snappedToDefault: Boolean = false
    private var lastBoundary: Boundary = Boundary.NONE

    fun onGestureStart(committedZoom: ZoomState): PinchFrame {
        isActive = true
        startScale = committedZoom.clampedScale
        rawCumulativeScale = startScale
        currentTargetScale = startScale
        allowDefaultSnap = abs(startScale - ZoomState.DEFAULT_SCALE) >= SNAP_ENABLE_DISTANCE
        snappedToDefault = false
        lastBoundary = when {
            startScale <= ZoomState.MIN_SCALE + BOUNDARY_EPSILON -> Boundary.MIN
            startScale >= ZoomState.MAX_SCALE - BOUNDARY_EPSILON -> Boundary.MAX
            else -> Boundary.NONE
        }
        return PinchFrame(
            targetZoom = ZoomState(startScale),
            visualScaleRatio = 1.0f,
            triggerHaptic = false
        )
    }

    fun onScaleFactor(scaleFactor: Float): PinchFrame {
        if (!isActive || !scaleFactor.isFinite() || scaleFactor <= 0f) {
            return currentFrame(triggerHaptic = false)
        }
        val safeFactor = scaleFactor.coerceIn(MIN_FRAME_FACTOR, MAX_FRAME_FACTOR)
        // Clamp cumulative scale directly so reversing pinch direction at bounds reacts immediately.
        rawCumulativeScale = (rawCumulativeScale * safeFactor)
            .coerceIn(ZoomState.MIN_SCALE, ZoomState.MAX_SCALE)

        val distFromDefault = abs(rawCumulativeScale - ZoomState.DEFAULT_SCALE)
        if (!allowDefaultSnap && distFromDefault >= SNAP_ENABLE_DISTANCE) {
            allowDefaultSnap = true
        }

        // Enter/exit hysteresis prevents haptic chatter from finger micro-jitter right at the snap edge.
        snappedToDefault = if (snappedToDefault) {
            distFromDefault <= DEFAULT_SNAP_EXIT_WINDOW
        } else {
            allowDefaultSnap && distFromDefault <= DEFAULT_SNAP_ENTER_WINDOW
        }

        val effectiveScale = if (snappedToDefault) ZoomState.DEFAULT_SCALE else rawCumulativeScale

        val nextBoundary = when {
            snappedToDefault -> Boundary.DEFAULT_SNAP
            effectiveScale <= ZoomState.MIN_SCALE + BOUNDARY_EPSILON -> Boundary.MIN
            effectiveScale >= ZoomState.MAX_SCALE - BOUNDARY_EPSILON -> Boundary.MAX
            else -> Boundary.NONE
        }
        val triggerHaptic = nextBoundary != Boundary.NONE && nextBoundary != lastBoundary
        lastBoundary = nextBoundary
        currentTargetScale = effectiveScale

        return currentFrame(triggerHaptic = triggerHaptic)
    }

    fun onGestureEnd(): ZoomState {
        val result = ZoomState(currentTargetScale)
        isActive = false
        snappedToDefault = false
        return result
    }

    fun onGestureCancel(): ZoomState {
        isActive = false
        snappedToDefault = false
        currentTargetScale = startScale
        rawCumulativeScale = startScale
        return ZoomState(startScale)
    }

    private fun currentFrame(triggerHaptic: Boolean): PinchFrame {
        val ratio = (currentTargetScale / startScale).coerceIn(MIN_VISUAL_RATIO, MAX_VISUAL_RATIO)
        return PinchFrame(
            targetZoom = ZoomState(currentTargetScale),
            visualScaleRatio = ratio,
            triggerHaptic = triggerHaptic
        )
    }

    companion object {
        const val MIN_COMMIT_DELTA: Float = 0.005f
        const val DEFAULT_SNAP_ENTER_WINDOW: Float = 0.025f
        const val DEFAULT_SNAP_EXIT_WINDOW: Float = 0.032f
        const val SNAP_ENABLE_DISTANCE: Float = 0.04f
        const val BOUNDARY_EPSILON: Float = 0.001f
        const val MIN_FRAME_FACTOR: Float = 0.5f
        const val MAX_FRAME_FACTOR: Float = 2.0f
        const val MIN_VISUAL_RATIO: Float = ZoomState.MIN_SCALE / ZoomState.MAX_SCALE
        const val MAX_VISUAL_RATIO: Float = ZoomState.MAX_SCALE / ZoomState.MIN_SCALE

        fun shouldCommitReflow(committed: ZoomState, target: ZoomState): Boolean =
            abs(target.clampedScale - committed.clampedScale) >= MIN_COMMIT_DELTA ||
                target.toPercent() != committed.toPercent()
    }
}
