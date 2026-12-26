package app.linum.core.model

/**
 * Inline formatting style applied to a UTF-16 range inside a rendered block or table cell.
 */
enum class InlineStyle(val wireTag: Int) {
    STRONG(1),
    EMPHASIS(2),
    STRIKETHROUGH(3),
    CODE(4),
    LINK(5),
    MATH(6)
    ;

    companion object {
        fun fromWireTag(tag: Int): InlineStyle? = entries.firstOrNull { it.wireTag == tag }
    }
}

/**
 * Styled span addressed in UTF-16 code unit offsets within its owning text string.
 */
data class InlineSpan(
    val startUtf16: Int,
    val endUtf16: Int,
    val style: InlineStyle,
    val linkTarget: String? = null,
    val mathAst: MathNode? = null
) {
    init {
        require(startUtf16 >= 0) { "startUtf16 must be non-negative" }
        require(endUtf16 >= startUtf16) { "endUtf16 must be >= startUtf16" }
        require(style == InlineStyle.LINK || linkTarget == null) {
            "Only LINK spans may carry linkTarget"
        }
        require(style == InlineStyle.MATH || mathAst == null) {
            "Only MATH spans may carry mathAst"
        }
        require(style != InlineStyle.MATH || mathAst != null) {
            "MATH spans must carry a non-null mathAst"
        }
    }
}

/**
 * Column alignment in a GFM Markdown table.
 */
enum class TableAlignment(val wireTag: Int) {
    NONE(0),
    LEFT(1),
    CENTER(2),
    RIGHT(3)
    ;

    companion object {
        fun fromWireTag(tag: Int): TableAlignment? = entries.firstOrNull { it.wireTag == tag }
    }
}

/**
 * Single rendered cell inside a [RenderBlock.Table].
 */
data class TableCell(val isHeader: Boolean, val text: String, val spans: List<InlineSpan> = emptyList()) {
    init {
        requireSpansWithinText(spans, text.length)
    }
}

/**
 * Virtualized Markdown block emitted by `linum-parser` with exact zero-based source line anchors.
 */
sealed interface RenderBlock {
    val startLine: Int
    val endLine: Int

    data class Heading(
        val level: Int,
        override val startLine: Int,
        override val endLine: Int,
        val text: String,
        val spans: List<InlineSpan> = emptyList()
    ) : RenderBlock {
        init {
            require(level in 1..6) { "Heading level must be in 1..6, got $level" }
            requireLineRange(startLine, endLine)
            requireSpansWithinText(spans, text.length)
        }
    }

    data class Paragraph(
        override val startLine: Int,
        override val endLine: Int,
        val text: String,
        val spans: List<InlineSpan> = emptyList()
    ) : RenderBlock {
        init {
            requireLineRange(startLine, endLine)
            requireSpansWithinText(spans, text.length)
        }
    }

    data class CodeBlock(
        val language: String,
        override val startLine: Int,
        override val endLine: Int,
        val code: String
    ) : RenderBlock {
        init {
            requireLineRange(startLine, endLine)
        }
    }

    data class BlockQuote(
        val depth: Int,
        override val startLine: Int,
        override val endLine: Int,
        val text: String,
        val spans: List<InlineSpan> = emptyList()
    ) : RenderBlock {
        init {
            require(depth >= 1) { "BlockQuote depth must be >= 1, got $depth" }
            requireLineRange(startLine, endLine)
            requireSpansWithinText(spans, text.length)
        }
    }

    data class ListItem(
        val ordered: Boolean,
        val ordinal: Long,
        val depth: Int,
        val checked: Boolean?,
        override val startLine: Int,
        override val endLine: Int,
        val text: String,
        val spans: List<InlineSpan> = emptyList()
    ) : RenderBlock {
        init {
            require(depth >= 0) { "ListItem depth must be non-negative, got $depth" }
            require(ordinal >= 0L) { "ListItem ordinal must be non-negative, got $ordinal" }
            require(ordered || ordinal == 0L) { "Unordered ListItem must have ordinal == 0" }
            requireLineRange(startLine, endLine)
            requireSpansWithinText(spans, text.length)
        }
    }

    data class ThematicBreak(override val startLine: Int, override val endLine: Int) : RenderBlock {
        init {
            requireLineRange(startLine, endLine)
        }
    }

    data class Table(
        val alignments: List<TableAlignment>,
        val columnCount: Int,
        val rowCount: Int,
        val cells: List<TableCell>,
        override val startLine: Int,
        override val endLine: Int
    ) : RenderBlock {
        init {
            require(columnCount >= 0) { "Table columnCount must be non-negative" }
            require(rowCount >= 0) { "Table rowCount must be non-negative" }
            require(alignments.size == columnCount) {
                "Table alignments size (${alignments.size}) must equal columnCount ($columnCount)"
            }
            require(cells.size.toLong() == columnCount.toLong() * rowCount.toLong()) {
                "Table cells size (${cells.size}) must equal columnCount * rowCount (${columnCount * rowCount})"
            }
            requireLineRange(startLine, endLine)
        }
    }

    data class MathBlock(val latex: String, val ast: MathNode, override val startLine: Int, override val endLine: Int) :
        RenderBlock {
        init {
            requireLineRange(startLine, endLine)
        }
    }
}

/**
 * Table of Contents entry referencing both the `RecyclerView` block index and source line anchor.
 */
data class TocEntry(val headingLevel: Int, val blockIndex: Int, val startLine: Int, val title: String) {
    init {
        require(headingLevel in 1..6) { "TocEntry headingLevel must be in 1..6, got $headingLevel" }
        require(blockIndex >= 0) { "TocEntry blockIndex must be non-negative" }
        require(startLine >= 0) { "TocEntry startLine must be non-negative" }
    }
}

/**
 * Navigation utilities linking parsed [RenderBlock] lists with source-level [ScrollAnchor] positions.
 */
object RenderBlockNavigation {

    /**
     * Extracts all headings into a flat Table of Contents list.
     */
    fun extractToc(blocks: List<RenderBlock>): List<TocEntry> {
        val result = ArrayList<TocEntry>()
        blocks.forEachIndexed { index, block ->
            if (block is RenderBlock.Heading) {
                result.add(
                    TocEntry(
                        headingLevel = block.level,
                        blockIndex = index,
                        startLine = block.startLine,
                        title = block.text
                    )
                )
            }
        }
        return result
    }

    /**
     * Finds the block index corresponding to a zero-based source [lineIndex] in `O(log n)` time.
     *
     * Precondition: [blocks] must be sorted in non-decreasing [RenderBlock.startLine] order.
     * - Returns `-1` when [blocks] is empty.
     * - When one or more blocks start on [lineIndex], returns the first such block.
     * - When [lineIndex] is negative or falls before the first block, returns `0`.
     */
    fun findBlockIndexForLine(blocks: List<RenderBlock>, lineIndex: Int): Int {
        if (blocks.isEmpty()) return -1
        var low = 0
        var high = blocks.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (blocks[mid].startLine < lineIndex) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return when {
            low < blocks.size && blocks[low].startLine == lineIndex -> low
            low == 0 -> 0
            else -> low - 1
        }
    }
}

private fun requireLineRange(startLine: Int, endLine: Int) {
    require(startLine >= 0) { "startLine must be non-negative, got $startLine" }
    require(endLine >= startLine) { "endLine ($endLine) must be >= startLine ($startLine)" }
}

private fun requireSpansWithinText(spans: List<InlineSpan>, textLength: Int) {
    for (span in spans) {
        require(span.endUtf16 <= textLength) {
            "InlineSpan [${span.startUtf16}, ${span.endUtf16}) exceeds text length $textLength"
        }
    }
}
