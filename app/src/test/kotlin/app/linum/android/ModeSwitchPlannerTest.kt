package app.linum.android

import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.ScrollAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeSwitchPlannerTest {

    @Test
    fun reusesCachedReaderBlocksOnlyWhenRevisionZoomAndSearchStateMatch() {
        // Cold open (lastRenderedReaderRevision == -1) always parses.
        assertEquals(
            ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL,
            ModeSwitchPlanner.planSwitchToRead(
                editRevision = 0L,
                lastRenderedReaderRevision = -1L,
                zoomLoaded = true,
                hasPendingSearchRestore = false
            )
        )

        // Matching revision after clean READ -> EDIT -> READ reuses cached blocks in < 1 ms.
        assertEquals(
            ReaderSwitchAction.REUSE_CACHED_BLOCKS,
            ModeSwitchPlanner.planSwitchToRead(
                editRevision = 3L,
                lastRenderedReaderRevision = 3L,
                zoomLoaded = true,
                hasPendingSearchRestore = false
            )
        )

        // Any edit invalidates cache and triggers off-main parse before reveal.
        assertEquals(
            ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL,
            ModeSwitchPlanner.planSwitchToRead(
                editRevision = 4L,
                lastRenderedReaderRevision = 3L,
                zoomLoaded = true,
                hasPendingSearchRestore = false
            )
        )

        // Pending cold-start zoom load or search restoration still takes async path.
        assertEquals(
            ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL,
            ModeSwitchPlanner.planSwitchToRead(
                editRevision = 0L,
                lastRenderedReaderRevision = 0L,
                zoomLoaded = false,
                hasPendingSearchRestore = false
            )
        )
        assertEquals(
            ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL,
            ModeSwitchPlanner.planSwitchToRead(
                editRevision = 0L,
                lastRenderedReaderRevision = 0L,
                zoomLoaded = true,
                hasPendingSearchRestore = true
            )
        )

        // Negative sentinel revisions never match as a valid cache hit.
        assertEquals(
            ReaderSwitchAction.PARSE_ASYNC_THEN_REVEAL,
            ModeSwitchPlanner.planSwitchToRead(
                editRevision = -1L,
                lastRenderedReaderRevision = -1L,
                zoomLoaded = true,
                hasPendingSearchRestore = false
            )
        )
    }

    @Test
    fun capturesReaderAnchorOnlyWhenVisibleRevisionMatchesAndNotParsing() {
        assertTrue(
            ModeSwitchPlanner.canCaptureReaderAnchor(
                readerSurfaceVisible = true,
                editRevision = 2L,
                lastRenderedReaderRevision = 2L,
                isReaderParseInFlight = false
            )
        )
        assertFalse(
            ModeSwitchPlanner.canCaptureReaderAnchor(
                readerSurfaceVisible = false,
                editRevision = 2L,
                lastRenderedReaderRevision = 2L,
                isReaderParseInFlight = false
            )
        )
        assertFalse(
            ModeSwitchPlanner.canCaptureReaderAnchor(
                readerSurfaceVisible = true,
                editRevision = 3L,
                lastRenderedReaderRevision = 2L,
                isReaderParseInFlight = false
            )
        )
        assertFalse(
            ModeSwitchPlanner.canCaptureReaderAnchor(
                readerSurfaceVisible = true,
                editRevision = 2L,
                lastRenderedReaderRevision = 2L,
                isReaderParseInFlight = true
            )
        )
        assertFalse(
            ModeSwitchPlanner.canCaptureReaderAnchor(
                readerSurfaceVisible = true,
                editRevision = -1L,
                lastRenderedReaderRevision = -1L,
                isReaderParseInFlight = false
            )
        )
    }

    @Test
    fun plansLazyEditorBindingAndPreservesFallbackAnchorsSafely() {
        assertEquals(EditorSwitchAction.BIND_AND_REVEAL, ModeSwitchPlanner.planSwitchToEdit(editorBound = false))
        assertEquals(
            EditorSwitchAction.SCROLL_EXISTING_AND_REVEAL,
            ModeSwitchPlanner.planSwitchToEdit(editorBound = true)
        )

        val fallback = ScrollAnchor(lineIndex = 120, lineProgressFraction = 0.4f)
        val captured = ScrollAnchor(lineIndex = 240, lineProgressFraction = 0.15f)
        assertEquals(captured, ModeSwitchPlanner.resolveAnchorForSwitch(captured, fallback))
        assertEquals(fallback, ModeSwitchPlanner.resolveAnchorForSwitch(null, fallback))
    }

    @Test
    fun computesInterruptibleCrossFadeDurationAndHonorsSystemAnimatorPreference() {
        assertTrue(ModeSwitchPlanner.shouldAnimateTransition(requestedAnimate = true, animatorsEnabled = true))
        assertFalse(ModeSwitchPlanner.shouldAnimateTransition(requestedAnimate = true, animatorsEnabled = false))
        assertFalse(ModeSwitchPlanner.shouldAnimateTransition(requestedAnimate = false, animatorsEnabled = true))
        assertFalse(ModeSwitchPlanner.shouldAnimateTransition(requestedAnimate = false, animatorsEnabled = false))

        // Full fresh switch uses exact 130 ms token.
        assertEquals(
            LinumTokens.MODE_SWITCH_DURATION_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(LinumTokens.MODE_SWITCH_DURATION_MS, incomingStartAlpha = 0f)
        )

        // Mid-flight rapid reversal at alpha = 0.5 scales proportionally to 65 ms.
        assertEquals(
            65L,
            ModeSwitchPlanner.computeCrossFadeDurationMs(LinumTokens.MODE_SWITCH_DURATION_MS, incomingStartAlpha = 0.5f)
        )

        // Near-complete and >= 1.0 reversals clamp safely to MIN_INTERRUPTIBLE_FADE_MS (32 ms).
        assertEquals(
            ModeSwitchPlanner.MIN_INTERRUPTIBLE_FADE_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(
                LinumTokens.MODE_SWITCH_DURATION_MS,
                incomingStartAlpha = 0.99f
            )
        )
        assertEquals(
            ModeSwitchPlanner.MIN_INTERRUPTIBLE_FADE_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(LinumTokens.MODE_SWITCH_DURATION_MS, incomingStartAlpha = 1.0f)
        )
        assertEquals(
            ModeSwitchPlanner.MIN_INTERRUPTIBLE_FADE_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(LinumTokens.MODE_SWITCH_DURATION_MS, incomingStartAlpha = 1.5f)
        )

        // Out-of-range negative and non-finite inputs fall back cleanly.
        assertEquals(
            LinumTokens.MODE_SWITCH_DURATION_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(
                LinumTokens.MODE_SWITCH_DURATION_MS,
                incomingStartAlpha = -0.5f
            )
        )
        assertEquals(
            LinumTokens.MODE_SWITCH_DURATION_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(
                LinumTokens.MODE_SWITCH_DURATION_MS,
                incomingStartAlpha = Float.NaN
            )
        )
        assertEquals(
            LinumTokens.MODE_SWITCH_DURATION_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(
                LinumTokens.MODE_SWITCH_DURATION_MS,
                incomingStartAlpha = Float.POSITIVE_INFINITY
            )
        )
        assertEquals(
            LinumTokens.MODE_SWITCH_DURATION_MS,
            ModeSwitchPlanner.computeCrossFadeDurationMs(
                LinumTokens.MODE_SWITCH_DURATION_MS,
                incomingStartAlpha = Float.NEGATIVE_INFINITY
            )
        )

        // Zero, negative, and sub-floor base durations clamp safely without throwing.
        assertEquals(0L, ModeSwitchPlanner.computeCrossFadeDurationMs(baseDurationMs = 0L, incomingStartAlpha = 0.5f))
        assertEquals(0L, ModeSwitchPlanner.computeCrossFadeDurationMs(baseDurationMs = -10L, incomingStartAlpha = 0.5f))
        assertEquals(
            20L,
            ModeSwitchPlanner.computeCrossFadeDurationMs(baseDurationMs = 20L, incomingStartAlpha = 0.9f)
        )
    }
}
