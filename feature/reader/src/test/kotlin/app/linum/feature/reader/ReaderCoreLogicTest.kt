package app.linum.feature.reader

import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.RenderBlock
import app.linum.core.model.ScrollAnchor
import app.linum.core.model.ZoomState
import java.util.Locale
import org.junit.Assert.assertEquals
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
}
