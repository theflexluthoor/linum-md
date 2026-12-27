//! Single-pass, event-driven `CommonMark` + GFM parser producing virtualized render blocks,
//! inline UTF-16 spans, Table of Contents entries, and compact binary wire encoding for
//! **Linum MD**.

#![forbid(unsafe_code)]

mod codec;
mod latex_delims;
mod model;
mod parser;

pub use codec::{
    CodecError, MAX_DECODE_BLOCKS, MAX_DECODE_SPANS, MAX_DECODE_TABLE_CELLS, WIRE_MAGIC,
    WIRE_VERSION, decode_blocks, encode_blocks,
};
pub use linum_math::{AccentKind, FracStyle, MathCodecError, MathNode, MathTextStyle, MatrixKind};
pub use model::{
    BlockKind, InlineSpan, InlineStyle, RenderBlock, TableAlignment, TableCell, TocEntry,
    extract_toc, find_block_for_line,
};
pub use parser::{parse_blocks, parse_document};
