package app.linum.android

import android.animation.ValueAnimator
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import app.linum.core.designsystem.LinumTokens

/**
 * Coordinates interruptible, simultaneous `130 ms` `FastOutSlowInInterpolator` cross-fades between
 * the overlapping Reading and Editing surfaces inside `documentSurfaceContainer`.
 *
 * Guarantees:
 * - Incoming surface content and scroll anchors are prepared via `onPrepareIncoming` strictly
 *   BEFORE `withLayer()` GPU layer rasterization and the `130 ms` animation clock begin.
 * - Departing surfaces are immediately blocked from keyboard focus and TalkBack traversal during
 *   fade-out, with monotonic epoch protection against rapid-toggle stale end-actions.
 * - Accessibility pane titles announce mode changes right when the incoming surface reveals.
 */
internal class SurfaceCrossFadeController(private val readerSurface: ViewGroup, private val editorSurface: ViewGroup) {

    private val interpolator = FastOutSlowInInterpolator()
    private var transitionEpoch: Long = 0L

    /**
     * Immediately switches surfaces without animation, cancelling any running cross-fade.
     */
    fun revealImmediate(
        showView: ViewGroup,
        hideView: ViewGroup,
        paneTitle: CharSequence? = null,
        onPrepareIncoming: () -> Unit = {}
    ) {
        transitionEpoch += 1L
        cancelAnimators()
        resetLayerIfNeeded(showView)
        resetLayerIfNeeded(hideView)

        hideView.isVisible = false
        hideView.alpha = 1f
        hideView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        hideView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        ViewCompat.setAccessibilityPaneTitle(hideView, null)

        showView.isVisible = true
        showView.alpha = 1f
        showView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        showView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        showView.bringToFront()
        onPrepareIncoming()
        if (paneTitle != null) {
            ViewCompat.setAccessibilityPaneTitle(showView, paneTitle)
        }
    }

    /**
     * Keeps [visibleView] stably shown (with descendant focus blocked) and immediately hides any
     * still-fading [hiddenView] while an async off-main parse prepares the next reveal.
     */
    fun holdVisibleWhilePendingReveal(visibleView: ViewGroup, hiddenView: ViewGroup) {
        transitionEpoch += 1L
        cancelAnimators()
        resetLayerIfNeeded(visibleView)
        resetLayerIfNeeded(hiddenView)

        hiddenView.isVisible = false
        hiddenView.alpha = 1f
        hiddenView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        hiddenView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        ViewCompat.setAccessibilityPaneTitle(hiddenView, null)

        visibleView.isVisible = true
        visibleView.alpha = 1f
        visibleView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        visibleView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    /**
     * Reveals [showView] and hides [hideView] using a simultaneous `130 ms`
     * `FastOutSlowInInterpolator` cross-fade when [animate] and system animators are enabled.
     *
     * Runs [onPrepareIncoming] synchronously after making [showView] visible and BEFORE starting
     * `withLayer()` animators so frame 1 rasterizes fresh, accurately anchored content.
     */
    fun crossFade(
        showView: ViewGroup,
        hideView: ViewGroup,
        animate: Boolean,
        paneTitle: CharSequence? = null,
        onPrepareIncoming: () -> Unit = {}
    ) {
        val shouldAnimate = ModeSwitchPlanner.shouldAnimateTransition(
            requestedAnimate = animate,
            animatorsEnabled = ValueAnimator.areAnimatorsEnabled()
        )
        val hideWasVisible = hideView.isVisible
        val showStartAlpha = if (showView.isVisible) showView.alpha.coerceIn(0f, 1f) else 0f
        val hideStartAlpha = if (hideWasVisible) hideView.alpha.coerceIn(0f, 1f) else 0f

        if (!shouldAnimate || (!hideWasVisible && showView.isVisible && showStartAlpha >= 1f)) {
            revealImmediate(
                showView = showView,
                hideView = hideView,
                paneTitle = paneTitle,
                onPrepareIncoming = onPrepareIncoming
            )
            return
        }

        val token = ++transitionEpoch
        cancelAnimators()

        showView.isVisible = true
        showView.alpha = showStartAlpha
        showView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        showView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        showView.bringToFront()

        val shouldAnimateHide = hideWasVisible && hideStartAlpha > 0f
        if (shouldAnimateHide) {
            hideView.isVisible = true
            hideView.alpha = hideStartAlpha
            hideView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            hideView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            ViewCompat.setAccessibilityPaneTitle(hideView, null)
        } else {
            hideView.isVisible = false
            hideView.alpha = 1f
            hideView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            hideView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            ViewCompat.setAccessibilityPaneTitle(hideView, null)
        }

        // Prepare incoming content & ScrollAnchor synchronously BEFORE GPU layer capture & clock start.
        onPrepareIncoming()
        if (paneTitle != null) {
            ViewCompat.setAccessibilityPaneTitle(showView, paneTitle)
        }

        val durationMs = ModeSwitchPlanner.computeCrossFadeDurationMs(
            baseDurationMs = LinumTokens.MODE_SWITCH_DURATION_MS,
            incomingStartAlpha = showStartAlpha
        )

        showView.animate()
            .alpha(1f)
            .setDuration(durationMs)
            .setInterpolator(interpolator)
            .withLayer()
            .withEndAction {
                if (transitionEpoch == token) {
                    showView.alpha = 1f
                }
            }
            .start()

        if (shouldAnimateHide) {
            hideView.animate()
                .alpha(0f)
                .setDuration(durationMs)
                .setInterpolator(interpolator)
                .withLayer()
                .withEndAction {
                    if (transitionEpoch == token) {
                        hideView.isVisible = false
                        hideView.alpha = 1f
                        hideView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
                        hideView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    }
                }
                .start()
        }
    }

    /**
     * Cancels any running surface animators and restores clean resting visual and focus states.
     */
    fun cancel() {
        transitionEpoch += 1L
        cancelAnimators()
        resetSurfaceState(readerSurface)
        resetSurfaceState(editorSurface)
    }

    private fun cancelAnimators() {
        readerSurface.animate().cancel()
        editorSurface.animate().cancel()
    }

    private fun resetSurfaceState(surface: ViewGroup) {
        resetLayerIfNeeded(surface)
        surface.alpha = 1f
        surface.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        surface.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun resetLayerIfNeeded(view: View) {
        if (view.layerType != View.LAYER_TYPE_NONE) {
            view.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }
}
