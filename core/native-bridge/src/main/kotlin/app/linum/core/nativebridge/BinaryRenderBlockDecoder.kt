package app.linum.core.nativebridge

import app.linum.core.model.AccentKind
import app.linum.core.model.FracStyle
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.MathNode
import app.linum.core.model.MathTextStyle
import app.linum.core.model.MatrixKind
import app.linum.core.model.RenderBlock
import app.linum.core.model.TableAlignment
import app.linum.core.model.TableCell
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Strict, bounds-checked little-endian decoder for `LNMB` v2 binary block payloads emitted by
 * `linum-parser::encode_blocks` over JNI.
 */
object BinaryRenderBlockDecoder {
    private val MAGIC = byteArrayOf('L'.code.toByte(), 'N'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())
    private const val WIRE_VERSION: Int = 2

    private const val KIND_HEADING: Int = 1
    private const val KIND_PARAGRAPH: Int = 2
    private const val KIND_CODE_BLOCK: Int = 3
    private const val KIND_BLOCK_QUOTE: Int = 4
    private const val KIND_LIST_ITEM: Int = 5
    private const val KIND_THEMATIC_BREAK: Int = 6
    private const val KIND_TABLE: Int = 7
    private const val KIND_MATH_BLOCK: Int = 8

    private const val MATH_TAG_ROW: Int = 1
    private const val MATH_TAG_ATOM: Int = 2
    private const val MATH_TAG_SPACE: Int = 3
    private const val MATH_TAG_FRAC: Int = 4
    private const val MATH_TAG_SQRT: Int = 5
    private const val MATH_TAG_SCRIPTS: Int = 6
    private const val MATH_TAG_BIG_OP: Int = 7
    private const val MATH_TAG_DELIMITED: Int = 8
    private const val MATH_TAG_ACCENT: Int = 9
    private const val MATH_TAG_MATRIX: Int = 10
    private const val MATH_TAG_FALLBACK: Int = 11
    private const val MATH_TAG_TAGGED: Int = 12

    private const val MATH_SCRIPTS_HAS_SUB: Int = 0b0001
    private const val MATH_SCRIPTS_HAS_SUP: Int = 0b0010
    private const val MATH_SCRIPTS_LIMITS: Int = 0b0100
    private const val MATH_SCRIPTS_ALLOWED: Int = MATH_SCRIPTS_HAS_SUB or MATH_SCRIPTS_HAS_SUP or MATH_SCRIPTS_LIMITS

    private const val MAX_MATH_AST_DEPTH: Int = 32
    private const val MAX_MATH_AST_NODES: Int = 2_048
    private const val MAX_MATH_MATRIX_ROWS: Int = 64
    private const val MAX_MATH_MATRIX_COLS: Int = 32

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

            KIND_MATH_BLOCK -> {
                val latex = reader.readUtf8String()
                val ast = decodeMathNode(reader)
                RenderBlock.MathBlock(
                    latex = latex,
                    ast = ast,
                    startLine = startLine,
                    endLine = endLine
                )
            }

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
            val mathAst = if (style == InlineStyle.MATH) decodeMathNode(reader) else null
            spans.add(
                InlineSpan(
                    startUtf16 = startUtf16,
                    endUtf16 = endUtf16,
                    style = style,
                    linkTarget = linkTarget,
                    mathAst = mathAst
                )
            )
        }
        return spans
    }

    private fun decodeMathNode(reader: BufferReader): MathNode {
        val counter = IntArray(1)
        return decodeMathNodeRecursive(reader, depth = 0, nodeCounter = counter)
    }

    private fun decodeMathNodeRecursive(reader: BufferReader, depth: Int, nodeCounter: IntArray): MathNode {
        require(depth <= MAX_MATH_AST_DEPTH) { "Math AST depth ($depth) exceeds safety limit ($MAX_MATH_AST_DEPTH)" }
        nodeCounter[0] += 1
        require(nodeCounter[0] <= MAX_MATH_AST_NODES) {
            "Math AST node count (${nodeCounter[0]}) exceeds safety limit ($MAX_MATH_AST_NODES)"
        }
        return when (val tag = reader.readU8()) {
            MATH_TAG_ROW -> {
                val count = reader.readU16()
                require(count <= MAX_MATH_AST_NODES) { "Math row count ($count) exceeds safety limit" }
                val items = ArrayList<MathNode>(minOf(count, 32))
                repeat(count) {
                    items.add(decodeMathNodeRecursive(reader, depth + 1, nodeCounter))
                }
                MathNode.Row(items)
            }

            MATH_TAG_ATOM -> {
                val styleTag = reader.readU8()
                val style = MathTextStyle.fromWireTag(styleTag)
                    ?: throw IllegalArgumentException("Unknown math text style tag: $styleTag")
                MathNode.Atom(text = reader.readUtf8String(), style = style)
            }

            MATH_TAG_SPACE -> MathNode.Space(widthEmHundredths = reader.readI16())

            MATH_TAG_FRAC -> {
                val styleTag = reader.readU8()
                val style = FracStyle.fromWireTag(styleTag)
                    ?: throw IllegalArgumentException("Unknown math frac style tag: $styleTag")
                val numerator = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                val denominator = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                MathNode.Frac(numerator = numerator, denominator = denominator, style = style)
            }

            MATH_TAG_SQRT -> {
                val hasIndex = reader.readU8()
                require(hasIndex == 0 || hasIndex == 1) { "Math sqrt hasIndex must be 0 or 1, got $hasIndex" }
                val index = if (hasIndex == 1) decodeMathNodeRecursive(reader, depth + 1, nodeCounter) else null
                val radicand = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                MathNode.Sqrt(index = index, radicand = radicand)
            }

            MATH_TAG_SCRIPTS -> {
                val flags = reader.readU8()
                require((flags and MATH_SCRIPTS_ALLOWED.inv()) == 0) {
                    "Unknown math scripts flags: 0x${flags.toString(16)}"
                }
                val base = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                val sub = if ((flags and MATH_SCRIPTS_HAS_SUB) != 0) {
                    decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                } else {
                    null
                }
                val sup = if ((flags and MATH_SCRIPTS_HAS_SUP) != 0) {
                    decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                } else {
                    null
                }
                val limits = (flags and MATH_SCRIPTS_LIMITS) != 0
                MathNode.Scripts(base = base, sub = sub, sup = sup, limits = limits)
            }

            MATH_TAG_BIG_OP -> {
                val limitsByte = reader.readU8()
                require(limitsByte == 0 || limitsByte == 1) {
                    "Math BigOp limitsInDisplay must be 0 or 1, got $limitsByte"
                }
                MathNode.BigOp(symbol = reader.readUtf8String(), limitsInDisplay = limitsByte == 1)
            }

            MATH_TAG_DELIMITED -> {
                val left = reader.readUtf8String()
                val right = reader.readUtf8String()
                val body = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                MathNode.Delimited(left = left, right = right, body = body)
            }

            MATH_TAG_ACCENT -> {
                val kindTag = reader.readU8()
                val kind = AccentKind.fromWireTag(kindTag)
                    ?: throw IllegalArgumentException("Unknown math accent tag: $kindTag")
                val body = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                MathNode.Accent(kind = kind, body = body)
            }

            MATH_TAG_MATRIX -> {
                val kindTag = reader.readU8()
                val kind = MatrixKind.fromWireTag(kindTag)
                    ?: throw IllegalArgumentException("Unknown math matrix kind tag: $kindTag")
                val rowCount = reader.readU8()
                require(rowCount <= MAX_MATH_MATRIX_ROWS) { "Math matrix rows ($rowCount) exceeds safety limit" }
                val rows = ArrayList<List<MathNode>>(rowCount)
                repeat(rowCount) {
                    val colCount = reader.readU8()
                    require(colCount <= MAX_MATH_MATRIX_COLS) { "Math matrix cols ($colCount) exceeds safety limit" }
                    val row = ArrayList<MathNode>(colCount)
                    repeat(colCount) {
                        row.add(decodeMathNodeRecursive(reader, depth + 1, nodeCounter))
                    }
                    rows.add(row)
                }
                MathNode.Matrix(kind = kind, rows = rows)
            }

            MATH_TAG_FALLBACK -> MathNode.Fallback(raw = reader.readUtf8String())

            MATH_TAG_TAGGED -> {
                val starredByte = reader.readU8()
                require(starredByte == 0 || starredByte == 1) {
                    "Math Tagged starred must be 0 or 1, got $starredByte"
                }
                val body = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                val tag = decodeMathNodeRecursive(reader, depth + 1, nodeCounter)
                MathNode.Tagged(body = body, tag = tag, starred = starredByte == 1)
            }

            else -> throw IllegalArgumentException("Unknown math AST node tag: $tag")
        }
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

        fun readI16(): Int {
            requireRemaining(2)
            return buffer.short.toInt()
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
