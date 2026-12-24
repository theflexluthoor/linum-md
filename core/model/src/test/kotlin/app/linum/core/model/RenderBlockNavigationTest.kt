package app.linum.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RenderBlockNavigationTest {

    @Test
    fun extractsTocAndFindsBlockIndexForSourceLine() {
        val blocks = listOf(
            RenderBlock.Heading(level = 1, startLine = 2, endLine = 2, text = "Intro"),
            RenderBlock.Paragraph(startLine = 4, endLine = 4, text = "Body A"),
            RenderBlock.Paragraph(startLine = 4, endLine = 5, text = "Body B"),
            RenderBlock.Heading(level = 2, startLine = 7, endLine = 7, text = "Details"),
            RenderBlock.CodeBlock(language = "rust", startLine = 9, endLine = 12, code = "fn a() {}")
        )

        val toc = RenderBlockNavigation.extractToc(blocks)
        assertEquals(
            listOf(
                TocEntry(headingLevel = 1, blockIndex = 0, startLine = 2, title = "Intro"),
                TocEntry(headingLevel = 2, blockIndex = 3, startLine = 7, title = "Details")
            ),
            toc
        )

        // Negative and leading-blank lines clamp cleanly to the first block.
        assertEquals(0, RenderBlockNavigation.findBlockIndexForLine(blocks, -3))
        assertEquals(0, RenderBlockNavigation.findBlockIndexForLine(blocks, 0))
        assertEquals(0, RenderBlockNavigation.findBlockIndexForLine(blocks, 2))
        assertEquals(0, RenderBlockNavigation.findBlockIndexForLine(blocks, 3))
        // Duplicate startLine resolves to the FIRST block on line 4.
        assertEquals(1, RenderBlockNavigation.findBlockIndexForLine(blocks, 4))
        assertEquals(2, RenderBlockNavigation.findBlockIndexForLine(blocks, 5))
        assertEquals(3, RenderBlockNavigation.findBlockIndexForLine(blocks, 8))
        assertEquals(4, RenderBlockNavigation.findBlockIndexForLine(blocks, 99))
        assertEquals(-1, RenderBlockNavigation.findBlockIndexForLine(emptyList(), 0))
        assertEquals(
            emptyList<TocEntry>(),
            RenderBlockNavigation.extractToc(listOf(RenderBlock.ThematicBreak(0, 0)))
        )
    }

    @Test
    fun enforcesDomainInvariantsOnRenderBlocksAndSpans() {
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.Heading(level = 0, startLine = 0, endLine = 0, text = "Bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.Heading(level = 7, startLine = 0, endLine = 0, text = "Bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.Paragraph(startLine = 5, endLine = 4, text = "Backwards")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.Paragraph(
                startLine = 0,
                endLine = 0,
                text = "hi",
                spans = listOf(InlineSpan(0, 3, InlineStyle.STRONG))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            InlineSpan(0, 1, InlineStyle.STRONG, linkTarget = "https://bad.test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.BlockQuote(depth = 0, startLine = 0, endLine = 0, text = "Bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.ListItem(
                ordered = false,
                ordinal = 1L,
                depth = 0,
                checked = null,
                startLine = 0,
                endLine = 0,
                text = "Bad"
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RenderBlock.Table(
                alignments = listOf(TableAlignment.LEFT, TableAlignment.RIGHT),
                columnCount = 2,
                rowCount = 2,
                cells = listOf(TableCell(true, "only one")),
                startLine = 0,
                endLine = 2
            )
        }
    }
}
