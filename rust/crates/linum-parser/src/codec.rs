//! Compact, versioned, little-endian binary codec for transferring [`RenderBlock`] slices
//! across JNI in a single `ByteArray` without per-block JVM object allocation.

use linum_math::{MathCodecError, decode_math_node, encode_math_node};
use thiserror::Error;

use crate::model::{BlockKind, InlineSpan, InlineStyle, RenderBlock, TableAlignment, TableCell};

/// 4-byte wire format magic (`"LNMB"` – Linum Markdown Blocks).
pub const WIRE_MAGIC: [u8; 4] = *b"LNMB";

/// Current binary wire format version (`2`: adds `MathBlock` and inline `Math` AST payloads).
pub const WIRE_VERSION: u16 = 2;

const KIND_HEADING: u8 = 1;
const KIND_PARAGRAPH: u8 = 2;
const KIND_CODE_BLOCK: u8 = 3;
const KIND_BLOCK_QUOTE: u8 = 4;
const KIND_LIST_ITEM: u8 = 5;
const KIND_THEMATIC_BREAK: u8 = 6;
const KIND_TABLE: u8 = 7;
const KIND_MATH_BLOCK: u8 = 8;

const LIST_FLAG_ORDERED: u8 = 0b0001;
const LIST_FLAG_HAS_CHECKBOX: u8 = 0b0010;
const LIST_FLAG_CHECKED: u8 = 0b0100;
const LIST_FLAG_ALLOWED_MASK: u8 = LIST_FLAG_ORDERED | LIST_FLAG_HAS_CHECKBOX | LIST_FLAG_CHECKED;

/// Safety cap for encoded and decoded block count (guards against malformed length prefixes).
pub const MAX_DECODE_BLOCKS: usize = 200_000;

/// Safety cap for encoded and decoded inline spans per block or table cell.
pub const MAX_DECODE_SPANS: usize = 100_000;

/// Safety cap for encoded and decoded cells in a single table.
pub const MAX_DECODE_TABLE_CELLS: usize = 100_000;

/// Errors returned while encoding or decoding a binary block stream.
#[derive(Debug, Error, PartialEq, Eq)]
pub enum CodecError {
    /// Header magic bytes did not match [`WIRE_MAGIC`].
    #[error("invalid binary block magic")]
    InvalidMagic,

    /// Binary stream version is not supported by this decoder.
    #[error("unsupported wire version {0}")]
    UnsupportedVersion(u16),

    /// Header reserved flags were non-zero in wire version 2.
    #[error("unsupported wire flags 0x{0:04x}")]
    UnsupportedFlags(u16),

    /// Input buffer ended unexpectedly while reading a field.
    #[error("unexpected end of binary block payload")]
    UnexpectedEof,

    /// Unexpected unread bytes remained after decoding all declared blocks.
    #[error("trailing {0} unread bytes after binary block payload")]
    TrailingBytes(usize),

    /// Unknown block, inline style, or alignment tag encountered.
    #[error("invalid enum tag {0}")]
    InvalidTag(u8),

    /// Decoded UTF-8 string bytes were invalid.
    #[error("invalid UTF-8 string in binary payload")]
    InvalidUtf8,

    /// Declared collection length exceeded encoder/decoder safety cap.
    #[error("collection size {0} exceeds codec safety limit")]
    LimitExceeded(usize),

    /// An integer length, line anchor, or ordinal exceeded JVM-safe wire bounds.
    #[error("integer field `{0}` exceeds wire range")]
    IntegerOverflow(&'static str),

    /// An inline span violated `start_utf16 <= end_utf16 <= text_utf16_len`.
    #[error("inline span [{start_utf16}, {end_utf16}) out of bounds for text length {max_utf16}")]
    InvalidSpanRange {
        /// Span start offset in UTF-16 code units.
        start_utf16: u32,
        /// Span end offset in UTF-16 code units.
        end_utf16: u32,
        /// Owning text length in UTF-16 code units.
        max_utf16: usize,
    },

    /// A domain invariant failed validation during encode or decode.
    #[error("invalid field invariant: {0}")]
    InvalidField(&'static str),

    /// Embedded LaTeX math AST binary encoding or decoding failed.
    #[error("math AST wire error: {0}")]
    MathAst(#[from] MathCodecError),
}

/// Encodes `blocks` into a compact, validated little-endian `LNMB` v2 binary payload.
///
/// # Errors
/// Returns [`CodecError`] if any collection exceeds codec safety limits, an integer exceeds
/// JVM-compatible wire bounds, or a block/span/table invariant is violated.
pub fn encode_blocks(blocks: &[RenderBlock]) -> Result<Vec<u8>, CodecError> {
    if blocks.len() > MAX_DECODE_BLOCKS {
        return Err(CodecError::LimitExceeded(blocks.len()));
    }
    let block_count = checked_jvm_u32(blocks.len(), "block_count")?;

    let mut out = Vec::with_capacity(12 + blocks.len().saturating_mul(48));
    out.extend_from_slice(&WIRE_MAGIC);
    write_u16(&mut out, WIRE_VERSION);
    write_u16(&mut out, 0); // reserved flags
    write_u32(&mut out, block_count);

    for block in blocks {
        encode_block(&mut out, block)?;
    }
    Ok(out)
}

/// Decodes a binary block payload previously created by [`encode_blocks`].
///
/// # Errors
/// Returns [`CodecError`] on invalid magic, unsupported version/flags, truncated payload,
/// trailing bytes, invalid tags/UTF-8, safety limit violations, or domain invariant errors.
pub fn decode_blocks(bytes: &[u8]) -> Result<Vec<RenderBlock>, CodecError> {
    let mut reader = Reader::new(bytes);
    let magic = reader.read_exact(4)?;
    if magic != WIRE_MAGIC {
        return Err(CodecError::InvalidMagic);
    }
    let version = reader.read_u16()?;
    if version != WIRE_VERSION {
        return Err(CodecError::UnsupportedVersion(version));
    }
    let flags = reader.read_u16()?;
    if flags != 0 {
        return Err(CodecError::UnsupportedFlags(flags));
    }
    let block_count = reader.read_jvm_u32("block_count")?;
    if block_count > MAX_DECODE_BLOCKS {
        return Err(CodecError::LimitExceeded(block_count));
    }

    let mut blocks = Vec::with_capacity(block_count.min(1024));
    for _ in 0..block_count {
        blocks.push(decode_block(&mut reader)?);
    }
    if reader.remaining() != 0 {
        return Err(CodecError::TrailingBytes(reader.remaining()));
    }
    Ok(blocks)
}

fn encode_block(out: &mut Vec<u8>, block: &RenderBlock) -> Result<(), CodecError> {
    if block.end_line < block.start_line {
        return Err(CodecError::InvalidField("end_line < start_line"));
    }
    let start_line = checked_jvm_u32(block.start_line, "start_line")?;
    let end_line = checked_jvm_u32(block.end_line, "end_line")?;

    match &block.kind {
        BlockKind::Heading { level } => {
            validate_heading_level(*level)?;
            write_block_header(out, KIND_HEADING, start_line, end_line);
            out.push(*level);
            write_text_and_spans(out, &block.text, &block.spans)
        }
        BlockKind::Paragraph => {
            write_block_header(out, KIND_PARAGRAPH, start_line, end_line);
            write_text_and_spans(out, &block.text, &block.spans)
        }
        BlockKind::CodeBlock { language } => {
            if !block.spans.is_empty() {
                return Err(CodecError::InvalidField(
                    "code block must not contain inline spans",
                ));
            }
            write_block_header(out, KIND_CODE_BLOCK, start_line, end_line);
            write_string(out, language)?;
            write_string(out, &block.text)
        }
        BlockKind::BlockQuote { depth } => {
            validate_quote_depth(*depth)?;
            write_block_header(out, KIND_BLOCK_QUOTE, start_line, end_line);
            out.push(*depth);
            write_text_and_spans(out, &block.text, &block.spans)
        }
        BlockKind::ListItem {
            ordered,
            ordinal,
            depth,
            checked,
        } => {
            write_block_header(out, KIND_LIST_ITEM, start_line, end_line);
            encode_list_item(out, *ordered, *ordinal, *depth, *checked)?;
            write_text_and_spans(out, &block.text, &block.spans)
        }
        BlockKind::ThematicBreak => {
            if !block.text.is_empty() || !block.spans.is_empty() {
                return Err(CodecError::InvalidField(
                    "thematic break must have empty text and spans",
                ));
            }
            write_block_header(out, KIND_THEMATIC_BREAK, start_line, end_line);
            Ok(())
        }
        BlockKind::Table {
            alignments,
            column_count,
            row_count,
            cells,
        } => {
            if !block.text.is_empty() || !block.spans.is_empty() {
                return Err(CodecError::InvalidField(
                    "table block must have empty outer text and spans",
                ));
            }
            write_block_header(out, KIND_TABLE, start_line, end_line);
            encode_table(out, alignments, *column_count, *row_count, cells)
        }
        BlockKind::MathBlock { ast } => {
            if !block.spans.is_empty() {
                return Err(CodecError::InvalidField(
                    "math block must not contain inline spans",
                ));
            }
            write_block_header(out, KIND_MATH_BLOCK, start_line, end_line);
            write_string(out, &block.text)?;
            encode_math_node(out, ast)?;
            Ok(())
        }
    }
}

fn write_block_header(out: &mut Vec<u8>, kind_tag: u8, start_line: u32, end_line: u32) {
    out.push(kind_tag);
    write_u32(out, start_line);
    write_u32(out, end_line);
}

fn write_text_and_spans(
    out: &mut Vec<u8>,
    text: &str,
    spans: &[InlineSpan],
) -> Result<(), CodecError> {
    write_string(out, text)?;
    let max_utf16 = text.encode_utf16().count();
    write_spans(out, spans, max_utf16)
}

fn encode_list_item(
    out: &mut Vec<u8>,
    ordered: bool,
    ordinal: u64,
    depth: u8,
    checked: Option<bool>,
) -> Result<(), CodecError> {
    validate_list_ordinal(ordered, ordinal)?;
    let mut flags: u8 = 0;
    if ordered {
        flags |= LIST_FLAG_ORDERED;
    }
    if let Some(is_checked) = checked {
        flags |= LIST_FLAG_HAS_CHECKBOX;
        if is_checked {
            flags |= LIST_FLAG_CHECKED;
        }
    }
    out.push(flags);
    out.push(depth);
    write_u64(out, ordinal);
    Ok(())
}

fn encode_table(
    out: &mut Vec<u8>,
    alignments: &[TableAlignment],
    column_count: u16,
    row_count: u16,
    cells: &[TableCell],
) -> Result<(), CodecError> {
    if alignments.len() != usize::from(column_count) {
        return Err(CodecError::InvalidField(
            "table alignments length != column_count",
        ));
    }
    let expected_cells = expected_table_cells(column_count, row_count)?;
    if cells.len() != expected_cells {
        return Err(CodecError::InvalidField(
            "table cells length != column_count * row_count",
        ));
    }
    if cells.len() > MAX_DECODE_TABLE_CELLS {
        return Err(CodecError::LimitExceeded(cells.len()));
    }

    write_u16(out, column_count);
    write_u16(out, row_count);
    for alignment in alignments {
        out.push(*alignment as u8);
    }
    let cell_count = checked_jvm_u32(cells.len(), "cell_count")?;
    write_u32(out, cell_count);
    for cell in cells {
        out.push(u8::from(cell.is_header));
        write_text_and_spans(out, &cell.text, &cell.spans)?;
    }
    Ok(())
}

fn decode_block(reader: &mut Reader<'_>) -> Result<RenderBlock, CodecError> {
    let kind_tag = reader.read_u8()?;
    let start_line = reader.read_jvm_u32("start_line")?;
    let end_line = reader.read_jvm_u32("end_line")?;
    if end_line < start_line {
        return Err(CodecError::InvalidField("end_line < start_line"));
    }

    match kind_tag {
        KIND_HEADING => {
            let level = reader.read_u8()?;
            validate_heading_level(level)?;
            decode_text_block(reader, BlockKind::Heading { level }, start_line, end_line)
        }
        KIND_PARAGRAPH => decode_text_block(reader, BlockKind::Paragraph, start_line, end_line),
        KIND_CODE_BLOCK => {
            let language = reader.read_string()?;
            let code = reader.read_string()?;
            Ok(RenderBlock {
                kind: BlockKind::CodeBlock { language },
                start_line,
                end_line,
                text: code,
                spans: Vec::new(),
            })
        }
        KIND_BLOCK_QUOTE => {
            let depth = reader.read_u8()?;
            validate_quote_depth(depth)?;
            decode_text_block(
                reader,
                BlockKind::BlockQuote { depth },
                start_line,
                end_line,
            )
        }
        KIND_LIST_ITEM => decode_list_item_block(reader, start_line, end_line),
        KIND_THEMATIC_BREAK => Ok(RenderBlock {
            kind: BlockKind::ThematicBreak,
            start_line,
            end_line,
            text: String::new(),
            spans: Vec::new(),
        }),
        KIND_TABLE => decode_table_block(reader, start_line, end_line),
        KIND_MATH_BLOCK => {
            let latex = reader.read_string()?;
            let ast = decode_math_node(reader.bytes, &mut reader.pos)?;
            Ok(RenderBlock {
                kind: BlockKind::MathBlock { ast },
                start_line,
                end_line,
                text: latex,
                spans: Vec::new(),
            })
        }
        other => Err(CodecError::InvalidTag(other)),
    }
}

fn decode_text_block(
    reader: &mut Reader<'_>,
    kind: BlockKind,
    start_line: usize,
    end_line: usize,
) -> Result<RenderBlock, CodecError> {
    let text = reader.read_string()?;
    let max_utf16 = text.encode_utf16().count();
    let spans = read_spans(reader, max_utf16)?;
    Ok(RenderBlock {
        kind,
        start_line,
        end_line,
        text,
        spans,
    })
}

fn decode_list_item_block(
    reader: &mut Reader<'_>,
    start_line: usize,
    end_line: usize,
) -> Result<RenderBlock, CodecError> {
    let flags = reader.read_u8()?;
    if (flags & !LIST_FLAG_ALLOWED_MASK) != 0 {
        return Err(CodecError::InvalidField("unknown list_item flags"));
    }
    let has_checkbox = (flags & LIST_FLAG_HAS_CHECKBOX) != 0;
    let is_checked = (flags & LIST_FLAG_CHECKED) != 0;
    if is_checked && !has_checkbox {
        return Err(CodecError::InvalidField(
            "list_item checked bit set without has_checkbox",
        ));
    }

    let depth = reader.read_u8()?;
    let ordinal = reader.read_u64()?;
    let ordered = (flags & LIST_FLAG_ORDERED) != 0;
    validate_list_ordinal(ordered, ordinal)?;
    let checked = if has_checkbox { Some(is_checked) } else { None };
    decode_text_block(
        reader,
        BlockKind::ListItem {
            ordered,
            ordinal,
            depth,
            checked,
        },
        start_line,
        end_line,
    )
}

fn decode_table_block(
    reader: &mut Reader<'_>,
    start_line: usize,
    end_line: usize,
) -> Result<RenderBlock, CodecError> {
    let column_count = reader.read_u16()?;
    let row_count = reader.read_u16()?;
    let mut alignments = Vec::with_capacity(usize::from(column_count));
    for _ in 0..column_count {
        let tag = reader.read_u8()?;
        let align = TableAlignment::from_wire(tag).ok_or(CodecError::InvalidTag(tag))?;
        alignments.push(align);
    }
    let cell_count = reader.read_jvm_u32("cell_count")?;
    if cell_count > MAX_DECODE_TABLE_CELLS {
        return Err(CodecError::LimitExceeded(cell_count));
    }
    let expected_cells = expected_table_cells(column_count, row_count)?;
    if cell_count != expected_cells {
        return Err(CodecError::InvalidField(
            "table cell_count != column_count * row_count",
        ));
    }
    let mut cells = Vec::with_capacity(cell_count.min(256));
    for _ in 0..cell_count {
        let is_header = match reader.read_u8()? {
            0 => false,
            1 => true,
            _ => return Err(CodecError::InvalidField("table cell is_header must be 0|1")),
        };
        let text = reader.read_string()?;
        let max_utf16 = text.encode_utf16().count();
        let spans = read_spans(reader, max_utf16)?;
        cells.push(TableCell {
            is_header,
            text,
            spans,
        });
    }
    Ok(RenderBlock {
        kind: BlockKind::Table {
            alignments,
            column_count,
            row_count,
            cells,
        },
        start_line,
        end_line,
        text: String::new(),
        spans: Vec::new(),
    })
}

fn write_spans(
    out: &mut Vec<u8>,
    spans: &[InlineSpan],
    max_utf16: usize,
) -> Result<(), CodecError> {
    if spans.len() > MAX_DECODE_SPANS {
        return Err(CodecError::LimitExceeded(spans.len()));
    }
    let count = checked_jvm_u32(spans.len(), "span_count")?;
    write_u32(out, count);
    for span in spans {
        validate_span_bounds(span.start_utf16, span.end_utf16, max_utf16)?;
        if span.style != InlineStyle::Link && span.link_target.is_some() {
            return Err(CodecError::InvalidField(
                "non-link span must not have link_target",
            ));
        }
        if span.style != InlineStyle::Math && span.math_ast.is_some() {
            return Err(CodecError::InvalidField(
                "non-math span must not have math_ast",
            ));
        }
        if span.style == InlineStyle::Math && span.math_ast.is_none() {
            return Err(CodecError::InvalidField("math span must carry math_ast"));
        }
        write_u32(out, span.start_utf16);
        write_u32(out, span.end_utf16);
        out.push(span.style as u8);
        if span.style == InlineStyle::Link {
            write_string(out, span.link_target.as_deref().unwrap_or(""))?;
        }
        if let Some(ast) = &span.math_ast {
            encode_math_node(out, ast)?;
        }
    }
    Ok(())
}

fn read_spans(reader: &mut Reader<'_>, max_utf16: usize) -> Result<Vec<InlineSpan>, CodecError> {
    let count = reader.read_jvm_u32("span_count")?;
    if count > MAX_DECODE_SPANS {
        return Err(CodecError::LimitExceeded(count));
    }
    let mut spans = Vec::with_capacity(count.min(64));
    for _ in 0..count {
        let start_utf16 = reader.read_jvm_u32_raw("start_utf16")?;
        let end_utf16 = reader.read_jvm_u32_raw("end_utf16")?;
        validate_span_bounds(start_utf16, end_utf16, max_utf16)?;
        let tag = reader.read_u8()?;
        let style = InlineStyle::from_wire(tag).ok_or(CodecError::InvalidTag(tag))?;
        let link_target = if style == InlineStyle::Link {
            Some(reader.read_string()?)
        } else {
            None
        };
        let math_ast = if style == InlineStyle::Math {
            Some(decode_math_node(reader.bytes, &mut reader.pos)?)
        } else {
            None
        };
        spans.push(InlineSpan {
            start_utf16,
            end_utf16,
            style,
            link_target,
            math_ast,
        });
    }
    Ok(spans)
}

fn validate_heading_level(level: u8) -> Result<(), CodecError> {
    if (1..=6).contains(&level) {
        Ok(())
    } else {
        Err(CodecError::InvalidField("heading level must be 1..=6"))
    }
}

fn validate_quote_depth(depth: u8) -> Result<(), CodecError> {
    if depth >= 1 {
        Ok(())
    } else {
        Err(CodecError::InvalidField("blockquote depth must be >= 1"))
    }
}

fn validate_list_ordinal(ordered: bool, ordinal: u64) -> Result<(), CodecError> {
    if !ordered && ordinal != 0 {
        return Err(CodecError::InvalidField(
            "unordered list_item ordinal must be 0",
        ));
    }
    if i64::try_from(ordinal).is_err() {
        return Err(CodecError::IntegerOverflow("ordinal"));
    }
    Ok(())
}

fn validate_span_bounds(
    start_utf16: u32,
    end_utf16: u32,
    max_utf16: usize,
) -> Result<(), CodecError> {
    let end_usize = usize::try_from(end_utf16).map_err(|_| CodecError::InvalidSpanRange {
        start_utf16,
        end_utf16,
        max_utf16,
    })?;
    if start_utf16 > end_utf16 || end_usize > max_utf16 || i32::try_from(end_utf16).is_err() {
        return Err(CodecError::InvalidSpanRange {
            start_utf16,
            end_utf16,
            max_utf16,
        });
    }
    Ok(())
}

fn expected_table_cells(column_count: u16, row_count: u16) -> Result<usize, CodecError> {
    usize::from(column_count)
        .checked_mul(usize::from(row_count))
        .ok_or(CodecError::IntegerOverflow("table_cells"))
}

fn checked_jvm_u32(value: usize, field: &'static str) -> Result<u32, CodecError> {
    let as_i32 = i32::try_from(value).map_err(|_| CodecError::IntegerOverflow(field))?;
    u32::try_from(as_i32).map_err(|_| CodecError::IntegerOverflow(field))
}

fn write_string(out: &mut Vec<u8>, value: &str) -> Result<(), CodecError> {
    let bytes = value.as_bytes();
    let len = checked_jvm_u32(bytes.len(), "string_byte_len")?;
    write_u32(out, len);
    out.extend_from_slice(bytes);
    Ok(())
}

fn write_u16(out: &mut Vec<u8>, value: u16) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn write_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn write_u64(out: &mut Vec<u8>, value: u64) {
    out.extend_from_slice(&value.to_le_bytes());
}

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, pos: 0 }
    }

    fn remaining(&self) -> usize {
        self.bytes.len().saturating_sub(self.pos)
    }

    fn read_exact(&mut self, len: usize) -> Result<&'a [u8], CodecError> {
        let end = self.pos.checked_add(len).ok_or(CodecError::UnexpectedEof)?;
        if end > self.bytes.len() {
            return Err(CodecError::UnexpectedEof);
        }
        let slice = &self.bytes[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn read_u8(&mut self) -> Result<u8, CodecError> {
        Ok(self.read_exact(1)?[0])
    }

    fn read_u16(&mut self) -> Result<u16, CodecError> {
        let raw = self.read_exact(2)?;
        Ok(u16::from_le_bytes([raw[0], raw[1]]))
    }

    fn read_u32(&mut self) -> Result<u32, CodecError> {
        let raw = self.read_exact(4)?;
        Ok(u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]))
    }

    fn read_jvm_u32_raw(&mut self, field: &'static str) -> Result<u32, CodecError> {
        let raw = self.read_u32()?;
        if i32::try_from(raw).is_err() {
            return Err(CodecError::IntegerOverflow(field));
        }
        Ok(raw)
    }

    fn read_jvm_u32(&mut self, field: &'static str) -> Result<usize, CodecError> {
        let raw = self.read_jvm_u32_raw(field)?;
        usize::try_from(raw).map_err(|_| CodecError::IntegerOverflow(field))
    }

    fn read_u64(&mut self) -> Result<u64, CodecError> {
        let raw = self.read_exact(8)?;
        Ok(u64::from_le_bytes([
            raw[0], raw[1], raw[2], raw[3], raw[4], raw[5], raw[6], raw[7],
        ]))
    }

    fn read_string(&mut self) -> Result<String, CodecError> {
        let len = self.read_jvm_u32("string_byte_len")?;
        let raw = self.read_exact(len)?;
        std::str::from_utf8(raw)
            .map(ToOwned::to_owned)
            .map_err(|_| CodecError::InvalidUtf8)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::parse_blocks;

    /// Deterministic `LNMB` v2 golden byte vector mirrored identically in Kotlin
    /// (`BinaryRenderBlockDecoderTest.decodesGoldenWireVectorMatchingRustCodec`).
    const GOLDEN_LNMB_V2: &[u8] = &[
        // Header: "LNMB", version=2, flags=0, block_count=4
        b'L', b'N', b'M', b'B', 2, 0, 0, 0, 4, 0, 0, 0,
        // Block 0: Heading(level=2, lines 0..0, text="Hi 🌿", spans=0)
        1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 7, 0, 0, 0, b'H', b'i', b' ', 0xF0, 0x9F, 0x8C, 0xBF, 0, 0, 0,
        0,
        // Block 1: Paragraph(lines 2..2, text="Go x", spans=2 [Link 0..2 -> "https://a.io", Math 3..4 -> Atom("x", Italic)])
        2, 2, 0, 0, 0, 2, 0, 0, 0, 4, 0, 0, 0, b'G', b'o', b' ', b'x', 2, 0, 0, 0, 0, 0, 0, 0, 2, 0,
        0, 0, 5, 12, 0, 0, 0, b'h', b't', b't', b'p', b's', b':', b'/', b'/', b'a', b'.', b'i',
        b'o', 3, 0, 0, 0, 4, 0, 0, 0, 6, 2, 2, 1, 0, 0, 0, b'x',
        // Block 2: ThematicBreak(lines 4..4)
        6, 4, 0, 0, 0, 4, 0, 0, 0,
        // Block 3: MathBlock(lines 6..8, latex="\\pi", ast=Atom("π", Italic))
        8, 6, 0, 0, 0, 8, 0, 0, 0, 3, 0, 0, 0, b'\\', b'p', b'i', 2, 2, 2, 0, 0, 0, 0xCF, 0x80,
    ];

    #[test]
    fn golden_wire_vector_matches_rust_encode_and_decode_byte_for_byte() {
        let blocks = vec![
            RenderBlock {
                kind: BlockKind::Heading { level: 2 },
                start_line: 0,
                end_line: 0,
                text: "Hi 🌿".to_string(),
                spans: Vec::new(),
            },
            RenderBlock {
                kind: BlockKind::Paragraph,
                start_line: 2,
                end_line: 2,
                text: "Go x".to_string(),
                spans: vec![
                    InlineSpan {
                        start_utf16: 0,
                        end_utf16: 2,
                        style: InlineStyle::Link,
                        link_target: Some("https://a.io".to_string()),
                        math_ast: None,
                    },
                    InlineSpan {
                        start_utf16: 3,
                        end_utf16: 4,
                        style: InlineStyle::Math,
                        link_target: None,
                        math_ast: Some(linum_math::MathNode::Atom {
                            text: "x".to_string(),
                            style: linum_math::MathTextStyle::Italic,
                        }),
                    },
                ],
            },
            RenderBlock {
                kind: BlockKind::ThematicBreak,
                start_line: 4,
                end_line: 4,
                text: String::new(),
                spans: Vec::new(),
            },
            RenderBlock {
                kind: BlockKind::MathBlock {
                    ast: linum_math::MathNode::Atom {
                        text: "π".to_string(),
                        style: linum_math::MathTextStyle::Italic,
                    },
                },
                start_line: 6,
                end_line: 8,
                text: r"\pi".to_string(),
                spans: Vec::new(),
            },
        ];

        let encoded = encode_blocks(&blocks);
        assert_eq!(encoded.as_deref(), Ok(GOLDEN_LNMB_V2));
        assert_eq!(decode_blocks(GOLDEN_LNMB_V2), Ok(blocks));
    }

    #[test]
    fn roundtrips_all_markdown_block_kinds_and_empty_document() {
        assert_eq!(
            encode_blocks(&[]).and_then(|bytes| decode_blocks(&bytes)),
            Ok(Vec::new())
        );

        let md = "\
# Heading 🌿

Paragraph with **bold**, *italic*, ~~strike~~, `code`, and [link](https://linum.app).

> Outer quote
> > Nested quote

- [x] Checked
  - [ ] Unchecked
2. Second ordered

```kotlin
val x = 1
```

---

| Col A | Col B |
|:---:|---:|
| **v1** | $a^2 + b^2$ |

$$
\\sum_{i=1}^{n} i = \\frac{n(n+1)}{2}
$$
";

        let original = parse_blocks(md);
        let encoded = encode_blocks(&original);
        assert!(encoded.is_ok());
        if let Ok(bytes) = encoded {
            assert_eq!(decode_blocks(&bytes), Ok(original));
        }
    }

    #[test]
    fn rejects_header_framing_and_trailing_byte_corruption() {
        assert_eq!(decode_blocks(b"BAD!"), Err(CodecError::InvalidMagic));
        assert_eq!(
            decode_blocks(&[b'L', b'N', b'M', b'B', 99, 0, 0, 0, 0, 0, 0, 0]),
            Err(CodecError::UnsupportedVersion(99))
        );
        assert_eq!(
            decode_blocks(&[b'L', b'N', b'M', b'B', 2, 0, 1, 0, 0, 0, 0, 0]),
            Err(CodecError::UnsupportedFlags(1))
        );
        assert_eq!(
            decode_blocks(&[b'L', b'N', b'M', b'B', 2, 0, 0, 0, 5, 0, 0, 0]),
            Err(CodecError::UnexpectedEof)
        );
        // Trailing extra byte after 0 blocks
        assert_eq!(
            decode_blocks(&[b'L', b'N', b'M', b'B', 2, 0, 0, 0, 0, 0, 0, 0, 0xAA]),
            Err(CodecError::TrailingBytes(1))
        );
        // Block count exceeding safety cap
        let mut huge = Vec::from(*b"LNMB\x02\x00\x00\x00");
        huge.extend_from_slice(&200_001u32.to_le_bytes());
        assert_eq!(
            decode_blocks(&huge),
            Err(CodecError::LimitExceeded(200_001))
        );
    }

    #[test]
    fn rejects_domain_invariants_on_encode_and_decode() {
        // Span out of bounds on encode
        let bad_span = vec![RenderBlock {
            kind: BlockKind::Paragraph,
            start_line: 0,
            end_line: 0,
            text: "hi".to_string(),
            spans: vec![InlineSpan {
                start_utf16: 0,
                end_utf16: 3,
                style: InlineStyle::Strong,
                link_target: None,
                math_ast: None,
            }],
        }];
        assert_eq!(
            encode_blocks(&bad_span),
            Err(CodecError::InvalidSpanRange {
                start_utf16: 0,
                end_utf16: 3,
                max_utf16: 2,
            })
        );

        // Table cells length mismatch on encode
        let bad_table = vec![RenderBlock {
            kind: BlockKind::Table {
                alignments: vec![TableAlignment::Left, TableAlignment::Right],
                column_count: 2,
                row_count: 2,
                cells: Vec::new(),
            },
            start_line: 0,
            end_line: 2,
            text: String::new(),
            spans: Vec::new(),
        }];
        assert!(matches!(
            encode_blocks(&bad_table),
            Err(CodecError::InvalidField(_))
        ));

        // Heading level 0 on decode
        let bad_heading = [
            b'L', b'N', b'M', b'B', 2, 0, 0, 0, 1, 0, 0, 0, // header
            1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, // level=0
        ];
        assert!(matches!(
            decode_blocks(&bad_heading),
            Err(CodecError::InvalidField(_))
        ));

        // ListItem checked bit without has_checkbox on decode
        let bad_list = [
            b'L', b'N', b'M', b'B', 2, 0, 0, 0, 1, 0, 0, 0, // header
            5, 0, 0, 0, 0, 0, 0, 0, 0, 0b0100, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        ];
        assert!(matches!(
            decode_blocks(&bad_list),
            Err(CodecError::InvalidField(_))
        ));
    }
}
