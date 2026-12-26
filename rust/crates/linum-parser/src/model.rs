//! Rich intermediate representation for virtualized Markdown rendering,
//! Table of Contents extraction, and exact `ScrollAnchor` line mapping.

use linum_math::MathNode;

/// Inline formatting kind mirrored 1:1 across the binary JNI wire protocol.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum InlineStyle {
    /// Bold / strong emphasis (`**text**`).
    Strong = 1,
    /// Italic emphasis (`*text*`).
    Emphasis = 2,
    /// GFM strikethrough (`~~text~~`).
    Strikethrough = 3,
    /// Inline code span (`` `code` ``).
    Code = 4,
    /// Hyperlink (`[label](target)`).
    Link = 5,
    /// Inline LaTeX math expression (`$...$`).
    Math = 6,
}

impl InlineStyle {
    /// Decodes a wire tag into an [`InlineStyle`].
    pub fn from_wire(tag: u8) -> Option<Self> {
        match tag {
            1 => Some(Self::Strong),
            2 => Some(Self::Emphasis),
            3 => Some(Self::Strikethrough),
            4 => Some(Self::Code),
            5 => Some(Self::Link),
            6 => Some(Self::Math),
            _ => None,
        }
    }
}

/// Inline styled span addressed in UTF-16 code unit offsets within its owning text string.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InlineSpan {
    /// Inclusive start offset in UTF-16 code units.
    pub start_utf16: u32,
    /// Exclusive end offset in UTF-16 code units.
    pub end_utf16: u32,
    /// Inline formatting style.
    pub style: InlineStyle,
    /// Destination URL when `style == InlineStyle::Link` (`None` for all other styles).
    pub link_target: Option<String>,
    /// Pre-parsed LaTeX AST when `style == InlineStyle::Math` (`None` for all other styles).
    pub math_ast: Option<MathNode>,
}

/// Horizontal text alignment of a GFM table column.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TableAlignment {
    /// Default / unspecified alignment.
    None = 0,
    /// Left-aligned column (`:---`).
    Left = 1,
    /// Center-aligned column (`:---:`).
    Center = 2,
    /// Right-aligned column (`---:`).
    Right = 3,
}

impl TableAlignment {
    /// Decodes a wire tag into a [`TableAlignment`].
    pub fn from_wire(tag: u8) -> Option<Self> {
        match tag {
            0 => Some(Self::None),
            1 => Some(Self::Left),
            2 => Some(Self::Center),
            3 => Some(Self::Right),
            _ => None,
        }
    }
}

/// A single rendered cell inside a GFM [`BlockKind::Table`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TableCell {
    /// `true` if the cell belongs to the table header row.
    pub is_header: bool,
    /// Plain text content of the cell.
    pub text: String,
    /// Styled UTF-16 spans within `text`.
    pub spans: Vec<InlineSpan>,
}

/// Block-level semantic kind used by the virtualized Reader `RecyclerView`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BlockKind {
    /// ATX or Setext heading (`level` in `1..=6`).
    Heading {
        /// Heading level (`1..=6`).
        level: u8,
    },
    /// Standard prose paragraph.
    Paragraph,
    /// Fenced or indented code block.
    CodeBlock {
        /// Extracted info-string language identifier (e.g., `"rust"`, `"kotlin"`, or empty).
        language: String,
    },
    /// Block quotation with nesting depth (`1..=u8::MAX`).
    BlockQuote {
        /// One-based quote nesting level (`>` = 1, `> >` = 2, ...).
        depth: u8,
    },
    /// List item (unordered, ordered, nested, or GFM tasklist).
    ListItem {
        /// `true` for ordered lists (`1.`), `false` for unordered bullets (`-`, `*`, `+`).
        ordered: bool,
        /// Ordinal number when `ordered == true` (`0` otherwise).
        ordinal: u64,
        /// Zero-based list nesting depth (`0` for top-level list items).
        depth: u8,
        /// Checkbox state for GFM task list items (`Some(true)` = `[x]`, `Some(false)` = `[ ]`).
        checked: Option<bool>,
    },
    /// Horizontal rule (`---`, `***`, `___`).
    ThematicBreak,
    /// GFM table with column alignments and structured cells (row-major).
    Table {
        /// Column alignments (length equals `column_count`).
        alignments: Vec<TableAlignment>,
        /// Number of columns in the table.
        column_count: u16,
        /// Total number of rows (including header row).
        row_count: u16,
        /// Flattened row-major cell list (length equals `column_count * row_count`).
        cells: Vec<TableCell>,
    },
    /// Display-mode LaTeX mathematical block (`$$...$$`) with pre-parsed AST.
    MathBlock {
        /// Parsed LaTeX mathematical AST rendered natively in vector graphics.
        ast: MathNode,
    },
}

/// Flattened render block with exact zero-based source line anchors and inline styles.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RenderBlock {
    /// Block kind and structural metadata.
    pub kind: BlockKind,
    /// Inclusive zero-based start line in the Markdown source.
    pub start_line: usize,
    /// Inclusive zero-based end line in the Markdown source (`>= start_line`).
    pub end_line: usize,
    /// Rendered plain text payload (empty for `ThematicBreak` and `Table`).
    pub text: String,
    /// Inline formatting spans addressed in UTF-16 code units within `text`
    /// (empty for `CodeBlock`, `ThematicBreak`, and `Table`).
    pub spans: Vec<InlineSpan>,
}

/// Entry in a document's Table of Contents extracted from parsed headings.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TocEntry {
    /// Heading level (`1..=6`).
    pub heading_level: u8,
    /// Index into the `Vec<RenderBlock>` slice for instant `RecyclerView` scrolling.
    pub block_index: usize,
    /// Zero-based source line index for instant Read <-> Edit anchoring.
    pub start_line: usize,
    /// Plain heading title text.
    pub title: String,
}

/// Extracts a flat Table of Contents from parsed [`RenderBlock`] entries.
pub fn extract_toc(blocks: &[RenderBlock]) -> Vec<TocEntry> {
    let mut toc = Vec::new();
    for (idx, block) in blocks.iter().enumerate() {
        if let BlockKind::Heading { level } = block.kind {
            toc.push(TocEntry {
                heading_level: level,
                block_index: idx,
                start_line: block.start_line,
                title: block.text.clone(),
            });
        }
    }
    toc
}

/// Locates the index of the [`RenderBlock`] corresponding to a zero-based source `line_index`
/// in `O(log n)` time using binary search over block `start_line` anchors.
///
/// # Preconditions
/// `blocks` must be sorted in non-decreasing `start_line` order (guaranteed by [`crate::parse_blocks`]).
///
/// # Behavior
/// - Returns `None` when `blocks` is empty.
/// - When one or more blocks start exactly on `line_index`, returns the **first** such block.
/// - When `line_index` falls before the first block (leading blank lines), returns `Some(0)`.
/// - Otherwise returns the last block whose `start_line < line_index`.
pub fn find_block_for_line(blocks: &[RenderBlock], line_index: usize) -> Option<usize> {
    if blocks.is_empty() {
        return None;
    }
    let idx = blocks.partition_point(|block| block.start_line < line_index);
    if idx < blocks.len() && blocks[idx].start_line == line_index {
        Some(idx)
    } else if idx == 0 {
        Some(0)
    } else {
        Some(idx - 1)
    }
}
