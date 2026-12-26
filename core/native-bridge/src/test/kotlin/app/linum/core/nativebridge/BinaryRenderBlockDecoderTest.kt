package app.linum.core.nativebridge

import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle
import app.linum.core.model.MathNode
import app.linum.core.model.MathTextStyle
import app.linum.core.model.RenderBlock
import app.linum.core.model.TableAlignment
import app.linum.core.model.TableCell
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BinaryRenderBlockDecoderTest {

    @Test
    fun decodesGoldenWireVectorMatchingRustCodec() {
        // Byte-for-byte mirror of `GOLDEN_LNMB_V2` in `rust/crates/linum-parser/src/codec.rs`.
        val golden = byteArrayOf(
            // Header: "LNMB", version=2, flags=0, block_count=4
            'L'.code.toByte(), 'N'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(),
            2, 0, 0, 0, 4, 0, 0, 0,
            // Block 0: Heading(level=2, lines 0..0, text="Hi 🌿", spans=0)
            1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 7, 0, 0, 0,
            'H'.code.toByte(), 'i'.code.toByte(), ' '.code.toByte(),
            0xF0.toByte(), 0x9F.toByte(), 0x8C.toByte(), 0xBF.toByte(),
            0, 0, 0, 0,
            // Block 1: Paragraph(lines 2..2, text="Go x", spans=2 [Link 0..2, Math 3..4])
            2, 2, 0, 0, 0, 2, 0, 0, 0, 4, 0, 0, 0,
            'G'.code.toByte(), 'o'.code.toByte(), ' '.code.toByte(), 'x'.code.toByte(),
            2, 0, 0, 0,
            0, 0, 0, 0, 2, 0, 0, 0, 5, 12, 0, 0, 0,
            'h'.code.toByte(), 't'.code.toByte(), 't'.code.toByte(), 'p'.code.toByte(),
            's'.code.toByte(), ':'.code.toByte(), '/'.code.toByte(), '/'.code.toByte(),
            'a'.code.toByte(), '.'.code.toByte(), 'i'.code.toByte(), 'o'.code.toByte(),
            3, 0, 0, 0, 4, 0, 0, 0, 6, 2, 2, 1, 0, 0, 0, 'x'.code.toByte(),
            // Block 2: ThematicBreak(lines 4..4)
            6, 4, 0, 0, 0, 4, 0, 0, 0,
            // Block 3: MathBlock(lines 6..8, latex="\pi", ast=Atom("π", Italic))
            8, 6, 0, 0, 0, 8, 0, 0, 0, 3, 0, 0, 0,
            '\\'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(),
            2, 2, 2, 0, 0, 0, 0xCF.toByte(), 0x80.toByte()
        )

        assertEquals(
            listOf(
                RenderBlock.Heading(level = 2, startLine = 0, endLine = 0, text = "Hi 🌿"),
                RenderBlock.Paragraph(
                    startLine = 2,
                    endLine = 2,
                    text = "Go x",
                    spans = listOf(
                        InlineSpan(0, 2, InlineStyle.LINK, "https://a.io"),
                        InlineSpan(
                            3,
                            4,
                            InlineStyle.MATH,
                            mathAst = MathNode.Atom("x", MathTextStyle.ITALIC)
                        )
                    )
                ),
                RenderBlock.ThematicBreak(startLine = 4, endLine = 4),
                RenderBlock.MathBlock(
                    latex = "\\pi",
                    ast = MathNode.Atom("π", MathTextStyle.ITALIC),
                    startLine = 6,
                    endLine = 8
                )
            ),
            BinaryRenderBlockDecoder.decode(golden)
        )
    }

    @Test
    fun decodesAllEightBlockKindsAndEmptyDocument() {
        val empty = TestWireWriter().apply { writeHeader(blockCount = 0) }.toByteArray()
        assertEquals(emptyList<RenderBlock>(), BinaryRenderBlockDecoder.decode(empty))

        val stream = TestWireWriter().apply {
            writeHeader(blockCount = 8)

            // 1. Heading
            writeU8(1)
            writeU32(0)
            writeU32(0)
            writeU8(2)
            writeString("Лён 🌿")
            writeU32(0)

            // 2. Paragraph with Link + Strong
            writeU8(2)
            writeU32(2)
            writeU32(3)
            writeString("Go Linum")
            writeU32(2)
            writeU32(3)
            writeU32(8)
            writeU8(InlineStyle.STRONG.wireTag)
            writeU32(3)
            writeU32(8)
            writeU8(InlineStyle.LINK.wireTag)
            writeString("https://linum.app")

            // 3. CodeBlock (no spans on LNMB v2 wire)
            writeU8(3)
            writeU32(5)
            writeU32(7)
            writeString("rust")
            writeString("fn main() {}")

            // 4. BlockQuote
            writeU8(4)
            writeU32(9)
            writeU32(9)
            writeU8(2)
            writeString("Nested")
            writeU32(0)

            // 5. ListItem (ordered + checked checkbox)
            writeU8(5)
            writeU32(11)
            writeU32(11)
            writeU8(0b0111)
            writeU8(1)
            writeI64(3L)
            writeString("Task")
            writeU32(0)

            // 6. ThematicBreak
            writeU8(6)
            writeU32(13)
            writeU32(13)

            // 7. Table (2 cols x 2 rows)
            writeU8(7)
            writeU32(15)
            writeU32(18)
            writeU16(2)
            writeU16(2)
            writeU8(TableAlignment.LEFT.wireTag)
            writeU8(TableAlignment.RIGHT.wireTag)
            writeU32(4)
            writeU8(1)
            writeString("H1")
            writeU32(0)
            writeU8(1)
            writeString("H2")
            writeU32(0)
            writeU8(0)
            writeString("v1")
            writeU32(1)
            writeU32(0)
            writeU32(2)
            writeU8(InlineStyle.CODE.wireTag)
            writeU8(0)
            writeString("v2")
            writeU32(0)

            // 8. MathBlock
            writeU8(8)
            writeU32(20)
            writeU32(22)
            writeString("a")
            writeU8(2) // TAG_ATOM
            writeU8(MathTextStyle.ITALIC.wireTag)
            writeString("a")
        }.toByteArray()

        val blocks = BinaryRenderBlockDecoder.decode(stream)
        assertEquals(8, blocks.size)
        assertEquals(RenderBlock.Heading(2, 0, 0, "Лён 🌿"), blocks[0])
        assertEquals(
            RenderBlock.Paragraph(
                startLine = 2,
                endLine = 3,
                text = "Go Linum",
                spans = listOf(
                    InlineSpan(3, 8, InlineStyle.STRONG),
                    InlineSpan(3, 8, InlineStyle.LINK, "https://linum.app")
                )
            ),
            blocks[1]
        )
        assertEquals(RenderBlock.CodeBlock("rust", 5, 7, "fn main() {}"), blocks[2])
        assertEquals(RenderBlock.BlockQuote(2, 9, 9, "Nested"), blocks[3])
        assertEquals(RenderBlock.ListItem(true, 3L, 1, true, 11, 11, "Task"), blocks[4])
        assertEquals(RenderBlock.ThematicBreak(13, 13), blocks[5])
        assertEquals(
            RenderBlock.Table(
                alignments = listOf(TableAlignment.LEFT, TableAlignment.RIGHT),
                columnCount = 2,
                rowCount = 2,
                cells = listOf(
                    TableCell(true, "H1"),
                    TableCell(true, "H2"),
                    TableCell(false, "v1", listOf(InlineSpan(0, 2, InlineStyle.CODE))),
                    TableCell(false, "v2")
                ),
                startLine = 15,
                endLine = 18
            ),
            blocks[6]
        )
        assertEquals(
            RenderBlock.MathBlock(
                latex = "a",
                ast = MathNode.Atom("a", MathTextStyle.ITALIC),
                startLine = 20,
                endLine = 22
            ),
            blocks[7]
        )
    }

    @Test
    fun rejectsBadHeaderFlagsTrailingBytesLimitsAndUtf8Corruption() {
        assertRejects("NOPE".toByteArray())
        assertRejects(TestWireWriter().apply { writeHeader(version = 99, blockCount = 0) }.toByteArray())
        assertRejects(TestWireWriter().apply { writeHeader(flags = 1, blockCount = 0) }.toByteArray())
        assertRejects(TestWireWriter().apply { writeHeader(blockCount = 3) }.toByteArray())
        assertRejects(TestWireWriter().apply { writeHeader(blockCount = 200_001) }.toByteArray())
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 0)
                writeU8(0xAA) // trailing byte
            }.toByteArray()
        )
        // Unpaired UTF-8 surrogate (CESU-8: ED A0 80)
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(2)
                writeU32(0)
                writeU32(0)
                writeU32(3)
                writeRaw(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))
                writeU32(0)
            }.toByteArray()
        )
    }

    @Test
    fun rejectsDomainInvariantViolationsOnWire() {
        // endLine < startLine
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(6)
                writeU32(5)
                writeU32(4)
            }.toByteArray()
        )
        // Heading level 0
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(1)
                writeU32(0)
                writeU32(0)
                writeU8(0)
                writeString("Bad")
                writeU32(0)
            }.toByteArray()
        )
        // Span out of bounds against text.length
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(2)
                writeU32(0)
                writeU32(0)
                writeString("hi")
                writeU32(1)
                writeU32(0)
                writeU32(3)
                writeU8(InlineStyle.STRONG.wireTag)
            }.toByteArray()
        )
        // BlockQuote depth 0
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(4)
                writeU32(0)
                writeU32(0)
                writeU8(0)
                writeString("q")
                writeU32(0)
            }.toByteArray()
        )
        // ListItem unknown flags / checked without checkbox / negative ordinal
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(5)
                writeU32(0)
                writeU32(0)
                writeU8(0b0100) // checked without hasCheckbox
                writeU8(0)
                writeI64(0L)
                writeString("x")
                writeU32(0)
            }.toByteArray()
        )
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(5)
                writeU32(0)
                writeU32(0)
                writeU8(0b0001)
                writeU8(0)
                writeI64(-1L)
                writeString("x")
                writeU32(0)
            }.toByteArray()
        )
        // Table cellCount != columnCount * rowCount
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(7)
                writeU32(0)
                writeU32(1)
                writeU16(2)
                writeU16(2)
                writeU8(0)
                writeU8(0)
                writeU32(1)
                writeU8(1)
                writeString("c")
                writeU32(0)
            }.toByteArray()
        )
        // Table cell isHeader == 2
        assertRejects(
            // Table cell isHeader == 2
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(7)
                writeU32(0)
                writeU32(1)
                writeU16(1)
                writeU16(1)
                writeU8(0)
                writeU32(1)
                writeU8(2)
                writeString("c")
                writeU32(0)
            }.toByteArray()
        )
        // Over-deep MathBlock AST (> 32 levels)
        assertRejects(
            TestWireWriter().apply {
                writeHeader(blockCount = 1)
                writeU8(8)
                writeU32(0)
                writeU32(0)
                writeString("x")
                repeat(35) {
                    writeU8(1) // TAG_ROW
                    writeU16(1)
                }
                writeU8(2)
                writeU8(1)
                writeString("x")
            }.toByteArray()
        )
    }

    private fun assertRejects(payload: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) {
            BinaryRenderBlockDecoder.decode(payload)
        }
    }

    private class TestWireWriter {
        private val out = ByteArrayOutputStream()

        fun writeHeader(version: Int = 2, flags: Int = 0, blockCount: Int) {
            writeRaw("LNMB".toByteArray(StandardCharsets.US_ASCII))
            writeU16(version)
            writeU16(flags)
            writeU32(blockCount)
        }

        fun writeRaw(bytes: ByteArray) = out.write(bytes)

        fun writeU8(v: Int) = out.write(v and 0xFF)

        fun writeU16(v: Int) {
            val bytes = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
            writeRaw(bytes)
        }

        fun writeU32(v: Int) {
            val bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
            writeRaw(bytes)
        }

        fun writeI64(v: Long) {
            val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
            writeRaw(bytes)
        }

        fun writeString(s: String) {
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            writeU32(bytes.size)
            writeRaw(bytes)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
