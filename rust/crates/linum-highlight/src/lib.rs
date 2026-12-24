//! Linear-time Markdown syntax tokenizer producing compact UTF-16 span arrays
//! suitable for zero-allocation JNI transfer (`IntArray` triples `[start, end, kind]`).

#![forbid(unsafe_code)]

use linum_core::Document;

/// Stable numeric token kinds mirrored in Kotlin (`core:native-bridge`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum TokenKind {
    /// ATX heading prefix (`#`, `##`, ...).
    HeadingMarker = 1,
    /// Heading title text.
    HeadingText = 2,
    /// Fenced code delimiter (` ``` ` or `~~~`).
    CodeFence = 3,
    /// Inline code span (`` `code` ``).
    InlineCode = 4,
    /// Blockquote prefix (`>`).
    BlockQuoteMarker = 5,
    /// List bullet marker (`-`, `*`, `+`).
    ListMarker = 6,
}

/// A highlighted span addressed in UTF-16 code unit offsets within a single line.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HighlightSpan {
    /// Inclusive start offset in UTF-16 code units.
    pub start_utf16: u32,
    /// Exclusive end offset in UTF-16 code units.
    pub end_utf16: u32,
    /// Token semantic kind.
    pub kind: TokenKind,
}

/// Encodes spans into a flat `i32` array (`[start_utf16, end_utf16, kind, ...]`)
/// for minimal-overhead JNI transfer.
pub fn encode_flat_spans(spans: &[HighlightSpan]) -> Vec<i32> {
    let mut encoded = Vec::with_capacity(spans.len().saturating_mul(3));
    for span in spans {
        let start = i32::try_from(span.start_utf16).unwrap_or(i32::MAX);
        let end = i32::try_from(span.end_utf16).unwrap_or(i32::MAX);
        let kind = i32::try_from(span.kind as u32).unwrap_or(0);
        encoded.push(start);
        encoded.push(end);
        encoded.push(kind);
    }
    encoded
}

/// Tokenizes a single Markdown line in strictly linear `O(n)` time with UTF-16 offsets.
pub fn highlight_line(line: &str) -> Vec<HighlightSpan> {
    let trimmed = line.trim_end_matches(['\r', '\n']);
    let mut spans = Vec::new();

    if trimmed.is_empty() {
        return spans;
    }

    let leading_spaces = trimmed.len() - trimmed.trim_start_matches(' ').len();
    let rest = &trimmed[leading_spaces..];

    if rest.starts_with("```") || rest.starts_with("~~~") {
        push_byte_span(
            &mut spans,
            trimmed,
            leading_spaces,
            trimmed.len(),
            TokenKind::CodeFence,
        );
        return spans;
    }

    if let Some(hashes) = count_atx_heading_hashes(rest) {
        let marker_end = leading_spaces + hashes;
        push_byte_span(
            &mut spans,
            trimmed,
            leading_spaces,
            marker_end,
            TokenKind::HeadingMarker,
        );
        let text_start = (marker_end + 1).min(trimmed.len());
        if text_start < trimmed.len() {
            push_byte_span(
                &mut spans,
                trimmed,
                text_start,
                trimmed.len(),
                TokenKind::HeadingText,
            );
        }
        return spans;
    }

    if rest.starts_with('>') {
        push_byte_span(
            &mut spans,
            trimmed,
            leading_spaces,
            leading_spaces + 1,
            TokenKind::BlockQuoteMarker,
        );
    } else if is_unordered_list_prefix(rest) {
        push_byte_span(
            &mut spans,
            trimmed,
            leading_spaces,
            leading_spaces + 1,
            TokenKind::ListMarker,
        );
    }

    collect_inline_code_spans(trimmed, &mut spans);
    spans
}

fn count_atx_heading_hashes(rest: &str) -> Option<usize> {
    let hashes = rest.bytes().take_while(|&b| b == b'#').count();
    if (1..=6).contains(&hashes) {
        let after = rest.as_bytes().get(hashes);
        if matches!(after, None | Some(b' ' | b'\t')) {
            return Some(hashes);
        }
    }
    None
}

fn is_unordered_list_prefix(rest: &str) -> bool {
    let bytes = rest.as_bytes();
    bytes.len() >= 2 && matches!(bytes[0], b'-' | b'*' | b'+') && matches!(bytes[1], b' ' | b'\t')
}

/// Single-pass `O(n)` scanner tracking UTF-16 code unit offset incrementally.
fn collect_inline_code_spans(line: &str, spans: &mut Vec<HighlightSpan>) {
    let mut open_utf16: Option<usize> = None;
    let mut utf16_pos: usize = 0;

    for ch in line.chars() {
        let ch_utf16 = ch.len_utf16();
        if ch == '`' {
            if let Some(start) = open_utf16.take() {
                let end = utf16_pos + ch_utf16;
                push_utf16_span(spans, start, end, TokenKind::InlineCode);
            } else {
                open_utf16 = Some(utf16_pos);
            }
        }
        utf16_pos += ch_utf16;
    }
}

fn push_byte_span(
    spans: &mut Vec<HighlightSpan>,
    line: &str,
    start_byte: usize,
    end_byte: usize,
    kind: TokenKind,
) {
    let start_utf16 = Document::utf8_byte_to_utf16_offset(line, start_byte);
    let end_utf16 = Document::utf8_byte_to_utf16_offset(line, end_byte);
    push_utf16_span(spans, start_utf16, end_utf16, kind);
}

fn push_utf16_span(
    spans: &mut Vec<HighlightSpan>,
    start_utf16: usize,
    end_utf16: usize,
    kind: TokenKind,
) {
    if let (Ok(start), Ok(end)) = (u32::try_from(start_utf16), u32::try_from(end_utf16))
        && start < end
    {
        spans.push(HighlightSpan {
            start_utf16: start,
            end_utf16: end,
            kind,
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn highlights_heading_with_cyrillic_and_emoji_in_utf16() {
        let spans = highlight_line("## 🌿 Лён\n");
        assert_eq!(
            spans,
            vec![
                HighlightSpan {
                    start_utf16: 0,
                    end_utf16: 2,
                    kind: TokenKind::HeadingMarker,
                },
                HighlightSpan {
                    start_utf16: 3,
                    end_utf16: 9, // '🌿' (2) + ' ' (1) + "Лён" (3) = 6 units -> [3..9)
                    kind: TokenKind::HeadingText,
                },
            ]
        );
    }

    #[test]
    fn encodes_flat_span_triples() {
        let spans = highlight_line("- item `code`");
        let flat = encode_flat_spans(&spans);
        // '-' at [0..1) ListMarker(6), "`code`" at [7..13) InlineCode(4)
        assert_eq!(flat, vec![0, 1, 6, 7, 13, 4]);
    }

    #[test]
    fn inline_code_spans_track_utf16_after_emoji_in_linear_pass() {
        let spans = highlight_line("🌿 `a` и `б`");
        // '🌿' (2) + ' ' (1) = 3 -> "`a`" [3..6), " и " (3) -> "`б`" [9..12)
        assert_eq!(
            spans,
            vec![
                HighlightSpan {
                    start_utf16: 3,
                    end_utf16: 6,
                    kind: TokenKind::InlineCode,
                },
                HighlightSpan {
                    start_utf16: 9,
                    end_utf16: 12,
                    kind: TokenKind::InlineCode,
                },
            ]
        );
    }
}
