package app.linum.feature.reader

import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.PinchZoomStateMachine
import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.SearchMatch
import app.linum.core.model.TocEntry
import app.linum.core.model.ZoomState
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderCoreLogicTest {

    @Test
    fun safeLinkPolicyStrictlyAllowlistsWebEmailAndAnchorsAndBlocksDangerousTargets() {
        assertEquals(
            SafeLinkAction.ExternalWeb("https://linum.app/docs"),
            SafeLinkPolicy.classify("  https://linum.app/docs  ")
        )
        assertEquals(
            SafeLinkAction.ExternalWeb("http://example.org:8080/path?q=1#top"),
            SafeLinkPolicy.classify("HTTP://example.org:8080/path?q=1#top")
        )
        assertEquals(
            SafeLinkAction.ExternalWeb("https://пример.рф/доки"),
            SafeLinkPolicy.classify("https://пример.рф/доки")
        )
        assertEquals(
            SafeLinkAction.ExternalWeb("http://[::1]:8080/health"),
            SafeLinkPolicy.classify("http://[::1]:8080/health")
        )
        assertEquals(
            SafeLinkAction.Email("mailto:dev@linum.app"),
            SafeLinkPolicy.classify("mailto:dev@linum.app")
        )
        assertEquals(
            SafeLinkAction.Email("mailto:dev@linum.app?subject=Hello%20World"),
            SafeLinkPolicy.classify("MAILTO:dev@linum.app?subject=Hello%20World")
        )
        assertEquals(
            SafeLinkAction.HeadingAnchor("getting-started"),
            SafeLinkPolicy.classify("#getting-started")
        )

        val blockedTargets = listOf(
            "",
            "   ",
            "#",
            "docs/relative.md",
            "/etc/passwd",
            "javascript:alert(1)",
            "JAVASCRIPT:void(0)",
            "intent://scan/#Intent;end",
            "file:///etc/passwd",
            "content://com.android.providers/secret",
            "data:text/html,<script>",
            "tel:+123456789",
            "https://",
            "https:///no-host",
            "https://?query=only",
            "https://#hash-only",
            "https://:80",
            "https://.",
            "https://..",
            "https://example..com",
            "https://example.org:0",
            "https://example.org:99999",
            "https://example.org:abc",
            "https://trusted.com@evil.com",
            "https://@evil.com",
            "https://evil.com\\@trusted.com",
            "https://example.org\\badpath",
            "https://a b.com",
            "https://example.org/\nnewline",
            "https://example.org/%00null",
            "https://example.org/%0d%0a",
            "https://example.org/%7fdel",
            "http://[::1",
            "mailto:invalid",
            "mailto:a@@b.com",
            "mailto:a @b.com",
            "mailto:a@.com",
            "mailto:a@b..com",
            "mailto:dev@linum.app?subject=hi%0d%0aBcc:evil@x.com",
            "mailto:dev@linum.app?subject=hi%00"
        )
        for (raw in blockedTargets) {
            assertTrue("Expected Blocked for '$raw'", SafeLinkPolicy.classify(raw) is SafeLinkAction.Blocked)
        }
    }

    @Test
    fun safeLinkPolicyAndHeadingSlugsAreInvariantUnderTurkishLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals(
                SafeLinkAction.Email("mailto:dev@linum.app"),
                SafeLinkPolicy.classify("MAILTO:dev@linum.app")
            )
            assertEquals(
                SafeLinkAction.ExternalWeb("http://example.org"),
                SafeLinkPolicy.classify("HTTP://example.org")
            )
            assertEquals("initial-setup", ReaderTypography.headingSlug("INITIAL SETUP"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun readerTypographyScalesAllBlocksAndResolvesUnicodeAndDuplicateSlugs() {
        val base = ZoomState(1.0f)
        val zoomed = ZoomState(1.5f)
        assertEquals(16f, ReaderTypography.bodyTextSp(base), 0.001f)
        assertEquals(24f, ReaderTypography.bodyTextSp(zoomed), 0.001f)
        assertEquals(14f, ReaderTypography.codeTextSp(base), 0.001f)
        assertEquals(16f * ZoomState.MIN_SCALE, ReaderTypography.bodyTextSp(ZoomState(0.1f)), 0.001f)
        assertEquals(16f * ZoomState.MAX_SCALE, ReaderTypography.bodyTextSp(ZoomState(9.0f)), 0.001f)
        assertEquals(16f, ReaderTypography.bodyTextSp(ZoomState(Float.NaN)), 0.001f)

        // Strictly decreasing H1 -> H6 typographic hierarchy.
        for (level in 1..5) {
            assertTrue(
                ReaderTypography.headingTextSp(level, base) > ReaderTypography.headingTextSp(level + 1, base)
            )
        }
        assertEquals(1.25f, ReaderTypography.headingLineMultiplier(1), 0.001f)
        assertEquals(1.25f, ReaderTypography.headingLineMultiplier(2), 0.001f)
        assertEquals(1.32f, ReaderTypography.headingLineMultiplier(3), 0.001f)

        // Vertical spacing defined cleanly across all 7 RenderBlock types.
        val sampleBlocks = listOf(
            RenderBlock.Heading(level = 1, startLine = 0, endLine = 0, text = "H1"),
            RenderBlock.Heading(level = 4, startLine = 1, endLine = 1, text = "H4"),
            RenderBlock.Paragraph(startLine = 2, endLine = 2, text = "P"),
            RenderBlock.BlockQuote(depth = 1, startLine = 3, endLine = 3, text = "Q"),
            RenderBlock.ListItem(
                ordered = false,
                ordinal = 0L,
                depth = 0,
                checked = null,
                startLine = 4,
                endLine = 4,
                text = "L"
            ),
            RenderBlock.CodeBlock(language = "kt", startLine = 5, endLine = 6, code = "val x = 1"),
            RenderBlock.ThematicBreak(startLine = 7, endLine = 7),
            RenderBlock.Table(
                alignments = emptyList(),
                columnCount = 0,
                rowCount = 0,
                cells = emptyList(),
                startLine = 8,
                endLine = 9
            )
        )
        for (block in sampleBlocks) {
            val (top, bottom) = ReaderTypography.verticalSpacingDp(block)
            assertTrue("Expected positive spacing for $block", top > 0f && bottom > 0f)
        }

        val docBlocks = listOf(
            RenderBlock.Heading(1, 0, 0, "Linum MD – Overview"),
            RenderBlock.Paragraph(2, 2, "Body"),
            RenderBlock.Heading(2, 4, 4, "Быстрый старт!"),
            RenderBlock.Heading(2, 6, 6, "Examples"),
            RenderBlock.Heading(2, 8, 8, "Examples"),
            RenderBlock.Heading(2, 10, 10, "Examples 1"),
            RenderBlock.Heading(2, 12, 12, "Examples")
        )
        assertEquals("linum-md-overview", ReaderTypography.headingSlug("Linum MD – Overview"))
        assertEquals("быстрый-старт", ReaderTypography.headingSlug("Быстрый старт!"))
        assertEquals(0, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "linum-md-overview"))
        assertEquals(2, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "быстрый-старт"))
        // Percent-encoded UTF-8 anchor ("быстрый-старт").
        assertEquals(
            2,
            ReaderTypography.findHeadingBlockIndexForSlug(
                docBlocks,
                "%D0%B1%D1%8B%D1%81%D1%82%D1%80%D1%8B%D0%B9-%D1%81%D1%82%D0%B0%D1%80%D1%82"
            )
        )
        // Malformed percent escape falls back gracefully without crashing.
        assertEquals("abc%zz", ReaderTypography.percentDecodeUtf8("abc%zz"))
        // Duplicate heading suffixes and explicit collision avoidance.
        assertEquals(3, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "examples"))
        assertEquals(4, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "examples-1"))
        assertEquals(5, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "examples-1-1"))
        assertEquals(6, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "examples-2"))
        assertEquals(-1, ReaderTypography.findHeadingBlockIndexForSlug(docBlocks, "missing"))
    }

    @Test
    fun readerScrollMathRoundTripsSingleAndMultiLineBlocksAccurately() {
        val singleLine = RenderBlock.Paragraph(startLine = 5, endLine = 5, text = "Hello")
        val singleAnchor = ReaderScrollMath.encodeAnchor(singleLine, 0.42f)
        assertEquals(5, singleAnchor.lineIndex)
        assertEquals(0.42f, singleAnchor.lineProgressFraction, 0.001f)
        assertEquals(0.42f, ReaderScrollMath.decodeBlockFraction(singleLine, singleAnchor), 0.001f)

        val multiLine = RenderBlock.CodeBlock(startLine = 10, endLine = 19, language = "rs", code = "fn main() {}")
        for (fraction in listOf(0f, 0.15f, 0.37f, 0.5f, 0.99f, 1.0f)) {
            val encoded = ReaderScrollMath.encodeAnchor(multiLine, fraction)
            val decoded = ReaderScrollMath.decodeBlockFraction(multiLine, encoded)
            assertEquals("Round-trip failed for $fraction -> $encoded", fraction, decoded, 0.001f)
        }

        // Anchor originating from Editing mode (line 15, intra-line 0) maps to 50% down the 10-line block.
        assertEquals(
            0.50f,
            ReaderScrollMath.decodeBlockFraction(multiLine, ScrollAnchor(lineIndex = 15, lineProgressFraction = 0f)),
            0.001f
        )
        assertEquals(0f, ReaderScrollMath.decodeBlockFraction(multiLine, ScrollAnchor(lineIndex = 2)), 0.001f)
        assertEquals(1f, ReaderScrollMath.decodeBlockFraction(multiLine, ScrollAnchor(lineIndex = 40)), 0.001f)
        assertEquals(
            0,
            ReaderScrollMath.encodeAnchor(singleLine, Float.NaN).lineProgressFraction.compareTo(0f)
        )
    }

    @Test
    fun readerLinkHitTestMapsTrailingHalfGlyphsAndSkipsNullTargetSpans() {
        // Short link "Go" at [0, 2) followed by " now" at [2, 6).
        val spans = listOf(
            InlineSpan(startUtf16 = 0, endUtf16 = 2, style = InlineStyle.LINK, linkTarget = null),
            InlineSpan(startUtf16 = 0, endUtf16 = 2, style = InlineStyle.LINK, linkTarget = "https://linum.app")
        )

        // Left half of 'G' -> caret 0, tap does not precede caret -> glyph 0 -> link hit.
        val gIdx = ReaderLinkHitTest.resolveGlyphIndex(
            caretOffset = 0,
            tapPrecedesCaret = false,
            lineStart = 0,
            lineEnd = 6,
            textLength = 6
        )
        assertEquals(0, gIdx)
        assertEquals("https://linum.app", ReaderLinkHitTest.findLinkTargetAtChar(gIdx, spans))

        // Right half of 'o' -> caret 2, tap precedes caret -> glyph 1 -> link hit!
        val oRightIdx = ReaderLinkHitTest.resolveGlyphIndex(
            caretOffset = 2,
            tapPrecedesCaret = true,
            lineStart = 0,
            lineEnd = 6,
            textLength = 6
        )
        assertEquals(1, oRightIdx)
        assertEquals("https://linum.app", ReaderLinkHitTest.findLinkTargetAtChar(oRightIdx, spans))

        // Space after "Go" -> caret 2, tap after caret -> glyph 2 -> not a link.
        val spaceIdx = ReaderLinkHitTest.resolveGlyphIndex(
            caretOffset = 2,
            tapPrecedesCaret = false,
            lineStart = 0,
            lineEnd = 6,
            textLength = 6
        )
        assertEquals(2, spaceIdx)
        assertNull(ReaderLinkHitTest.findLinkTargetAtChar(spaceIdx, spans))

        // Caret clamped at lineEnd on a line ending with a link -> maps to last glyph (lineEnd - 1).
        val endOfLineIdx = ReaderLinkHitTest.resolveGlyphIndex(
            caretOffset = 2,
            tapPrecedesCaret = false,
            lineStart = 0,
            lineEnd = 2,
            textLength = 2
        )
        assertEquals(1, endOfLineIdx)
        assertEquals("https://linum.app", ReaderLinkHitTest.findLinkTargetAtChar(endOfLineIdx, spans))
    }

    @Test
    fun pinchStateMachineHandlesNonStickyStartMagneticDefaultSnapAndInstantBoundReversal() {
        val sm = PinchZoomStateMachine()

        // Starting at 100%: zooming away should NOT stick to 100%.
        sm.onGestureStart(ZoomState(1.0f))
        assertTrue(sm.isActive)
        val tinyZoomIn = sm.onScaleFactor(1.02f)
        assertEquals(1.02f, tinyZoomIn.targetZoom.clampedScale, 0.001f)
        assertEquals(1.02f, tinyZoomIn.visualScaleRatio, 0.001f)
        assertFalse(tinyZoomIn.triggerHaptic)

        // Zooming past MAX_SCALE clamps immediately and triggers one-shot boundary haptic.
        sm.onScaleFactor(1.8f) // 1.836
        val hitMax = sm.onScaleFactor(1.5f) // clamped to 2.20
        assertEquals(ZoomState.MAX_SCALE, hitMax.targetZoom.clampedScale, 0.001f)
        assertTrue(hitMax.triggerHaptic)

        // Continuing past MAX_SCALE does not spam haptics.
        val stillMax = sm.onScaleFactor(1.2f)
        assertEquals(ZoomState.MAX_SCALE, stillMax.targetZoom.clampedScale, 0.001f)
        assertFalse(stillMax.triggerHaptic)

        // Reversing immediately reduces scale with zero dead-travel!
        val reversed = sm.onScaleFactor(0.90f)
        assertEquals(ZoomState.MAX_SCALE * 0.90f, reversed.targetZoom.clampedScale, 0.001f)
        assertFalse(reversed.triggerHaptic)

        // Pinching back near 100% magnetically snaps cleanly with one-shot haptic.
        val snapFrame = sm.onScaleFactor(1.01f / reversed.targetZoom.clampedScale)
        assertEquals(ZoomState.DEFAULT_SCALE, snapFrame.targetZoom.clampedScale, 0.001f)
        assertTrue(snapFrame.triggerHaptic)

        // Staying inside snap window (including hysteresis exit band) does not re-trigger haptic.
        val insideSnap = sm.onScaleFactor(0.995f)
        assertEquals(ZoomState.DEFAULT_SCALE, insideSnap.targetZoom.clampedScale, 0.001f)
        assertFalse(insideSnap.triggerHaptic)

        // Micro-jitter at 1.028 (between ENTER=0.025 and EXIT=0.032) remains smoothly snapped without chatter.
        val hysteresisHold = sm.onScaleFactor(1.028f / 1.005f)
        assertEquals(ZoomState.DEFAULT_SCALE, hysteresisHold.targetZoom.clampedScale, 0.001f)
        assertFalse(hysteresisHold.triggerHaptic)

        // Pulling cleanly past EXIT=0.032 breaks out of magnetic snap smoothly.
        val exitSnap = sm.onScaleFactor(1.045f / 1.028f)
        assertTrue(exitSnap.targetZoom.clampedScale > 1.032f)
        assertFalse(exitSnap.triggerHaptic)

        assertTrue(sm.onGestureEnd().clampedScale > 1.032f)
        assertFalse(sm.isActive)

        // Calling onScaleFactor when inactive is a safe no-op.
        val inactiveFrame = sm.onScaleFactor(1.5f)
        assertFalse(inactiveFrame.triggerHaptic)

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

        // Cancel reverts cleanly to start scale and guards invalid/NaN/negative/infinite/spike scale factors.
        sm.onGestureStart(ZoomState(1.30f))
        assertEquals(1.30f, sm.onScaleFactor(Float.NaN).targetZoom.clampedScale, 0.001f)
        assertEquals(1.30f, sm.onScaleFactor(Float.POSITIVE_INFINITY).targetZoom.clampedScale, 0.001f)
        assertEquals(1.30f, sm.onScaleFactor(-1.2f).targetZoom.clampedScale, 0.001f)
        assertEquals(1.30f, sm.onScaleFactor(0f).targetZoom.clampedScale, 0.001f)
        // Extreme single-frame spike (10x) is clamped to MAX_FRAME_FACTOR (2.0x) then MAX_SCALE.
        assertEquals(ZoomState.MAX_SCALE, sm.onScaleFactor(10.0f).targetZoom.clampedScale, 0.001f)
        val cancelled = sm.onGestureCancel()
        assertEquals(1.30f, cancelled.clampedScale, 0.001f)
        assertFalse(sm.isActive)

        // Reflow commit dead-zone & percentage boundary check.
        assertFalse(PinchZoomStateMachine.shouldCommitReflow(ZoomState(1.00f), ZoomState(1.002f)))
        assertTrue(PinchZoomStateMachine.shouldCommitReflow(ZoomState(1.00f), ZoomState(1.01f)))
        // Delta < 0.005 yet rounds to a different displayed percent (100% -> 101%) must commit.
        assertTrue(PinchZoomStateMachine.shouldCommitReflow(ZoomState(1.004f), ZoomState(1.006f)))
    }

    @Test
    fun readerScrollMathComputesFocalAnchoringAndClampsTopBlock() {
        // Focal Y at 800px inside a block positioned at top=700px, height=200px -> midpoint 0.5.
        assertEquals(0.5f, ReaderScrollMath.captureFocalBlockFraction(700, 200, 800f), 0.001f)
        assertEquals(0f, ReaderScrollMath.captureFocalBlockFraction(700, 200, 500f), 0.001f)
        assertEquals(1f, ReaderScrollMath.captureFocalBlockFraction(700, 200, 950f), 0.001f)
        assertEquals(0f, ReaderScrollMath.captureFocalBlockFraction(0, 0, 100f), 0.001f)
        assertEquals(0f, ReaderScrollMath.captureFocalBlockFraction(0, -10, 100f), 0.001f)
        assertEquals(0f, ReaderScrollMath.captureFocalBlockFraction(0, 100, Float.NaN), 0.001f)

        // Post-reflow height=300px, fraction=0.5, focalY=800, paddingTop=48 -> offset = 800 - 48 - 150 = 602.
        // Placing block top at paddingTop + 602 = 650 means midpoint 650 + 150 = 800 == focalY!
        assertEquals(
            602,
            ReaderScrollMath.computeFocalLayoutOffsetPx(
                blockIndex = 12,
                childHeightPx = 300,
                blockFraction = 0.5f,
                focalYPx = 800f,
                paddingTopPx = 48
            )
        )

        // When focalY == paddingTop, reduces to exact top-of-viewport offset (-height * fraction).
        assertEquals(
            -150,
            ReaderScrollMath.computeFocalLayoutOffsetPx(
                blockIndex = 12,
                childHeightPx = 300,
                blockFraction = 0.5f,
                focalYPx = 48f,
                paddingTopPx = 48
            )
        )

        // Block 0 never pushes below paddingTop (clamped <= 0), but preserves negative mid-block offsets.
        assertEquals(
            0,
            ReaderScrollMath.computeFocalLayoutOffsetPx(
                blockIndex = 0,
                childHeightPx = 120,
                blockFraction = 0.2f,
                focalYPx = 400f,
                paddingTopPx = 48
            )
        )
        assertEquals(
            -100,
            ReaderScrollMath.computeFocalLayoutOffsetPx(
                blockIndex = 0,
                childHeightPx = 200,
                blockFraction = 0.5f,
                focalYPx = 48f,
                paddingTopPx = 48
            )
        )

        // Non-finite inputs and negative child height fall back safely without throwing or overflowing.
        assertEquals(
            0,
            ReaderScrollMath.computeFocalLayoutOffsetPx(
                blockIndex = 0,
                childHeightPx = -50,
                blockFraction = Float.NaN,
                focalYPx = Float.POSITIVE_INFINITY,
                paddingTopPx = 48
            )
        )
    }

    @Test
    fun markdownTaskToggleEditsExactUtf16OffsetsAndRejectsInvalidLinesSafely() {
        val doc = listOf(
            "# Задачи 🚀",
            "- [ ] Первая",
            "  * [X] Вторая",
            "> > 12) [ ] В цитате",
            "+ [ ]",
            "- Обычный пункт",
            "- [ ]без пробела"
        ).joinToString("\r\n")

        // Line 1: "- [ ] Первая" -> "- [x] Первая"
        val e1 = MarkdownTaskToggle.computeToggle(doc, lineIndex = 1, newChecked = true)
        assertNotNull(e1)
        assertEquals("x", e1!!.replacement)
        assertEquals(1, e1.endUtf16 - e1.startUtf16)
        assertEquals(' ', doc[e1.startUtf16])
        assertTrue(e1.updatedContent.contains("- [x] Первая\r\n"))

        // Line 2: uppercase "[X]" -> "[ ]"
        val e2 = MarkdownTaskToggle.computeToggle(doc, lineIndex = 2, newChecked = false)
        assertNotNull(e2)
        assertEquals(" ", e2!!.replacement)
        assertEquals('X', doc[e2.startUtf16])
        assertTrue(e2.updatedContent.contains("  * [ ] Вторая\r\n"))

        // Line 3: nested blockquote + ordered task marker "> > 12) [ ] В цитате"
        val e3 = MarkdownTaskToggle.computeToggle(doc, lineIndex = 3, newChecked = true)
        assertNotNull(e3)
        assertTrue(e3!!.updatedContent.contains("> > 12) [x] В цитате\r\n"))

        // Line 4: empty task item at EOL "+ [ ]"
        val e4 = MarkdownTaskToggle.computeToggle(doc, lineIndex = 4, newChecked = true)
        assertNotNull(e4)
        assertTrue(e4!!.updatedContent.contains("+ [x]\r\n"))

        // Safety guards: no-op same state, non-task, missing space after ']', invalid line indices.
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = 1, newChecked = false))
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = 2, newChecked = true))
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = 0, newChecked = true))
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = 5, newChecked = true))
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = 6, newChecked = true))
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = -1, newChecked = true))
        assertNull(MarkdownTaskToggle.computeToggle(doc, lineIndex = 99, newChecked = true))
        assertNull(MarkdownTaskToggle.computeToggle("- [y] invalid", lineIndex = 0, newChecked = true))

        // Same-line nested lists, quote+list combinations, tabs, 9 vs 10 digits, and indented code rejection.
        val nested = MarkdownTaskToggle.computeToggle("- - [ ] nested", lineIndex = 0, newChecked = true)
        assertEquals("- - [x] nested", nested?.updatedContent)
        val orderedNested = MarkdownTaskToggle.computeToggle("1. - [x] inner", lineIndex = 0, newChecked = false)
        assertEquals("1. - [ ] inner", orderedNested?.updatedContent)
        val quotedNested = MarkdownTaskToggle.computeToggle("- > - [ ] deep", lineIndex = 0, newChecked = true)
        assertEquals("- > - [x] deep", quotedNested?.updatedContent)
        val tabItem = MarkdownTaskToggle.computeToggle("\t-\t[ ]\ttabbed", lineIndex = 0, newChecked = true)
        assertEquals("\t-\t[x]\ttabbed", tabItem?.updatedContent)
        // Round-trip toggle ([ ] -> [x] -> [ ]).
        val toggledOn = MarkdownTaskToggle.computeToggle("- [ ] item", 0, true)!!
        val toggledOff = MarkdownTaskToggle.computeToggle(toggledOn.updatedContent, 0, false)!!
        assertEquals("- [ ] item", toggledOff.updatedContent)
        // Max 9 digits allowed vs 10 digits rejected per CommonMark.
        assertNotNull(MarkdownTaskToggle.computeToggle("123456789. [ ] ok", 0, true))
        assertNull(MarkdownTaskToggle.computeToggle("1234567890. [ ] too many digits", 0, true))
        // Quote without subsequent list marker and 5-space indented code after marker rejected.
        assertNull(MarkdownTaskToggle.computeToggle("> [ ] quote only", 0, true))
        assertNull(MarkdownTaskToggle.computeToggle("- > [ ] quote resets list", 0, true))
        assertNull(MarkdownTaskToggle.computeToggle("-     [ ] indented code", 0, true))
    }

    @Test
    fun readerTocNavigatorLocatesActiveSectionInLogTime() {
        assertEquals(-1, ReaderTocNavigator.findActiveTocIndex(emptyList(), 0))
        val single = listOf(TocEntry(headingLevel = 1, blockIndex = 0, startLine = 2, title = "Only"))
        assertEquals(0, ReaderTocNavigator.findActiveTocIndex(single, -5))
        assertEquals(0, ReaderTocNavigator.findActiveTocIndex(single, 10))
        val toc = listOf(
            TocEntry(headingLevel = 1, blockIndex = 1, startLine = 4, title = "Intro"),
            TocEntry(headingLevel = 2, blockIndex = 5, startLine = 12, title = "Architecture"),
            TocEntry(headingLevel = 3, blockIndex = 9, startLine = 25, title = "Details")
        )
        assertEquals(0, ReaderTocNavigator.findActiveTocIndex(toc, 0))
        assertEquals(0, ReaderTocNavigator.findActiveTocIndex(toc, 4))
        assertEquals(0, ReaderTocNavigator.findActiveTocIndex(toc, 11))
        assertEquals(1, ReaderTocNavigator.findActiveTocIndex(toc, 12))
        assertEquals(1, ReaderTocNavigator.findActiveTocIndex(toc, 24))
        assertEquals(2, ReaderTocNavigator.findActiveTocIndex(toc, 25))
        assertEquals(2, ReaderTocNavigator.findActiveTocIndex(toc, 500))
    }

    @Test
    fun readerSearchNavigatorStepsWrapsHighlightsAndMatchesRustUnicodeFoldingParity() {
        val matches = listOf(
            SearchMatch(lineIndex = 2, startUtf16 = 4, endUtf16 = 9),
            SearchMatch(lineIndex = 10, startUtf16 = 40, endUtf16 = 45),
            SearchMatch(lineIndex = 12, startUtf16 = 52, endUtf16 = 57),
            SearchMatch(lineIndex = 20, startUtf16 = 80, endUtf16 = 85)
        )
        assertEquals(-1, ReaderSearchNavigator.findInitialMatchIndex(emptyList(), 5))
        assertEquals(0, ReaderSearchNavigator.findInitialMatchIndex(matches, 0))
        assertEquals(1, ReaderSearchNavigator.findInitialMatchIndex(matches, 5))
        assertEquals(1, ReaderSearchNavigator.findInitialMatchIndex(matches, 10))
        assertEquals(0, ReaderSearchNavigator.findInitialMatchIndex(matches, 30))

        // Closest match preservation and in-block occurrence ordinal.
        assertEquals(2, ReaderSearchNavigator.findClosestMatchIndex(matches, 50))
        assertEquals(1, ReaderSearchNavigator.countActiveOccurrenceInBlock(matches, 2, 10, 15))
        assertEquals(0, ReaderSearchNavigator.countActiveOccurrenceInBlock(matches, 1, 10, 15))
        assertEquals(-1, ReaderSearchNavigator.countActiveOccurrenceInBlock(matches, 0, 10, 15))

        assertEquals(-1, ReaderSearchNavigator.stepNext(0, 0))
        assertEquals(0, ReaderSearchNavigator.stepNext(0, 1))
        assertEquals(0, ReaderSearchNavigator.stepNext(99, 3))
        assertEquals(1, ReaderSearchNavigator.stepNext(0, 3))
        assertEquals(0, ReaderSearchNavigator.stepNext(2, 3))
        assertEquals(-1, ReaderSearchNavigator.stepPrevious(0, 0))
        assertEquals(0, ReaderSearchNavigator.stepPrevious(0, 1))
        assertEquals(2, ReaderSearchNavigator.stepPrevious(-5, 3))
        assertEquals(2, ReaderSearchNavigator.stepPrevious(0, 3))
        assertEquals(1, ReaderSearchNavigator.stepPrevious(2, 3))

        // Highlight ranges: Cyrillic, Turkish 'İ' parity with Rust linum-core, supplementary Unicode chars.
        val ranges = ReaderSearchNavigator.findHighlightRangesInText("Лён и лён и ЛЁН", "лён", caseSensitive = false)
        assertEquals(listOf(0..2, 6..8, 12..14), ranges)
        val csRanges = ReaderSearchNavigator.findHighlightRangesInText("Лён и лён", "лён", caseSensitive = true)
        assertEquals(listOf(6..8), csRanges)
        // Turkish dotted 'İ' (\u0130 -> "i\u0307"): rejects partial "i", matches full "i\u0307".
        assertTrue(ReaderSearchNavigator.findHighlightRangesInText("İ", "i", caseSensitive = false).isEmpty())
        assertEquals(
            listOf(0..0),
            ReaderSearchNavigator.findHighlightRangesInText("İ", "i\u0307", caseSensitive = false)
        )
        // Supplementary Unicode cased pair: Deseret Long I U+10400 <-> U+10428 (2 UTF-16 code units).
        val deseretUpper = "\uD801\uDC00"
        val deseretLower = "\uD801\uDC28"
        assertEquals(
            listOf(0..1),
            ReaderSearchNavigator.findHighlightRangesInText(deseretUpper, deseretLower, caseSensitive = false)
        )
        val nonOverlap = ReaderSearchNavigator.findHighlightRangesInText("aaaaa", "aa", caseSensitive = true)
        assertEquals(listOf(0..1, 2..3), nonOverlap)
        val capped = ReaderSearchNavigator.findHighlightRangesInText(
            "aaaaaaaaaa",
            "a",
            caseSensitive = true,
            maxMatchesPerBlock = 3
        )
        assertEquals(3, capped.size)
        assertTrue(ReaderSearchNavigator.findHighlightRangesInText("", "a", caseSensitive = false).isEmpty())
        assertTrue(ReaderSearchNavigator.findHighlightRangesInText("abc", "", caseSensitive = false).isEmpty())
        assertTrue(ReaderSearchNavigator.findHighlightRangesInText("ab", "abcd", caseSensitive = false).isEmpty())
        assertTrue(ReaderSearchNavigator.findHighlightRangesInText("aaa", "a", true, maxMatchesPerBlock = 0).isEmpty())

        // Fallback literal search matches CRLF/LF line index, UTF-16 offsets across emoji, case-sensitivity, and cap.
        val text = "🚀 alpha\r\nBETA alpha\nalpha"
        val fallback = ReaderSearchNavigator.fallbackLiteralSearch(text, "ALPHA", caseSensitive = false)
        assertEquals(3, fallback.size)
        assertEquals(SearchMatch(lineIndex = 0, startUtf16 = 3, endUtf16 = 8), fallback[0])
        assertEquals(SearchMatch(lineIndex = 1, startUtf16 = 15, endUtf16 = 20), fallback[1])
        assertEquals(SearchMatch(lineIndex = 2, startUtf16 = 21, endUtf16 = 26), fallback[2])
        assertTrue(ReaderSearchNavigator.fallbackLiteralSearch(text, "ALPHA", caseSensitive = true).isEmpty())
        val limited = ReaderSearchNavigator.fallbackLiteralSearch(text, "alpha", caseSensitive = true, maxMatches = 2)
        assertEquals(2, limited.size)
    }
}
