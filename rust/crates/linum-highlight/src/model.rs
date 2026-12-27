//! Core token, span, line-state, and flat JNI encoding primitives for `linum-highlight`.

/// Hard upper bound on emitted spans per single line (guards against adversarial lines).
pub const MAX_SPANS_PER_LINE: usize = 16_384;

/// Stable numeric token kinds mirrored 1:1 with Kotlin `app.linum.core.model.MarkdownTokenKind`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum TokenKind {
    /// ATX heading prefix (`#`..`######`) and optional closing `#` sequence.
    HeadingMarker = 1,
    /// Heading title text.
    HeadingText = 2,
    /// Fenced code delimiter (` ``` ` or `~~~`).
    CodeFence = 3,
    /// Inline code span (`` `code` ``).
    InlineCode = 4,
    /// Blockquote prefix (`>`).
    BlockQuoteMarker = 5,
    /// Unordered (`-`, `*`, `+`) or ordered (`1.`, `2)`) list marker.
    ListMarker = 6,
    /// Info-string language tag on an opening code fence (e.g. `rust`, `kotlin`).
    CodeFenceLanguage = 7,
    /// Plain code line body inside an open fenced code block.
    CodeBlockContent = 8,
    /// GFM task list checkbox (`[ ]`, `[x]`, `[X]`).
    TaskMarker = 9,
    /// Bold / strong emphasis text (`**bold**`, `__bold__`).
    Strong = 10,
    /// Italic emphasis text (`*italic*`, `_italic_`).
    Emphasis = 11,
    /// GFM strikethrough text (`~~deleted~~`).
    Strikethrough = 12,
    /// Link or image label text (`[label]`, `![alt]`).
    LinkText = 13,
    /// Link destination URL or autolink (`(https://...)`, `<mailto:...>`).
    LinkUrl = 14,
    /// Horizontal rule (`---`, `***`, `___`).
    ThematicBreak = 15,
    /// GFM table pipe delimiter (`|`) or alignment separator row (`|:---|---:|`).
    TableDelimiter = 16,
    /// Subtle Markdown syntax punctuation (`**`, `*`, `~~`, `[`, `]`, `(`, `)`, `\`).
    MarkupPunctuation = 17,
    /// Inline or multi-line HTML tags and comments (`<br/>`, `<!-- ... -->`).
    HtmlTag = 18,
    /// LaTeX math delimiter (`$`, `$$`, `\(`, `\)`, `\[`, `\]`).
    MathDelimiter = 19,
    /// LaTeX math expression body inside `$...$`, `$$...$$`, `\(...\)`, or `\[...\]`.
    MathContent = 20,
}

impl TokenKind {
    /// Decodes a wire token identifier into a [`TokenKind`].
    pub fn from_wire(id: u32) -> Option<Self> {
        match id {
            1 => Some(Self::HeadingMarker),
            2 => Some(Self::HeadingText),
            3 => Some(Self::CodeFence),
            4 => Some(Self::InlineCode),
            5 => Some(Self::BlockQuoteMarker),
            6 => Some(Self::ListMarker),
            7 => Some(Self::CodeFenceLanguage),
            8 => Some(Self::CodeBlockContent),
            9 => Some(Self::TaskMarker),
            10 => Some(Self::Strong),
            11 => Some(Self::Emphasis),
            12 => Some(Self::Strikethrough),
            13 => Some(Self::LinkText),
            14 => Some(Self::LinkUrl),
            15 => Some(Self::ThematicBreak),
            16 => Some(Self::TableDelimiter),
            17 => Some(Self::MarkupPunctuation),
            18 => Some(Self::HtmlTag),
            19 => Some(Self::MathDelimiter),
            20 => Some(Self::MathContent),
            _ => None,
        }
    }
}

/// Delimiter character of an open `CommonMark` fenced code block.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FenceMarker {
    /// Backtick fence (`` ``` ``).
    Backtick,
    /// Tilde fence (`~~~`).
    Tilde,
}

impl FenceMarker {
    pub(crate) fn as_byte(self) -> u8 {
        match self {
            Self::Backtick => b'`',
            Self::Tilde => b'~',
        }
    }
}

/// Compact multi-line lexical state carried from the end of one line to the start of the next.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum LineState {
    /// Standard Markdown block/inline context.
    #[default]
    Normal,
    /// Inside an open fenced code block until a matching closing fence of at least `len` chars.
    InCodeFence {
        /// Fence delimiter character (`` ` `` or `~`).
        marker: FenceMarker,
        /// Opening fence length (`3..=u16::MAX`).
        len: u16,
    },
    /// Inside an unclosed multi-line HTML comment (`<!-- ... -->`).
    InHtmlComment,
    /// Inside an unclosed multi-line display LaTeX math block (`$$ ... $$`).
    InMathBlock,
    /// Inside an unclosed multi-line display LaTeX math block (`\[ ... \]`).
    InBracketMathBlock,
}

/// A highlighted span addressed in UTF-16 code unit offsets within a single line.
///
/// Spans emitted by [`crate::highlight_line_with_state`] are guaranteed non-overlapping
/// and sorted in strictly ascending `start_utf16` order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HighlightSpan {
    /// Inclusive start offset in UTF-16 code units.
    pub start_utf16: u32,
    /// Exclusive end offset in UTF-16 code units (`> start_utf16`).
    pub end_utf16: u32,
    /// Token semantic kind.
    pub kind: TokenKind,
}

/// Encodes spans for a single line into a flat `i32` array (`[start_utf16, end_utf16, kind, ...]`)
/// for minimal-overhead JNI transfer.
pub fn encode_flat_spans(spans: &[HighlightSpan]) -> Vec<i32> {
    let mut encoded = Vec::with_capacity(spans.len().saturating_mul(3));
    append_flat_spans(&mut encoded, spans);
    encoded
}

/// Encodes a viewport batch of per-line highlight spans into a single flat `i32` array:
/// `[line_count, span_count_0, start, end, kind, ..., span_count_1, ...]`.
pub fn encode_viewport_spans(lines: &[Vec<HighlightSpan>]) -> Vec<i32> {
    let total_spans: usize = lines.iter().map(Vec::len).sum();
    let capacity = 1usize
        .saturating_add(lines.len())
        .saturating_add(total_spans.saturating_mul(3));
    let mut encoded = Vec::with_capacity(capacity);
    encoded.push(i32::try_from(lines.len()).unwrap_or(i32::MAX));
    for line_spans in lines {
        let count = line_spans.len().min(MAX_SPANS_PER_LINE);
        encoded.push(i32::try_from(count).unwrap_or(i32::MAX));
        append_flat_spans(&mut encoded, &line_spans[..count]);
    }
    encoded
}

fn append_flat_spans(out: &mut Vec<i32>, spans: &[HighlightSpan]) {
    for span in spans {
        let start = i32::try_from(span.start_utf16).unwrap_or(i32::MAX);
        let end = i32::try_from(span.end_utf16).unwrap_or(i32::MAX);
        let kind = i32::try_from(span.kind as u32).unwrap_or(0);
        out.push(start);
        out.push(end);
        out.push(kind);
    }
}
