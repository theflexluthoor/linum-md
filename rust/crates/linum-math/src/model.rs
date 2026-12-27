//! Typed, depth- and node-bounded LaTeX mathematical AST shared between Rust parsing and
//! native Android Skia rendering.

/// Maximum UTF-8 byte length accepted for a single LaTeX math expression before falling back
/// safely to a truncated [`MathNode::Fallback`].
pub const MAX_LATEX_INPUT_BYTES: usize = 32_768;

/// Maximum UTF-8 byte length retained inside a [`MathNode::Fallback`] raw preview string.
pub(crate) const MAX_FALLBACK_PREVIEW_BYTES: usize = 1_024;

/// Maximum nesting depth allowed in a parsed or wire-decoded [`MathNode`] tree.
pub const MAX_AST_DEPTH: usize = 32;

/// Maximum total AST nodes allowed inside a single formula (enforced on parse, encode, and decode).
pub const MAX_AST_NODES: usize = 2_048;

/// Maximum rows allowed in a single [`MathNode::Matrix`] environment.
pub const MAX_MATRIX_ROWS: usize = 64;

/// Maximum columns allowed in a single [`MathNode::Matrix`] row.
pub const MAX_MATRIX_COLS: usize = 32;

/// Typographic style and TeX spacing class of a leaf [`MathNode::Atom`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MathTextStyle {
    /// Upright serif (digits, operator names like `sin`, uppercase Greek, `\text{...}`).
    Normal = 1,
    /// Italic serif (single-letter Latin variables and lowercase Greek).
    Italic = 2,
    /// Bold upright serif (`\mathbf`, `\bm`).
    Bold = 3,
    /// Bold italic serif (`\boldsymbol` on variables).
    BoldItalic = 4,
    /// Monospace (`\mathtt`).
    Monospace = 5,
    /// Sans-serif (`\mathsf`).
    SansSerif = 6,
    /// Binary operator (`+`, `−`, `×`, `·`, `±`, `∪`, `∩`, ...); receives medium math space
    /// unless in unary position.
    BinaryOp = 7,
    /// Relational operator (`=`, `<`, `>`, `≤`, `≥`, `≠`, `∈`, `→`, `⇒`, ...); receives thick
    /// math space on both sides.
    Relation = 8,
    /// Mathematical punctuation (`,`, `;`, `:`); receives trailing thin space.
    Punctuation = 9,
}

impl MathTextStyle {
    /// Decodes a wire byte tag into a [`MathTextStyle`].
    pub fn from_wire(tag: u8) -> Option<Self> {
        match tag {
            1 => Some(Self::Normal),
            2 => Some(Self::Italic),
            3 => Some(Self::Bold),
            4 => Some(Self::BoldItalic),
            5 => Some(Self::Monospace),
            6 => Some(Self::SansSerif),
            7 => Some(Self::BinaryOp),
            8 => Some(Self::Relation),
            9 => Some(Self::Punctuation),
            _ => None,
        }
    }
}

/// Visual presentation style of a [`MathNode::Frac`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum FracStyle {
    /// Adapts to enclosing display/inline math style (`\frac`).
    Auto = 1,
    /// Forced display-style numerator/denominator (`\dfrac`).
    Display = 2,
    /// Forced compact inline-style numerator/denominator (`\tfrac`).
    Text = 3,
    /// Barless binomial stack (`\binom`, `\dbinom`, `\tbinom`, `\stackrel` / `\atop`).
    Binom = 4,
}

impl FracStyle {
    /// Decodes a wire byte tag into a [`FracStyle`].
    pub fn from_wire(tag: u8) -> Option<Self> {
        match tag {
            1 => Some(Self::Auto),
            2 => Some(Self::Display),
            3 => Some(Self::Text),
            4 => Some(Self::Binom),
            _ => None,
        }
    }
}

/// Vector accent or enclosure drawn above, below, or around a [`MathNode::Accent`] body.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum AccentKind {
    /// Circumflex / wide hat (`\hat`, `\widehat`).
    Hat = 1,
    /// Macron / overline (`\bar`, `\overline`).
    Bar = 2,
    /// Underline (`\underline`).
    Underline = 3,
    /// Rightward vector arrow (`\vec`, `\overrightarrow`).
    Vec = 4,
    /// Tilde / wide tilde (`\tilde`, `\widetilde`).
    Tilde = 5,
    /// Single derivative dot (`\dot`).
    Dot = 6,
    /// Double derivative dots (`\ddot`).
    Ddot = 7,
    /// Horizontal curly brace above (`\overbrace`).
    Overbrace = 8,
    /// Horizontal curly brace below (`\underbrace`).
    Underbrace = 9,
    /// Rectangular frame box (`\boxed`).
    Boxed = 10,
    /// Triple derivative dots (`\dddot`).
    Dddot = 11,
    /// Diagonal cancellation slash (`\cancel`).
    Cancel = 12,
}

impl AccentKind {
    /// Decodes a wire byte tag into an [`AccentKind`].
    pub fn from_wire(tag: u8) -> Option<Self> {
        match tag {
            1 => Some(Self::Hat),
            2 => Some(Self::Bar),
            3 => Some(Self::Underline),
            4 => Some(Self::Vec),
            5 => Some(Self::Tilde),
            6 => Some(Self::Dot),
            7 => Some(Self::Ddot),
            8 => Some(Self::Overbrace),
            9 => Some(Self::Underbrace),
            10 => Some(Self::Boxed),
            11 => Some(Self::Dddot),
            12 => Some(Self::Cancel),
            _ => None,
        }
    }
}

/// Delimiter and column-alignment preset for [`MathNode::Matrix`] environments.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MatrixKind {
    /// Undelimited centered grid (`matrix`, `smallmatrix`, `array`).
    Plain = 1,
    /// Parenthesized matrix (`pmatrix`).
    Paren = 2,
    /// Square-bracketed matrix (`bmatrix`).
    Bracket = 3,
    /// Curly-braced matrix (`Bmatrix`).
    Brace = 4,
    /// Single vertical bar determinant (`vmatrix`).
    Pipe = 5,
    /// Double vertical bar norm matrix (`Vmatrix`).
    DoublePipe = 6,
    /// Left-braced piecewise cases (`cases`, `dcases`).
    Cases = 7,
    /// Alternating right/left aligned multi-line equations (`aligned`, `align`, `align*`, `split`).
    Aligned = 8,
    /// Centered multi-line equation stack (`gathered`, `gather`, `gather*`).
    Gathered = 9,
}

impl MatrixKind {
    /// Decodes a wire byte tag into a [`MatrixKind`].
    pub fn from_wire(tag: u8) -> Option<Self> {
        match tag {
            1 => Some(Self::Plain),
            2 => Some(Self::Paren),
            3 => Some(Self::Bracket),
            4 => Some(Self::Brace),
            5 => Some(Self::Pipe),
            6 => Some(Self::DoublePipe),
            7 => Some(Self::Cases),
            8 => Some(Self::Aligned),
            9 => Some(Self::Gathered),
            _ => None,
        }
    }
}

/// Composable LaTeX mathematical AST node rendered natively on Skia `Canvas` and `PdfDocument`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum MathNode {
    /// Horizontal sequence of math nodes laid out along a shared baseline.
    Row(Vec<MathNode>),
    /// Styled leaf text or mathematical symbol atom.
    Atom {
        /// UTF-8 rendered text or Unicode mathematical symbol.
        text: String,
        /// Typographic style and spacing class.
        style: MathTextStyle,
    },
    /// Explicit horizontal math spacing in hundredths of an `em` (e.g., `\,` = 17, `\!` = -17).
    Space {
        /// Signed horizontal space in hundredths of an `em` (clamped by layout to `-100..=600`).
        width_em_hundredths: i16,
    },
    /// Vertical fraction or binomial stack.
    Frac {
        /// Numerator subtree.
        numerator: Box<MathNode>,
        /// Denominator subtree.
        denominator: Box<MathNode>,
        /// Visual presentation style.
        style: FracStyle,
    },
    /// Radical expression (`\sqrt{x}` or `\sqrt[n]{x}`).
    Sqrt {
        /// Optional root degree (`n` in `\sqrt[n]{x}`).
        index: Option<Box<MathNode>>,
        /// Expression inside the radical bar.
        radicand: Box<MathNode>,
    },
    /// Subscript, superscript, or upper/lower operator limits attached to a `base`.
    Scripts {
        /// Base expression receiving scripts or limits.
        base: Box<MathNode>,
        /// Optional subscript / lower limit.
        sub: Option<Box<MathNode>>,
        /// Optional superscript / upper limit.
        sup: Option<Box<MathNode>>,
        /// When `true`, display mode stacks `sub`/`sup` directly below/above `base`.
        limits: bool,
    },
    /// Large mathematical operator (`∑`, `∏`, `∫`, `lim`, `⋃`, ...).
    BigOp {
        /// Rendered Unicode glyph or operator name.
        symbol: String,
        /// Whether limits stack vertically in display mode by default (`true` for `\sum`, `false` for `\int`).
        limits_in_display: bool,
    },
    /// Stretched left/right vector delimiters wrapping a body (`\left( ... \right)`).
    Delimited {
        /// Left delimiter glyph (`"("`, `"["`, `"{"`, `"|"`, `"‖"`, `"⟨"`, `"⌊"`, `"⌈"`, or `""`).
        left: String,
        /// Right delimiter glyph (`")"`, `"]"`, `"}"`, `"|"`, `"‖"`, `"⟩"`, `"⌋"`, `"⌉"`, or `""`).
        right: String,
        /// Enclosed expression.
        body: Box<MathNode>,
    },
    /// Vector accent or frame drawn over, under, or around `body`.
    Accent {
        /// Accent geometry kind.
        kind: AccentKind,
        /// Accented expression.
        body: Box<MathNode>,
    },
    /// Rectangular matrix, piecewise cases, or multi-line aligned/gathered equations.
    Matrix {
        /// Delimiter and column-alignment preset.
        kind: MatrixKind,
        /// Row-major grid of cell expressions (bounded by [`MAX_MATRIX_ROWS`] x [`MAX_MATRIX_COLS`]).
        rows: Vec<Vec<MathNode>>,
    },
    /// Graceful plain-text fallback used when an expression exceeds depth/size safety bounds.
    Fallback {
        /// Bounded raw LaTeX text.
        raw: String,
    },
    /// Equation tagged with a flush-right label (`\tag{1}` or raw `\tag*{1}`).
    Tagged {
        /// Main equation subtree.
        body: Box<MathNode>,
        /// Tag label subtree.
        tag: Box<MathNode>,
        /// When `true`, renders `tag` verbatim without automatic surrounding parentheses.
        starred: bool,
    },
}

impl MathNode {
    /// Returns `true` iff every node in this subtree stays within `max_depth` nesting levels and
    /// total node count `<= max_nodes` (matching the binary wire encoder's exact invariants).
    pub(crate) fn validate_bounds(&self, max_depth: usize, max_nodes: usize) -> bool {
        let mut count = 0usize;
        self.visit_bounds(0, max_depth, &mut count, max_nodes)
            .is_some()
    }

    fn visit_bounds(
        &self,
        depth: usize,
        max_depth: usize,
        count: &mut usize,
        max_nodes: usize,
    ) -> Option<()> {
        if depth > max_depth {
            return None;
        }
        *count = count.checked_add(1)?;
        if *count > max_nodes {
            return None;
        }
        match self {
            Self::Row(items) => {
                for item in items {
                    item.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                }
            }
            Self::Frac {
                numerator,
                denominator,
                ..
            } => {
                numerator.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                denominator.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
            }
            Self::Sqrt { index, radicand } => {
                if let Some(idx) = index {
                    idx.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                }
                radicand.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
            }
            Self::Scripts { base, sub, sup, .. } => {
                base.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                if let Some(s) = sub {
                    s.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                }
                if let Some(s) = sup {
                    s.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                }
            }
            Self::Delimited { body, .. } | Self::Accent { body, .. } => {
                body.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
            }
            Self::Tagged { body, tag, .. } => {
                body.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                tag.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
            }
            Self::Matrix { rows, .. } => {
                if rows.len() > MAX_MATRIX_ROWS {
                    return None;
                }
                for row in rows {
                    if row.len() > MAX_MATRIX_COLS {
                        return None;
                    }
                    for cell in row {
                        cell.visit_bounds(depth + 1, max_depth, count, max_nodes)?;
                    }
                }
            }
            Self::Atom { .. } | Self::Space { .. } | Self::BigOp { .. } | Self::Fallback { .. } => {
            }
        }
        Some(())
    }
}
