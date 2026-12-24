package app.linum.core.nativebridge

import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.RenderBlock
import app.linum.core.model.TableAlignment
import app.linum.core.model.TableCell
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Strict, bounds-checked little-endian decoder for `LNMB` v1 binary block payloads emitted by
 * `linum-parser::encode_blocks` over JNI.
 */
object BinaryRenderBlockDecoder {
    private val MAGIC = byteArrayOf('L'.code.toByte(), 'N'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())
    private const val WIRE_VERSION: Int = 1

    private const val KIND_HEADING: Int = 1
    private const val KIND_PARAGRAPH: Int = 2
    private const val KIND_CODE_BLOCK: Int = 3
    private const val KIND_BLOCK_QUOTE: Int = 4
    private const val KIND_LIST_ITEM: Int = 5
    private const val KIND_THEMATIC_BREAK: Int = 6
    private const val KIND_TABLE: Int = 7

    private const val LIST_FLAG_ORDERED: Int = 0b0001
    private const val LIST_FLAG_HAS_CHECKBOX: Int = 0b0010
    private const val LIST_FLAG_CHECKED: Int = 0b0100
    private const val LIST_FLAG_ALLOWED_MASK: Int = LIST_FLAG_ORDERED or LIST_FLAG_HAS_CHECKBOX or LIST_FLAG_CHECKED

    private const val MAX_DECODE_BLOCKS: Int = 200_000
    private const val MAX_DECODE_SPANS: Int = 100_000
    private const val MAX_DECODE_TABLE_CELLS: Int = 100_000

    fun decode(bytes: ByteArray): List<RenderBlock> {
        val reader = BufferReader(bytes)
        val magic = reader.readBytes(4)
        require(magic.contentEquals(MAGIC)) { "Invalid LNMB binary block magic" }

        val version = reader.readU16()
        require(version == WIRE_VERSION) { "Unsupported LNMB wire version: $version" }

        val flags = reader.readU16()
        require(flags == 0) { "Unsupported LNMB wire flags: 0x${flags.toString(16)}" }

        val blockCount = reader.readCount("blockCount", MAX_DECODE_BLOCKS)
        val blocks = ArrayList<RenderBlock>(minOf(blockCount, 1024))
        repeat(blockCount) {
            blocks.add(decodeBlock(reader))
        }
        require(reader.remaining() == 0) {
            "Trailing ${reader.remaining()} unread bytes after LNMB binary block payload"
        }
        return blocks
    }

    private fun decodeBlock(reader: BufferReader): RenderBlock {
        val kindTag = reader.readU8()
        val startLine = reader.readNonNegativeU32("startLine")
        val endLine = reader.readNonNegativeU32("endLine")
        require(endLine >= startLine) { "Block endLine ($endLine) < startLine ($startLine)" }

        return when (kindTag) {
            KIND_HEADING -> {
                val level = reader.readU8()
                require(level in 1..6) { "Invalid heading level: $level" }
                val text = reader.readUtf8String()
                val spans = readSpans(reader, text.length)
                RenderBlock.Heading(
                    level = level,
                    startLine = startLine,
                    endLine = endLine,
                    text = text,
                    spans = spans
                )
            }

            KIND_PARAGRAPH -> {
                val text = reader.readUtf8String()
                val spans = readSpans(reader, text.length)
                RenderBlock.Paragraph(
                    startLine = startLine,
                    endLine = endLine,
                    text = text,
                    spans = spans
                )
            }

            KIND_CODE_BLOCK -> {
                val language = reader.readUtf8String()
                val code = reader.readUtf8String()
                RenderBlock.CodeBlock(
                    language = language,
                    startLine = startLine,
                    endLine = endLine,
                    code = code
                )
            }

            KIND_BLOCK_QUOTE -> {
                val depth = reader.readU8()
                require(depth >= 1) { "Invalid blockquote depth: $depth" }
                val text = reader.readUtf8String()
                val spans = readSpans(reader, text.length)
                RenderBlock.BlockQuote(
                    depth = depth,
                    startLine = startLine,
                    endLine = endLine,
                    text = text,
                    spans = spans
                )
            }

            KIND_LIST_ITEM -> decodeListItem(reader, startLine, endLine)

            KIND_THEMATIC_BREAK -> RenderBlock.ThematicBreak(
                startLine = startLine,
                endLine = endLine
            )

            KIND_TABLE -> decodeTable(reader, startLine, endLine)

            else -> throw IllegalArgumentException("Unknown block kind tag: $kindTag")
        }
    }

    private fun decodeListItem(reader: BufferReader, startLine: Int, endLine: Int): RenderBlock.ListItem {
        val flags = reader.readU8()
        require((flags and LIST_FLAG_ALLOWED_MASK.inv()) == 0) {
            "Unknown ListItem flags: 0x${flags.toString(16)}"
        }
        val hasCheckbox = (flags and LIST_FLAG_HAS_CHECKBOX) != 0
        val isChecked = (flags and LIST_FLAG_CHECKED) != 0
        require(!isChecked || hasCheckbox) {
            "ListItem checked flag set without hasCheckbox"
        }

        val depth = reader.readU8()
        val ordinal = reader.readI64()
        require(ordinal >= 0L) { "ListItem ordinal exceeds Long.MAX_VALUE or is negative: $ordinal" }
        val ordered = (flags and LIST_FLAG_ORDERED) != 0
        require(ordered || ordinal == 0L) { "Unordered ListItem must have ordinal == 0" }
        val checked = if (hasCheckbox) isChecked else null

        val text = reader.readUtf8String()
        val spans = readSpans(reader, text.length)
        return RenderBlock.ListItem(
            ordered = ordered,
            ordinal = ordinal,
            depth = depth,
            checked = checked,
            startLine = startLine,
            endLine = endLine,
            text = text,
            spans = spans
        )
    }

    private fun decodeTable(reader: BufferReader, startLine: Int, endLine: Int): RenderBlock.Table {
        val columnCount = reader.readU16()
        val rowCount = reader.readU16()
        val alignments = ArrayList<TableAlignment>(columnCount)
        repeat(columnCount) {
            val tag = reader.readU8()
            val alignment = TableAlignment.fromWireTag(tag)
                ?: throw IllegalArgumentException("Unknown table alignment tag: $tag")
            alignments.add(alignment)
        }
        val cellCount = reader.readCount("cellCount", MAX_DECODE_TABLE_CELLS)
        val expectedCells = columnCount.toLong() * rowCount.toLong()
        require(cellCount.toLong() == expectedCells) {
            "Table cellCount ($cellCount) != columnCount * rowCount ($expectedCells)"
        }
        val cells = ArrayList<TableCell>(minOf(cellCount, 256))
        repeat(cellCount) {
            val isHeaderByte = reader.readU8()
            require(isHeaderByte == 0 || isHeaderByte == 1) {
                "Table cell isHeader must be 0 or 1, got $isHeaderByte"
            }
            val text = reader.readUtf8String()
            val spans = readSpans(reader, text.length)
            cells.add(TableCell(isHeader = isHeaderByte == 1, text = text, spans = spans))
        }
        return RenderBlock.Table(
            alignments = alignments,
            columnCount = columnCount,
            rowCount = rowCount,
            cells = cells,
            startLine = startLine,
            endLine = endLine
        )
    }

    private fun readSpans(reader: BufferReader, maxUtf16Len: Int): List<InlineSpan> {
        val count = reader.readCount("spanCount", MAX_DECODE_SPANS)
        if (count == 0) return emptyList()
        val spans = ArrayList<InlineSpan>(minOf(count, 64))
        repeat(count) {
            val startUtf16 = reader.readNonNegativeU32("startUtf16")
            val endUtf16 = reader.readNonNegativeU32("endUtf16")
            require(startUtf16 <= endUtf16 && endUtf16 <= maxUtf16Len) {
                "InlineSpan [$startUtf16, $endUtf16) out of bounds for text length $maxUtf16Len"
            }
            val tag = reader.readU8()
            val style = InlineStyle.fromWireTag(tag)
                ?: throw IllegalArgumentException("Unknown inline style tag: $tag")
            val linkTarget = if (style == InlineStyle.LINK) reader.readUtf8String() else null
            spans.add(
                InlineSpan(
                    startUtf16 = startUtf16,
                    endUtf16 = endUtf16,
                    style = style,
                    linkTarget = linkTarget
                )
            )
        }
        return spans
    }

    private class BufferReader(private val rawBytes: ByteArray) {
        private val buffer: ByteBuffer = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        private val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

        fun remaining(): Int = buffer.remaining()

        private fun requireRemaining(count: Int) {
            require(count >= 0 && buffer.remaining() >= count) {
                "Unexpected end of LNMB binary payload (need $count bytes, remaining ${buffer.remaining()})"
            }
        }

        fun readBytes(count: Int): ByteArray {
            requireRemaining(count)
            val out = ByteArray(count)
            buffer.get(out)
            return out
        }

        fun readU8(): Int {
            requireRemaining(1)
            return buffer.get().toInt() and 0xFF
        }

        fun readU16(): Int {
            requireRemaining(2)
            return buffer.short.toInt() and 0xFFFF
        }

        fun readI64(): Long {
            requireRemaining(8)
            return buffer.long
        }

        fun readNonNegativeU32(name: String): Int {
            requireRemaining(4)
            val raw = buffer.int.toLong() and 0xFFFF_FFFFL
            require(raw <= Int.MAX_VALUE.toLong()) { "$name exceeds Int.MAX_VALUE: $raw" }
            return raw.toInt()
        }

        fun readCount(name: String, maxAllowed: Int): Int {
            val value = readNonNegativeU32(name)
            require(value <= maxAllowed) { "$name ($value) exceeds safety limit ($maxAllowed)" }
            return value
        }

        fun readUtf8String(): String {
            val byteLen = readNonNegativeU32("stringByteLen")
            if (byteLen == 0) return ""
            requireRemaining(byteLen)
            val startPos = buffer.position()
            buffer.position(startPos + byteLen)
            return try {
                utf8Decoder.reset()
                utf8Decoder.decode(ByteBuffer.wrap(rawBytes, startPos, byteLen)).toString()
            } catch (ex: CharacterCodingException) {
                throw IllegalArgumentException("Invalid UTF-8 string in LNMB binary payload", ex)
            }
        }
    }
}
