//! Pure-Rust, zero-dependency, `#![forbid(unsafe_code)]` LaTeX math parser and bounded binary
//! AST codec for **Linum MD**.
//!
//! Converts TeX math expressions (`$...$` and `$$...$$`) into a compact, depth- and node-bounded
//! [`MathNode`] tree designed for native Skia `Canvas` and vector `PdfDocument` rendering without
//! `WebView`, JavaScript runtimes, or third-party math libraries.

#![forbid(unsafe_code)]

mod codec;
mod model;
mod parser;
mod symbols;

pub use codec::{MathCodecError, decode_math_node, decode_math_node_slice, encode_math_node};
pub use model::{
    AccentKind, FracStyle, MAX_AST_DEPTH, MAX_AST_NODES, MAX_LATEX_INPUT_BYTES, MAX_MATRIX_COLS,
    MAX_MATRIX_ROWS, MathNode, MathTextStyle, MatrixKind,
};
pub use parser::parse_latex;
