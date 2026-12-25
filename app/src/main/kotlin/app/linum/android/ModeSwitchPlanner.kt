package app.linum.android

import app.linum.core.model.ScrollAnchor
import kotlin.math.roundToLong

/**
 * Strategy selected when transitioning into Reading mode.
 */
internal enum class ReaderSwitchAction {
    /**
     * Rendered blocks and zoom already match the current document revision – skip JNI parsing and
     * adapter submission completely (`< 1 ms` preparation) and scroll directly to the anchor.
     */
    REUSE_CACHED_BLOCKS,

    /**
     * Parse blocks off the main thread from the shared Rust session first, then commit and reveal
     * on the exact anchor with zero stale-content flash.
     */
    PARSE_ASYNC_THEN_REVEAL
}

/**
 * Strategy selected when transitioning into Editing mode.
 */
internal enum class EditorSwitchAction {
    /**
     * First switch to Editing mode for this document: hydrate the editor lazily on the anchor.
     */
    BIND_AND_REVEAL,

    /**
     * Editor is already hydrated: scroll directly to the anchor and refresh visible syntax spans.
     */
    SCROLL_EXISTING_AND_REVEAL
}

/**
 * Pure, JVM-testable decision logic for instant **Reading <-> Editing** transitions, revision
 * caching, interruptible cross-fade timing, and accessibility motion preferences.
 */
internal object ModeSwitchPlanner {

    const val MIN_INTERRUPTIBLE_FADE_MS: Long = 32L

    /**
     * Decides whether switching to Reading mode can reuse already-rendered blocks in `< 1 ms` or
     * requires an off-main Rust parse first.
     */
    fun planSwitchToRead(
        editRevision: Long,
        lastRenderedReaderRevision: Long,
        zoomLoaded: Boolean,
        hasPendingSearchRestore: Boolean
    ): ReaderSwitchAction = if (lastRenderedReaderRevision >= 0L &&
        lastRenderedReaderRevision == editRevision &&
        zoomLoaded &&
        !hasPendingSearchRestore
    ) {
        ReaderSwitchAction.REUSE_CACHED_BLOCKS
    } else {
        ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL
    }

    /**
     * Decides whether switching to Editing mode needs lazy first-time hydration or can jump
     * straight to the anchored line in the already-bound editor.
     */
    fun planSwitchToEdit(editorBound: Boolean): EditorSwitchAction = if (editorBound) {
        EditorSwitchAction.SCROLL_EXISTING_AND_REVEAL
    } else {
        EditorSwitchAction.BIND_AND_REVEAL
    }

    /**
     * Resolves the anchor to hand off across a mode switch, preserving the latest known fallback
     * when the outgoing surface has not completed layout yet.
     */
    fun resolveAnchorForSwitch(capturedAnchor: ScrollAnchor?, fallbackAnchor: ScrollAnchor): ScrollAnchor =
        capturedAnchor ?: fallbackAnchor

    /**
     * Returns `true` only when the Reading surface is currently visible AND displaying rendered
     * blocks strictly matching [editRevision] without an in-flight parse replacing them.
     */
    fun canCaptureReaderAnchor(
        readerSurfaceVisible: Boolean,
        editRevision: Long,
        lastRenderedReaderRevision: Long,
        isReaderParseInFlight: Boolean
    ): Boolean = readerSurfaceVisible &&
        lastRenderedReaderRevision >= 0L &&
        lastRenderedReaderRevision == editRevision &&
        !isReaderParseInFlight

    /**
     * Honors Android's global "Remove animations" setting while keeping animated transitions crisp.
     */
    fun shouldAnimateTransition(requestedAnimate: Boolean, animatorsEnabled: Boolean): Boolean =
        requestedAnimate && animatorsEnabled

    /**
     * Computes a proportional cross-fade duration when reversing an already-running transition
     * mid-flight (for example, rapid double-taps on the Reading / Editing toggle pill).
     */
    fun computeCrossFadeDurationMs(baseDurationMs: Long, incomingStartAlpha: Float): Long {
        if (baseDurationMs <= 0L) return 0L
        val safeAlpha = incomingStartAlpha.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val remainingFraction = (1f - safeAlpha).coerceIn(0f, 1f)
        val scaled = (baseDurationMs.toFloat() * remainingFraction).roundToLong()
        val floor = minOf(MIN_INTERRUPTIBLE_FADE_MS, baseDurationMs)
        return scaled.coerceIn(floor, baseDurationMs)
    }
}
