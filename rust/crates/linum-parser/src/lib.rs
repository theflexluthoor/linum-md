//! Streaming `CommonMark` + GFM parser producing compact render blocks mapped to
//! exact zero-based source line ranges for instant Read <-> Edit mode switching.

#![forbid(unsafe_code)]

use linum_core::Document;
use pulldown_cmark::{Event, HeadingLevel, Options, Parser, Tag, TagEnd};

/// Block-level semantic kind used by the virtualized Reader `RecyclerView`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BlockKind {
    /// Heading (`level` in `1..=6`).
    Heading {
        /// Heading level (`1..=6`).
        level: u8,
    },
    /// Standard prose paragraph.
    Paragraph,
    /// Fenced or indented code block.
    CodeBlock,
    /// Block quotation.
    BlockQuote,
    /// List item (unordered, ordered, or task list).
    ListItem,
    /// Horizontal rule (`---`).
    ThematicBreak,
    /// GFM table block.
    Table,
}

/// Flattened render block with exact zero-based source line anchors.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RenderBlock {
    /// Block kind.
    pub kind: BlockKind,
    /// Inclusive zero-based start line in the Markdown source.
    pub start_line: usize,
    /// Inclusive zero-based end line in the Markdown source.
    pub end_line: usize,
    /// Plain extracted text payload for initial measurement / summary.
    pub plain_text: String,
}

/// Parses a live [`Document`] into virtualized [`RenderBlock`] entries.
pub fn parse_document(document: &Document) -> Vec<RenderBlock> {
    let source = document.to_utf8_string();
    parse_blocks(&source)
}

/// Parses a Markdown document (`CommonMark` + GFM tables, strikethrough, tasklists)
/// into top-level [`RenderBlock`] entries anchored to source line indices.
pub fn parse_blocks(source: &str) -> Vec<RenderBlock> {
    let options = Options::ENABLE_TABLES
        | Options::ENABLE_STRIKETHROUGH
        | Options::ENABLE_TASKLISTS
        | Options::ENABLE_SMART_PUNCTUATION;

    let line_starts = build_line_start_offsets(source);
    let mut blocks = Vec::new();
    let mut current: Option<PendingBlock> = None;

    for (event, range) in Parser::new_ext(source, options).into_offset_iter() {
        match event {
            Event::Start(tag) => {
                if let Some(kind) = block_kind_for_tag(&tag) {
                    if let Some(pending) = current.as_mut() {
                        if same_container_variant(pending.kind, kind) {
                            pending.depth = pending.depth.saturating_add(1);
                        }
                    } else {
                        current = Some(PendingBlock {
                            kind,
                            depth: 1,
                            start_byte: range.start,
                            end_byte: range.end,
                            text: String::new(),
                        });
                    }
                }
            }
            Event::End(tag_end) => {
                let mut should_finalize = false;
                if let Some(pending) = current.as_mut()
                    && matches_closing_tag(pending.kind, tag_end)
                {
                    pending.depth = pending.depth.saturating_sub(1);
                    pending.end_byte = pending.end_byte.max(range.end);
                    should_finalize = pending.depth == 0;
                }
                if should_finalize && let Some(pending) = current.take() {
                    let start_line = byte_to_line(&line_starts, pending.start_byte);
                    let last_byte = range.end.max(pending.end_byte).saturating_sub(1);
                    let end_line = byte_to_line(&line_starts, last_byte).max(start_line);
                    blocks.push(RenderBlock {
                        kind: pending.kind,
                        start_line,
                        end_line,
                        plain_text: pending.text,
                    });
                }
            }
            Event::Text(slice) | Event::Code(slice) => {
                if let Some(pending) = current.as_mut() {
                    pending.text.push_str(&slice);
                    pending.end_byte = pending.end_byte.max(range.end);
                }
            }
            Event::SoftBreak | Event::HardBreak => {
                if let Some(pending) = current.as_mut() {
                    pending.text.push('\n');
                    pending.end_byte = pending.end_byte.max(range.end);
                }
            }
            Event::Rule => {
                if let Some(pending) = current.as_mut() {
                    pending.end_byte = pending.end_byte.max(range.end);
                } else {
                    let line = byte_to_line(&line_starts, range.start);
                    blocks.push(RenderBlock {
                        kind: BlockKind::ThematicBreak,
                        start_line: line,
                        end_line: line,
                        plain_text: String::new(),
                    });
                }
            }
            _ => {}
        }
    }

    blocks
}

struct PendingBlock {
    kind: BlockKind,
    depth: usize,
    start_byte: usize,
    end_byte: usize,
    text: String,
}

fn same_container_variant(outer: BlockKind, inner: BlockKind) -> bool {
    matches!(
        (outer, inner),
        (BlockKind::Heading { .. }, BlockKind::Heading { .. })
            | (BlockKind::Paragraph, BlockKind::Paragraph)
            | (BlockKind::CodeBlock, BlockKind::CodeBlock)
            | (BlockKind::BlockQuote, BlockKind::BlockQuote)
            | (BlockKind::ListItem, BlockKind::ListItem)
            | (BlockKind::Table, BlockKind::Table)
    )
}

fn block_kind_for_tag(tag: &Tag<'_>) -> Option<BlockKind> {
    match tag {
        Tag::Heading { level, .. } => Some(BlockKind::Heading {
            level: heading_level_u8(*level),
        }),
        Tag::Paragraph => Some(BlockKind::Paragraph),
        Tag::CodeBlock(_) => Some(BlockKind::CodeBlock),
        Tag::BlockQuote(_) => Some(BlockKind::BlockQuote),
        Tag::Item => Some(BlockKind::ListItem),
        Tag::Table(_) => Some(BlockKind::Table),
        _ => None,
    }
}

fn matches_closing_tag(kind: BlockKind, tag_end: TagEnd) -> bool {
    matches!(
        (kind, tag_end),
        (BlockKind::Heading { .. }, TagEnd::Heading(_))
            | (BlockKind::Paragraph, TagEnd::Paragraph)
            | (BlockKind::CodeBlock, TagEnd::CodeBlock)
            | (BlockKind::BlockQuote, TagEnd::BlockQuote(_))
            | (BlockKind::ListItem, TagEnd::Item)
            | (BlockKind::Table, TagEnd::Table)
    )
}

fn heading_level_u8(level: HeadingLevel) -> u8 {
    match level {
        HeadingLevel::H1 => 1,
        HeadingLevel::H2 => 2,
        HeadingLevel::H3 => 3,
        HeadingLevel::H4 => 4,
        HeadingLevel::H5 => 5,
        HeadingLevel::H6 => 6,
    }
}

fn build_line_start_offsets(source: &str) -> Vec<usize> {
    let mut starts = vec![0];
    for (idx, byte) in source.bytes().enumerate() {
        if byte == b'\n' {
            starts.push(idx + 1);
        }
    }
    starts
}

fn byte_to_line(line_starts: &[usize], byte_offset: usize) -> usize {
    match line_starts.binary_search(&byte_offset) {
        Ok(line) => line,
        Err(next_line) => next_line.saturating_sub(1),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_headings_paragraphs_code_and_preserves_line_anchors() {
        let md = "# Linum MD\n\nУютный редактор.\n\n```rust\nfn main() {}\n```\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 3);
        assert_eq!(
            blocks[0],
            RenderBlock {
                kind: BlockKind::Heading { level: 1 },
                start_line: 0,
                end_line: 0,
                plain_text: "Linum MD".to_string(),
            }
        );
        assert_eq!(blocks[1].kind, BlockKind::Paragraph);
        assert_eq!(blocks[1].start_line, 2);
        assert_eq!(blocks[2].kind, BlockKind::CodeBlock);
        assert_eq!(blocks[2].start_line, 4);
        assert_eq!(blocks[2].end_line, 6);
    }

    #[test]
    fn handles_gfm_table_and_thematic_break() {
        let md = "---\n\n| A | B |\n|---|---|\n| 1 | 2 |\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].kind, BlockKind::ThematicBreak);
        assert_eq!(blocks[1].kind, BlockKind::Table);
    }

    #[test]
    fn nested_blockquotes_and_embedded_rules_stay_in_order() {
        let md = "> outer\n> > inner\n> ---\n> after\n\nNext\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].kind, BlockKind::BlockQuote);
        assert_eq!(blocks[0].start_line, 0);
        assert_eq!(blocks[0].end_line, 3);
        assert_eq!(blocks[1].kind, BlockKind::Paragraph);
        assert_eq!(blocks[1].start_line, 5);
    }

    #[test]
    fn nested_list_items_close_only_at_outer_depth() {
        let md = "- outer\n  - inner\n- second\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].kind, BlockKind::ListItem);
        assert_eq!(blocks[0].start_line, 0);
        assert_eq!(blocks[0].end_line, 1);
        assert_eq!(blocks[1].kind, BlockKind::ListItem);
        assert_eq!(blocks[1].start_line, 2);
    }
}
