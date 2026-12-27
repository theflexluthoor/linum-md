//! Compact, little-endian, depth- and node-bounded binary wire codec for [`MathNode`] trees.
//!
//! Designed to be embedded inline inside `LNMB` v2 block payloads for zero extra JNI roundtrips
//! while enforcing identical structural limits on both Rust and Kotlin sides.

use std::fmt;

use crate::model::{
    AccentKind, FracStyle, MAX_AST_DEPTH, MAX_AST_NODES, MAX_MATRIX_COLS, MAX_MATRIX_ROWS,
    MathNode, MathTextStyle, MatrixKind,
};

const TAG_ROW: u8 = 1;
const TAG_ATOM: u8 = 2;
const TAG_SPACE: u8 = 3;
const TAG_FRAC: u8 = 4;
const TAG_SQRT: u8 = 5;
const TAG_SCRIPTS: u8 = 6;
const TAG_BIG_OP: u8 = 7;
const TAG_DELIMITED: u8 = 8;
const TAG_ACCENT: u8 = 9;
const TAG_MATRIX: u8 = 10;
const TAG_FALLBACK: u8 = 11;
const TAG_TAGGED: u8 = 12;

const SCRIPTS_FLAG_HAS_SUB: u8 = 0b0001;
const SCRIPTS_FLAG_HAS_SUP: u8 = 0b0010;
const SCRIPTS_FLAG_LIMITS: u8 = 0b0100;
const SCRIPTS_FLAG_ALLOWED: u8 = SCRIPTS_FLAG_HAS_SUB | SCRIPTS_FLAG_HAS_SUP | SCRIPTS_FLAG_LIMITS;

/// Errors returned while encoding or decoding a binary [`MathNode`] payload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MathCodecError {
    /// Input buffer ended before a complete node could be decoded.
    UnexpectedEof,
    /// Unknown AST node, style, accent, fraction, or matrix tag encountered.
    InvalidTag(u8),
    /// String payload contained invalid UTF-8 bytes.
    InvalidUtf8,
    /// Tree depth or node/matrix dimension exceeded safety limits.
    LimitExceeded(&'static str),
    /// String or collection length exceeded JVM-safe `i32` bounds.
    IntegerOverflow(&'static str),
    /// A structural flag invariant failed validation.
    InvalidField(&'static str),
}

impl fmt::Display for MathCodecError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnexpectedEof => f.write_str("unexpected end of math AST binary payload"),
            Self::InvalidTag(tag) => write!(f, "invalid math AST wire tag {tag}"),
            Self::InvalidUtf8 => f.write_str("invalid UTF-8 string in math AST payload"),
            Self::LimitExceeded(what) => write!(f, "math AST safety limit exceeded: {what}"),
            Self::IntegerOverflow(field) => write!(f, "math AST integer overflow: {field}"),
            Self::InvalidField(msg) => write!(f, "invalid math AST field: {msg}"),
        }
    }
}

impl std::error::Error for MathCodecError {}

/// Appends the binary representation of `node` into `out`, validating depth and node budgets.
///
/// # Errors
/// Returns [`MathCodecError`] if `node` exceeds [`MAX_AST_DEPTH`], [`MAX_AST_NODES`],
/// [`MAX_MATRIX_ROWS`], [`MAX_MATRIX_COLS`], or JVM string length bounds.
pub fn encode_math_node(out: &mut Vec<u8>, node: &MathNode) -> Result<(), MathCodecError> {
    let mut node_count = 0usize;
    encode_recursive(out, node, 0, &mut node_count)
}

/// Decodes a single [`MathNode`] starting at `*pos` inside `bytes`, advancing `*pos` to the first
/// byte after the decoded subtree.
///
/// # Errors
/// Returns [`MathCodecError`] on truncated input, invalid tags/UTF-8, unknown flags, or
/// depth/node/matrix budget violations.
pub fn decode_math_node(bytes: &[u8], pos: &mut usize) -> Result<MathNode, MathCodecError> {
    let mut reader = SliceReader { bytes, pos: *pos };
    let mut node_count = 0usize;
    let node = decode_recursive(&mut reader, 0, &mut node_count)?;
    *pos = reader.pos;
    Ok(node)
}

/// Decodes a standalone byte slice containing exactly one [`MathNode`] with no trailing bytes.
///
/// # Errors
/// Returns [`MathCodecError`] if decoding fails or unread bytes remain.
pub fn decode_math_node_slice(bytes: &[u8]) -> Result<MathNode, MathCodecError> {
    let mut pos = 0usize;
    let node = decode_math_node(bytes, &mut pos)?;
    if pos != bytes.len() {
        return Err(MathCodecError::InvalidField(
            "trailing unread bytes after math AST",
        ));
    }
    Ok(node)
}

fn encode_recursive(
    out: &mut Vec<u8>,
    node: &MathNode,
    depth: usize,
    node_count: &mut usize,
) -> Result<(), MathCodecError> {
    if depth > MAX_AST_DEPTH {
        return Err(MathCodecError::LimitExceeded("max_depth"));
    }
    *node_count = node_count
        .checked_add(1)
        .ok_or(MathCodecError::LimitExceeded("max_nodes"))?;
    if *node_count > MAX_AST_NODES {
        return Err(MathCodecError::LimitExceeded("max_nodes"));
    }

    match node {
        MathNode::Row(items) => encode_row(out, items, depth, node_count)?,
        MathNode::Atom { text, style } => {
            out.push(TAG_ATOM);
            out.push(*style as u8);
            write_string(out, text)?;
        }
        MathNode::Space {
            width_em_hundredths,
        } => {
            out.push(TAG_SPACE);
            out.extend_from_slice(&width_em_hundredths.to_le_bytes());
        }
        MathNode::Frac {
            numerator,
            denominator,
            style,
        } => {
            out.push(TAG_FRAC);
            out.push(*style as u8);
            encode_recursive(out, numerator, depth + 1, node_count)?;
            encode_recursive(out, denominator, depth + 1, node_count)?;
        }
        MathNode::Sqrt { index, radicand } => {
            encode_sqrt(out, index.as_deref(), radicand, depth, node_count)?;
        }
        MathNode::Scripts {
            base,
            sub,
            sup,
            limits,
        } => encode_scripts(
            out,
            &ScriptsRef {
                base,
                sub: sub.as_deref(),
                sup: sup.as_deref(),
                limits: *limits,
            },
            depth,
            node_count,
        )?,
        MathNode::BigOp {
            symbol,
            limits_in_display,
        } => {
            out.push(TAG_BIG_OP);
            out.push(u8::from(*limits_in_display));
            write_string(out, symbol)?;
        }
        MathNode::Delimited { left, right, body } => {
            out.push(TAG_DELIMITED);
            write_string(out, left)?;
            write_string(out, right)?;
            encode_recursive(out, body, depth + 1, node_count)?;
        }
        MathNode::Accent { kind, body } => {
            out.push(TAG_ACCENT);
            out.push(*kind as u8);
            encode_recursive(out, body, depth + 1, node_count)?;
        }
        MathNode::Matrix { kind, rows } => encode_matrix(out, *kind, rows, depth, node_count)?,
        MathNode::Fallback { raw } => {
            out.push(TAG_FALLBACK);
            write_string(out, raw)?;
        }
        MathNode::Tagged { body, tag, starred } => {
            encode_tagged(out, body, tag, *starred, depth, node_count)?;
        }
    }
    Ok(())
}

fn encode_tagged(
    out: &mut Vec<u8>,
    body: &MathNode,
    tag: &MathNode,
    starred: bool,
    depth: usize,
    node_count: &mut usize,
) -> Result<(), MathCodecError> {
    out.push(TAG_TAGGED);
    out.push(u8::from(starred));
    encode_recursive(out, body, depth + 1, node_count)?;
    encode_recursive(out, tag, depth + 1, node_count)
}

fn encode_row(
    out: &mut Vec<u8>,
    items: &[MathNode],
    depth: usize,
    node_count: &mut usize,
) -> Result<(), MathCodecError> {
    if items.len() > MAX_AST_NODES {
        return Err(MathCodecError::LimitExceeded("row_items"));
    }
    out.push(TAG_ROW);
    let len = u16::try_from(items.len()).map_err(|_| MathCodecError::LimitExceeded("row_items"))?;
    write_u16(out, len);
    for item in items {
        encode_recursive(out, item, depth + 1, node_count)?;
    }
    Ok(())
}

fn encode_sqrt(
    out: &mut Vec<u8>,
    index: Option<&MathNode>,
    radicand: &MathNode,
    depth: usize,
    node_count: &mut usize,
) -> Result<(), MathCodecError> {
    out.push(TAG_SQRT);
    out.push(u8::from(index.is_some()));
    if let Some(idx) = index {
        encode_recursive(out, idx, depth + 1, node_count)?;
    }
    encode_recursive(out, radicand, depth + 1, node_count)
}

struct ScriptsRef<'a> {
    base: &'a MathNode,
    sub: Option<&'a MathNode>,
    sup: Option<&'a MathNode>,
    limits: bool,
}

fn encode_scripts(
    out: &mut Vec<u8>,
    scripts: &ScriptsRef<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<(), MathCodecError> {
    out.push(TAG_SCRIPTS);
    let mut flags = 0u8;
    if scripts.sub.is_some() {
        flags |= SCRIPTS_FLAG_HAS_SUB;
    }
    if scripts.sup.is_some() {
        flags |= SCRIPTS_FLAG_HAS_SUP;
    }
    if scripts.limits {
        flags |= SCRIPTS_FLAG_LIMITS;
    }
    out.push(flags);
    encode_recursive(out, scripts.base, depth + 1, node_count)?;
    if let Some(s) = scripts.sub {
        encode_recursive(out, s, depth + 1, node_count)?;
    }
    if let Some(s) = scripts.sup {
        encode_recursive(out, s, depth + 1, node_count)?;
    }
    Ok(())
}

fn encode_matrix(
    out: &mut Vec<u8>,
    kind: MatrixKind,
    rows: &[Vec<MathNode>],
    depth: usize,
    node_count: &mut usize,
) -> Result<(), MathCodecError> {
    if rows.len() > MAX_MATRIX_ROWS {
        return Err(MathCodecError::LimitExceeded("matrix_rows"));
    }
    out.push(TAG_MATRIX);
    out.push(kind as u8);
    let row_count =
        u8::try_from(rows.len()).map_err(|_| MathCodecError::LimitExceeded("matrix_rows"))?;
    out.push(row_count);
    for row in rows {
        if row.len() > MAX_MATRIX_COLS {
            return Err(MathCodecError::LimitExceeded("matrix_cols"));
        }
        let col_count =
            u8::try_from(row.len()).map_err(|_| MathCodecError::LimitExceeded("matrix_cols"))?;
        out.push(col_count);
        for cell in row {
            encode_recursive(out, cell, depth + 1, node_count)?;
        }
    }
    Ok(())
}

fn decode_recursive(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    if depth > MAX_AST_DEPTH {
        return Err(MathCodecError::LimitExceeded("max_depth"));
    }
    *node_count = node_count
        .checked_add(1)
        .ok_or(MathCodecError::LimitExceeded("max_nodes"))?;
    if *node_count > MAX_AST_NODES {
        return Err(MathCodecError::LimitExceeded("max_nodes"));
    }

    let tag = reader.read_u8()?;
    match tag {
        TAG_ROW => decode_row(reader, depth, node_count),
        TAG_ATOM => {
            let style_tag = reader.read_u8()?;
            let style =
                MathTextStyle::from_wire(style_tag).ok_or(MathCodecError::InvalidTag(style_tag))?;
            let text = reader.read_string()?;
            Ok(MathNode::Atom { text, style })
        }
        TAG_SPACE => {
            let raw = reader.read_exact(2)?;
            Ok(MathNode::Space {
                width_em_hundredths: i16::from_le_bytes([raw[0], raw[1]]),
            })
        }
        TAG_FRAC => decode_frac(reader, depth, node_count),
        TAG_SQRT => decode_sqrt(reader, depth, node_count),
        TAG_SCRIPTS => decode_scripts(reader, depth, node_count),
        TAG_BIG_OP => decode_big_op(reader),
        TAG_DELIMITED => {
            let left = reader.read_string()?;
            let right = reader.read_string()?;
            let body = decode_recursive(reader, depth + 1, node_count)?;
            Ok(MathNode::Delimited {
                left,
                right,
                body: Box::new(body),
            })
        }
        TAG_ACCENT => {
            let kind_tag = reader.read_u8()?;
            let kind =
                AccentKind::from_wire(kind_tag).ok_or(MathCodecError::InvalidTag(kind_tag))?;
            let body = decode_recursive(reader, depth + 1, node_count)?;
            Ok(MathNode::Accent {
                kind,
                body: Box::new(body),
            })
        }
        TAG_MATRIX => decode_matrix(reader, depth, node_count),
        TAG_FALLBACK => Ok(MathNode::Fallback {
            raw: reader.read_string()?,
        }),
        TAG_TAGGED => decode_tagged(reader, depth, node_count),
        other => Err(MathCodecError::InvalidTag(other)),
    }
}

fn decode_frac(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    let style_tag = reader.read_u8()?;
    let style = FracStyle::from_wire(style_tag).ok_or(MathCodecError::InvalidTag(style_tag))?;
    let numerator = decode_recursive(reader, depth + 1, node_count)?;
    let denominator = decode_recursive(reader, depth + 1, node_count)?;
    Ok(MathNode::Frac {
        numerator: Box::new(numerator),
        denominator: Box::new(denominator),
        style,
    })
}

fn decode_big_op(reader: &mut SliceReader<'_>) -> Result<MathNode, MathCodecError> {
    let limits_in_display = match reader.read_u8()? {
        0 => false,
        1 => true,
        _ => {
            return Err(MathCodecError::InvalidField(
                "big_op limits_in_display must be 0|1",
            ));
        }
    };
    Ok(MathNode::BigOp {
        symbol: reader.read_string()?,
        limits_in_display,
    })
}

fn decode_tagged(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    let starred = match reader.read_u8()? {
        0 => false,
        1 => true,
        _ => return Err(MathCodecError::InvalidField("tagged starred must be 0|1")),
    };
    let body = decode_recursive(reader, depth + 1, node_count)?;
    let tag = decode_recursive(reader, depth + 1, node_count)?;
    Ok(MathNode::Tagged {
        body: Box::new(body),
        tag: Box::new(tag),
        starred,
    })
}

fn decode_row(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    let count = usize::from(reader.read_u16()?);
    if count > MAX_AST_NODES {
        return Err(MathCodecError::LimitExceeded("row_items"));
    }
    let mut items = Vec::with_capacity(count.min(32));
    for _ in 0..count {
        items.push(decode_recursive(reader, depth + 1, node_count)?);
    }
    Ok(MathNode::Row(items))
}

fn decode_sqrt(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    let has_index = match reader.read_u8()? {
        0 => false,
        1 => true,
        _ => return Err(MathCodecError::InvalidField("sqrt has_index must be 0|1")),
    };
    let index = if has_index {
        Some(Box::new(decode_recursive(reader, depth + 1, node_count)?))
    } else {
        None
    };
    let radicand = decode_recursive(reader, depth + 1, node_count)?;
    Ok(MathNode::Sqrt {
        index,
        radicand: Box::new(radicand),
    })
}

fn decode_scripts(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    let flags = reader.read_u8()?;
    if (flags & !SCRIPTS_FLAG_ALLOWED) != 0 {
        return Err(MathCodecError::InvalidField("unknown scripts flags"));
    }
    let base = decode_recursive(reader, depth + 1, node_count)?;
    let sub = if (flags & SCRIPTS_FLAG_HAS_SUB) != 0 {
        Some(Box::new(decode_recursive(reader, depth + 1, node_count)?))
    } else {
        None
    };
    let sup = if (flags & SCRIPTS_FLAG_HAS_SUP) != 0 {
        Some(Box::new(decode_recursive(reader, depth + 1, node_count)?))
    } else {
        None
    };
    let limits = (flags & SCRIPTS_FLAG_LIMITS) != 0;
    Ok(MathNode::Scripts {
        base: Box::new(base),
        sub,
        sup,
        limits,
    })
}

fn decode_matrix(
    reader: &mut SliceReader<'_>,
    depth: usize,
    node_count: &mut usize,
) -> Result<MathNode, MathCodecError> {
    let kind_tag = reader.read_u8()?;
    let kind = MatrixKind::from_wire(kind_tag).ok_or(MathCodecError::InvalidTag(kind_tag))?;
    let row_count = usize::from(reader.read_u8()?);
    if row_count > MAX_MATRIX_ROWS {
        return Err(MathCodecError::LimitExceeded("matrix_rows"));
    }
    let mut rows = Vec::with_capacity(row_count);
    for _ in 0..row_count {
        let col_count = usize::from(reader.read_u8()?);
        if col_count > MAX_MATRIX_COLS {
            return Err(MathCodecError::LimitExceeded("matrix_cols"));
        }
        let mut row = Vec::with_capacity(col_count);
        for _ in 0..col_count {
            row.push(decode_recursive(reader, depth + 1, node_count)?);
        }
        rows.push(row);
    }
    Ok(MathNode::Matrix { kind, rows })
}

fn write_u16(out: &mut Vec<u8>, value: u16) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn write_string(out: &mut Vec<u8>, value: &str) -> Result<(), MathCodecError> {
    let bytes = value.as_bytes();
    let as_i32 =
        i32::try_from(bytes.len()).map_err(|_| MathCodecError::IntegerOverflow("string_len"))?;
    let len = u32::try_from(as_i32).map_err(|_| MathCodecError::IntegerOverflow("string_len"))?;
    out.extend_from_slice(&len.to_le_bytes());
    out.extend_from_slice(bytes);
    Ok(())
}

struct SliceReader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> SliceReader<'a> {
    fn read_exact(&mut self, len: usize) -> Result<&'a [u8], MathCodecError> {
        let end = self
            .pos
            .checked_add(len)
            .ok_or(MathCodecError::UnexpectedEof)?;
        if end > self.bytes.len() {
            return Err(MathCodecError::UnexpectedEof);
        }
        let slice = &self.bytes[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn read_u8(&mut self) -> Result<u8, MathCodecError> {
        Ok(self.read_exact(1)?[0])
    }

    fn read_u16(&mut self) -> Result<u16, MathCodecError> {
        let raw = self.read_exact(2)?;
        Ok(u16::from_le_bytes([raw[0], raw[1]]))
    }

    fn read_u32_jvm(&mut self) -> Result<usize, MathCodecError> {
        let raw = self.read_exact(4)?;
        let v = u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
        if i32::try_from(v).is_err() {
            return Err(MathCodecError::IntegerOverflow("string_len"));
        }
        usize::try_from(v).map_err(|_| MathCodecError::IntegerOverflow("string_len"))
    }

    fn read_string(&mut self) -> Result<String, MathCodecError> {
        let len = self.read_u32_jvm()?;
        let raw = self.read_exact(len)?;
        std::str::from_utf8(raw)
            .map(ToOwned::to_owned)
            .map_err(|_| MathCodecError::InvalidUtf8)
    }
}
