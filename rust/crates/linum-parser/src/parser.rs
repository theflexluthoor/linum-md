//! Single-pass, event-driven `CommonMark` + GFM parser producing virtualized
//! [`RenderBlock`] entries with inline UTF-16 spans, nested lists/tasklists, blockquotes,
//! fenced code languages, and structured tables.
//!
//! Flat v1 blocks emit nested block elements inside blockquotes or list items (`CodeBlock`,
//! `Table`, `ThematicBreak`, and post-nested continuation paragraphs) as standalone blocks in
//! exact source order so `start_line` anchors remain monotonically non-decreasing.

use std::ops::Range;

use linum_core::Document;
use pulldown_cmark::{
    Alignment, CodeBlockKind, Event, HeadingLevel, LinkType, Options, Parser, Tag, TagEnd,
};

use crate::codec::MAX_DECODE_TABLE_CELLS;
use crate::model::{BlockKind, InlineSpan, InlineStyle, RenderBlock, TableAlignment, TableCell};

/// Maximum UTF-8 byte length kept for a fenced code language tag.
const MAX_LANGUAGE_BYTES: usize = 64;

/// Maximum UTF-8 byte length kept for a single link destination URL.
const MAX_LINK_URL_BYTES: usize = 4_096;

/// Maximum columns kept for a single GFM table (fits in `u16` and wire cell budget).
const MAX_TABLE_COLUMNS: usize = u16::MAX as usize;

/// Parses a live [`Document`] into virtualized [`RenderBlock`] entries.
///
/// Takes a single contiguous UTF-8 snapshot of the underlying `Rope` because `pulldown-cmark`
/// operates over `&str`.
pub fn parse_document(document: &Document) -> Vec<RenderBlock> {
    let source = document.to_utf8_string();
    parse_blocks(&source)
}

/// Parses a Markdown document (`CommonMark` + GFM tables, strikethrough, tasklists, and LaTeX math)
/// into ordered [`RenderBlock`] entries anchored to exact zero-based source lines.
pub fn parse_blocks(source: &str) -> Vec<RenderBlock> {
    let normalized = crate::latex_delims::normalize_latex_delimiters(source);
    let source = normalized.as_ref();
    let options = Options::ENABLE_TABLES
        | Options::ENABLE_STRIKETHROUGH
        | Options::ENABLE_TASKLISTS
        | Options::ENABLE_MATH;

    let line_starts = build_line_start_offsets(source);
    let mut state = ParseState::new(&line_starts);

    for (event, range) in Parser::new_ext(source, options).into_offset_iter() {
        state.handle_event(event, range);
    }

    state.finish()
}

struct ActiveInline {
    style: InlineStyle,
    start_utf16: u32,
    link_target: Option<String>,
}

struct ActiveImage {
    start_utf16: u32,
    alt_start_len: usize,
    link_target: Option<String>,
}

struct TextBuffer {
    text: String,
    utf16_len: usize,
    spans: Vec<InlineSpan>,
    inline_stack: Vec<ActiveInline>,
    image_stack: Vec<ActiveImage>,
}

impl TextBuffer {
    fn new() -> Self {
        Self {
            text: String::new(),
            utf16_len: 0,
            spans: Vec::new(),
            inline_stack: Vec::new(),
            image_stack: Vec::new(),
        }
    }

    fn is_empty(&self) -> bool {
        self.text.is_empty()
    }

    fn has_active_style(&self, style: InlineStyle) -> bool {
        self.inline_stack.iter().any(|item| item.style == style)
    }

    fn push_text(&mut self, slice: &str) {
        self.text.push_str(slice);
        self.utf16_len = self.utf16_len.saturating_add(slice.encode_utf16().count());
    }

    fn push_inline_code(&mut self, slice: &str) {
        let start = usize_to_u32(self.utf16_len);
        self.push_text(slice);
        let end = usize_to_u32(self.utf16_len);
        if start < end {
            self.spans.push(InlineSpan {
                start_utf16: start,
                end_utf16: end,
                style: InlineStyle::Code,
                link_target: None,
                math_ast: None,
            });
        }
    }

    fn push_inline_math(&mut self, slice: &str) {
        let trimmed = slice.trim();
        if trimmed.is_empty() {
            return;
        }
        let start = usize_to_u32(self.utf16_len);
        self.push_text(trimmed);
        let end = usize_to_u32(self.utf16_len);
        if start < end {
            self.spans.push(InlineSpan {
                start_utf16: start,
                end_utf16: end,
                style: InlineStyle::Math,
                link_target: None,
                math_ast: Some(linum_math::parse_latex(trimmed)),
            });
        }
    }

    fn pop_trailing_unspanned_space(&mut self) {
        if !self.text.ends_with(' ') || self.utf16_len == 0 {
            return;
        }
        let end_u32 = usize_to_u32(self.utf16_len);
        let covered_by_span = self.spans.iter().any(|s| s.end_utf16 >= end_u32);
        let covered_by_open = self.inline_stack.iter().any(|s| s.start_utf16 < end_u32);
        if !covered_by_span && !covered_by_open {
            self.text.pop();
            self.utf16_len -= 1;
        }
    }

    fn start_inline(&mut self, style: InlineStyle, link_target: Option<String>) {
        self.inline_stack.push(ActiveInline {
            style,
            start_utf16: usize_to_u32(self.utf16_len),
            link_target,
        });
    }

    fn end_inline(&mut self, style: InlineStyle) {
        if let Some(pos) = self
            .inline_stack
            .iter()
            .rposition(|item| item.style == style)
        {
            let active = self.inline_stack.remove(pos);
            let end_utf16 = usize_to_u32(self.utf16_len);
            if active.start_utf16 < end_utf16 {
                self.spans.push(InlineSpan {
                    start_utf16: active.start_utf16,
                    end_utf16,
                    style: active.style,
                    link_target: active.link_target,
                    math_ast: None,
                });
            }
        }
    }

    fn start_image(&mut self, dest_url: &str) {
        let start_utf16 = usize_to_u32(self.utf16_len);
        self.push_text("[");
        let sanitized = sanitize_link_url(dest_url);
        let link_target = if sanitized.is_empty() || self.has_active_style(InlineStyle::Link) {
            None
        } else {
            Some(sanitized)
        };
        self.image_stack.push(ActiveImage {
            start_utf16,
            alt_start_len: self.text.len(),
            link_target,
        });
    }

    fn end_image(&mut self) {
        let Some(active) = self.image_stack.pop() else {
            return;
        };
        if self.text.len() == active.alt_start_len {
            self.push_text("image");
        }
        self.push_text("]");
        let end_utf16 = usize_to_u32(self.utf16_len);
        if let Some(target) = active.link_target
            && active.start_utf16 < end_utf16
        {
            self.spans.push(InlineSpan {
                start_utf16: active.start_utf16,
                end_utf16,
                style: InlineStyle::Link,
                link_target: Some(target),
                math_ast: None,
            });
        }
    }

    fn into_parts(mut self) -> (String, Vec<InlineSpan>) {
        // Sort spans deterministically by (start_utf16, end_utf16) for predictable Android rendering.
        self.spans
            .sort_by_key(|span| (span.start_utf16, span.end_utf16));
        (self.text, self.spans)
    }
}

struct ListContext {
    ordered: bool,
    next_ordinal: u64,
    depth: u8,
}

struct PendingTextBlock {
    kind: BlockKind,
    start_byte: usize,
    end_byte: usize,
    buffer: TextBuffer,
    paragraph_count: usize,
    is_html_block: bool,
}

struct PendingTable {
    start_byte: usize,
    end_byte: usize,
    alignments: Vec<TableAlignment>,
    row_count: u16,
    cells: Vec<TableCell>,
    current_row_cells: Vec<TableCell>,
    in_header: bool,
    active_cell: Option<TextBuffer>,
}

struct ParseState<'a> {
    line_starts: &'a [usize],
    blocks: Vec<RenderBlock>,
    quote_depth: u8,
    list_stack: Vec<ListContext>,
    current_text: Option<PendingTextBlock>,
    current_table: Option<PendingTable>,
    in_paragraph: bool,
    item_depth: usize,
    last_was_soft_break: bool,
    suppress_next_soft_break: bool,
}

impl<'a> ParseState<'a> {
    fn new(line_starts: &'a [usize]) -> Self {
        Self {
            line_starts,
            blocks: Vec::new(),
            quote_depth: 0,
            list_stack: Vec::new(),
            current_text: None,
            current_table: None,
            in_paragraph: false,
            item_depth: 0,
            last_was_soft_break: false,
            suppress_next_soft_break: false,
        }
    }

    fn finish(mut self) -> Vec<RenderBlock> {
        self.flush_text_block();
        self.flush_table();
        self.blocks
    }

    fn handle_event(&mut self, event: Event<'_>, range: Range<usize>) {
        if matches!(event, Event::SoftBreak) && self.suppress_next_soft_break {
            self.suppress_next_soft_break = false;
            self.last_was_soft_break = false;
            return;
        }
        let is_soft_break = matches!(event, Event::SoftBreak);
        self.suppress_next_soft_break = false;

        match event {
            Event::Start(tag) => self.handle_start(tag, range),
            Event::End(tag_end) => self.handle_end(tag_end, range),
            Event::Text(slice) | Event::Html(slice) => self.handle_text(&slice, range),
            Event::Code(slice) => self.handle_code(&slice, range),
            Event::InlineMath(slice) => self.handle_inline_math(&slice, range),
            Event::DisplayMath(slice) => self.handle_display_math(&slice, range),
            Event::InlineHtml(slice) => {
                if is_html_line_break(&slice) {
                    self.handle_text("\n", range);
                }
            }
            Event::SoftBreak => self.handle_text(" ", range),
            Event::HardBreak => self.handle_text("\n", range),
            Event::TaskListMarker(checked) => self.handle_task_marker(checked),
            Event::Rule => self.push_thematic_break(range.start),
            Event::FootnoteReference(_) => {}
        }
        self.last_was_soft_break = is_soft_break;
    }

    fn push_thematic_break(&mut self, start_byte: usize) {
        self.flush_text_block();
        let line = byte_to_line(self.line_starts, start_byte);
        self.blocks.push(RenderBlock {
            kind: BlockKind::ThematicBreak,
            start_line: line,
            end_line: line,
            text: String::new(),
            spans: Vec::new(),
        });
    }

    fn handle_start(&mut self, tag: Tag<'_>, range: Range<usize>) {
        match tag {
            Tag::BlockQuote(_) => {
                self.flush_text_block();
                self.quote_depth = self.quote_depth.saturating_add(1);
            }
            Tag::List(first_number) => self.start_list(first_number),
            Tag::Item => self.start_list_item(range),
            Tag::Heading { level, .. } => {
                self.open_text_block(
                    BlockKind::Heading {
                        level: heading_level_u8(level),
                    },
                    range.start,
                    range.end,
                    false,
                );
            }
            Tag::Paragraph => self.handle_paragraph_start(range),
            Tag::CodeBlock(kind) => {
                let language = extract_code_language(&kind);
                self.open_text_block(
                    BlockKind::CodeBlock { language },
                    range.start,
                    range.end,
                    false,
                );
            }
            Tag::HtmlBlock => self.open_text_block(
                BlockKind::CodeBlock {
                    language: "html".to_string(),
                },
                range.start,
                range.end,
                true,
            ),
            Tag::Table(alignments) => self.start_table(alignments, range),
            Tag::TableHead => self.start_table_head(),
            Tag::TableRow => self.start_table_row(),
            Tag::TableCell => self.start_table_cell(),
            Tag::Strong => self.start_inline(InlineStyle::Strong, None, &range),
            Tag::Emphasis => self.start_inline(InlineStyle::Emphasis, None, &range),
            Tag::Strikethrough => self.start_inline(InlineStyle::Strikethrough, None, &range),
            Tag::Link {
                link_type,
                dest_url,
                ..
            } => self.start_link(link_type, &dest_url, &range),
            Tag::Image { dest_url, .. } => self.start_image(&dest_url, &range),
            _ => {}
        }
    }

    fn open_text_block(
        &mut self,
        kind: BlockKind,
        start_byte: usize,
        end_byte: usize,
        is_html_block: bool,
    ) {
        self.flush_text_block();
        self.current_text = Some(PendingTextBlock {
            kind,
            start_byte,
            end_byte,
            buffer: TextBuffer::new(),
            paragraph_count: 0,
            is_html_block,
        });
    }

    fn start_list(&mut self, first_number: Option<u64>) {
        self.flush_text_block();
        let depth = u8::try_from(self.list_stack.len()).unwrap_or(u8::MAX);
        self.list_stack.push(ListContext {
            ordered: first_number.is_some(),
            next_ordinal: first_number.unwrap_or(0),
            depth,
        });
    }

    fn start_list_item(&mut self, range: Range<usize>) {
        self.item_depth = self.item_depth.saturating_add(1);
        let (ordered, ordinal, depth) = if let Some(ctx) = self.list_stack.last_mut() {
            let ord = if ctx.ordered {
                let current = ctx.next_ordinal;
                ctx.next_ordinal = ctx.next_ordinal.saturating_add(1);
                current
            } else {
                0
            };
            (ctx.ordered, ord, ctx.depth)
        } else {
            (false, 0, 0)
        };
        // Initialize end_byte to range.start (not range.end) so a parent list item's
        // end_line tracks only its own prose and never spans nested sub-lists or child blocks.
        self.open_text_block(
            BlockKind::ListItem {
                ordered,
                ordinal,
                depth,
                checked: None,
            },
            range.start,
            range.start,
            false,
        );
    }

    fn start_table(&mut self, alignments: Vec<Alignment>, range: Range<usize>) {
        self.flush_text_block();
        let capped_alignments: Vec<TableAlignment> = alignments
            .into_iter()
            .take(MAX_TABLE_COLUMNS)
            .map(map_alignment)
            .collect();
        self.current_table = Some(PendingTable {
            start_byte: range.start,
            end_byte: range.end,
            alignments: capped_alignments,
            row_count: 0,
            cells: Vec::new(),
            current_row_cells: Vec::new(),
            in_header: false,
            active_cell: None,
        });
    }

    fn start_table_head(&mut self) {
        if let Some(table) = self.current_table.as_mut() {
            table.in_header = true;
            table.current_row_cells.clear();
        }
    }

    fn start_table_row(&mut self) {
        if let Some(table) = self.current_table.as_mut() {
            table.in_header = false;
            table.current_row_cells.clear();
        }
    }

    fn start_table_cell(&mut self) {
        if let Some(table) = self.current_table.as_mut() {
            table.active_cell = Some(TextBuffer::new());
        }
    }

    fn start_link(&mut self, link_type: LinkType, dest_url: &str, range: &Range<usize>) {
        let trimmed = dest_url.trim();
        let normalized = if matches!(link_type, LinkType::Email)
            && !trimmed.to_ascii_lowercase().starts_with("mailto:")
        {
            format!("mailto:{trimmed}")
        } else {
            trimmed.to_string()
        };
        let sanitized = sanitize_link_url(&normalized);
        self.start_inline(InlineStyle::Link, Some(sanitized), range);
    }

    fn start_image(&mut self, dest_url: &str, range: &Range<usize>) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.start_image(dest_url);
            table.end_byte = table.end_byte.max(range.end);
            return;
        }
        self.ensure_continuation_paragraph(range);
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.start_image(dest_url);
            pending.end_byte = pending.end_byte.max(range.end);
        }
    }

    fn end_image(&mut self, end_byte: usize) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.end_image();
            table.end_byte = table.end_byte.max(end_byte);
            return;
        }
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.end_image();
            pending.end_byte = pending.end_byte.max(end_byte);
        }
    }

    fn handle_paragraph_start(&mut self, range: Range<usize>) {
        self.in_paragraph = true;
        if let Some(pending) = self.current_text.as_mut()
            && matches!(pending.kind, BlockKind::ListItem { .. })
        {
            if pending.paragraph_count > 0 && !pending.buffer.is_empty() {
                pending.buffer.push_text("\n\n");
            }
            pending.paragraph_count = pending.paragraph_count.saturating_add(1);
            pending.end_byte = pending.end_byte.max(range.end);
            return;
        }

        let kind = if self.quote_depth > 0 {
            BlockKind::BlockQuote {
                depth: self.quote_depth,
            }
        } else {
            BlockKind::Paragraph
        };
        // Initialize end_byte to range.start so splitting on embedded DisplayMath gives the
        // preceding paragraph an exact non-overlapping end_line.
        self.open_text_block(kind, range.start, range.start, false);
        if let Some(pending) = self.current_text.as_mut() {
            pending.paragraph_count = 1;
        }
    }

    fn ensure_continuation_paragraph(&mut self, range: &Range<usize>) {
        if self.current_text.is_some()
            || self.current_table.is_some()
            || (!self.in_paragraph && self.item_depth == 0)
        {
            return;
        }
        let kind = if self.quote_depth > 0 {
            BlockKind::BlockQuote {
                depth: self.quote_depth,
            }
        } else {
            BlockKind::Paragraph
        };
        self.current_text = Some(PendingTextBlock {
            kind,
            start_byte: range.start,
            end_byte: range.end,
            buffer: TextBuffer::new(),
            paragraph_count: 1,
            is_html_block: false,
        });
    }

    fn handle_end(&mut self, tag_end: TagEnd, range: Range<usize>) {
        match tag_end {
            TagEnd::BlockQuote(_) => {
                self.flush_text_block();
                self.quote_depth = self.quote_depth.saturating_sub(1);
            }
            TagEnd::List(_) => {
                self.flush_text_block();
                self.list_stack.pop();
            }
            TagEnd::Item => {
                self.flush_text_block();
                self.item_depth = self.item_depth.saturating_sub(1);
            }
            TagEnd::Heading(_) => {
                self.extend_text_end(range.end);
                self.flush_text_block();
            }
            TagEnd::Paragraph => self.end_paragraph(range.end),
            TagEnd::CodeBlock | TagEnd::HtmlBlock => self.end_code_block(range.end),
            TagEnd::TableCell => self.end_table_cell(range.end),
            TagEnd::TableHead => self.end_table_head(range.end),
            TagEnd::TableRow => self.end_table_row(range.end),
            TagEnd::Table => {
                if let Some(table) = self.current_table.as_mut() {
                    table.end_byte = table.end_byte.max(range.end);
                }
                self.flush_table();
            }
            TagEnd::Strong => self.end_inline(InlineStyle::Strong),
            TagEnd::Emphasis => self.end_inline(InlineStyle::Emphasis),
            TagEnd::Strikethrough => self.end_inline(InlineStyle::Strikethrough),
            TagEnd::Link => self.end_inline(InlineStyle::Link),
            TagEnd::Image => self.end_image(range.end),
            _ => {}
        }
    }

    fn extend_text_end(&mut self, end_byte: usize) {
        if let Some(pending) = self.current_text.as_mut() {
            pending.end_byte = pending.end_byte.max(end_byte);
        }
    }

    fn end_paragraph(&mut self, end_byte: usize) {
        self.in_paragraph = false;
        if let Some(pending) = self.current_text.as_mut() {
            pending.end_byte = pending.end_byte.max(end_byte);
            if !matches!(pending.kind, BlockKind::ListItem { .. }) {
                self.flush_text_block();
            }
        }
    }

    fn end_code_block(&mut self, end_byte: usize) {
        if let Some(pending) = self.current_text.as_mut() {
            pending.end_byte = pending.end_byte.max(end_byte);
            trim_single_trailing_newline(&mut pending.buffer);
        }
        self.flush_text_block();
    }

    fn end_table_cell(&mut self, end_byte: usize) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell_buf) = table.active_cell.take()
        {
            let (text, spans) = cell_buf.into_parts();
            table.current_row_cells.push(TableCell {
                is_header: table.in_header,
                text,
                spans,
            });
            table.end_byte = table.end_byte.max(end_byte);
        }
    }

    fn end_table_head(&mut self, end_byte: usize) {
        self.commit_table_row(true, end_byte);
        if let Some(table) = self.current_table.as_mut() {
            table.in_header = false;
        }
    }

    fn end_table_row(&mut self, end_byte: usize) {
        self.commit_table_row(false, end_byte);
    }

    fn commit_table_row(&mut self, is_header: bool, end_byte: usize) {
        let Some(table) = self.current_table.as_mut() else {
            return;
        };
        table.end_byte = table.end_byte.max(end_byte);
        let col_count = table.alignments.len();
        if col_count == 0 || (is_header && table.current_row_cells.is_empty()) {
            table.current_row_cells.clear();
            return;
        }
        let mut row = std::mem::take(&mut table.current_row_cells);
        row.truncate(col_count);
        while row.len() < col_count {
            row.push(TableCell {
                is_header,
                text: String::new(),
                spans: Vec::new(),
            });
        }
        let next_cells_len = table.cells.len().saturating_add(col_count);
        if table.row_count < u16::MAX && next_cells_len <= MAX_DECODE_TABLE_CELLS {
            table.cells.extend(row);
            table.row_count += 1;
        }
    }

    fn handle_text(&mut self, slice: &str, range: Range<usize>) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.push_text(slice);
            table.end_byte = table.end_byte.max(range.end);
            return;
        }
        self.ensure_continuation_paragraph(&range);
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.push_text(slice);
            pending.end_byte = pending.end_byte.max(range.end);
        }
    }

    fn handle_code(&mut self, slice: &str, range: Range<usize>) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.push_inline_code(slice);
            table.end_byte = table.end_byte.max(range.end);
            return;
        }
        self.ensure_continuation_paragraph(&range);
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.push_inline_code(slice);
            pending.end_byte = pending.end_byte.max(range.end);
        }
    }

    fn handle_inline_math(&mut self, slice: &str, range: Range<usize>) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.push_inline_math(slice);
            table.end_byte = table.end_byte.max(range.end);
            return;
        }
        self.ensure_continuation_paragraph(&range);
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.push_inline_math(slice);
            pending.end_byte = pending.end_byte.max(range.end);
        }
    }

    fn handle_display_math(&mut self, slice: &str, range: Range<usize>) {
        // Inside a table cell, heading, or active inline span/image, render display math inline
        // so tables, TOC headings, links, and emphasis stacks stay intact.
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.push_inline_math(slice);
            table.end_byte = table.end_byte.max(range.end);
            return;
        }
        if let Some(pending) = self.current_text.as_mut()
            && (matches!(pending.kind, BlockKind::Heading { .. })
                || !pending.buffer.inline_stack.is_empty()
                || !pending.buffer.image_stack.is_empty())
        {
            pending.buffer.push_inline_math(slice);
            pending.end_byte = pending.end_byte.max(range.end);
            return;
        }

        if self.last_was_soft_break
            && let Some(pending) = self.current_text.as_mut()
        {
            pending.buffer.pop_trailing_unspanned_space();
        }
        self.flush_text_block();

        let trimmed = slice.trim();
        if !trimmed.is_empty() {
            let start_line = byte_to_line(self.line_starts, range.start);
            let last_byte = range.end.saturating_sub(1);
            let end_line = byte_to_line(self.line_starts, last_byte).max(start_line);
            let ast = linum_math::parse_latex(trimmed);
            self.blocks.push(RenderBlock {
                kind: BlockKind::MathBlock { ast },
                start_line,
                end_line,
                text: trimmed.to_string(),
                spans: Vec::new(),
            });
        }
        self.suppress_next_soft_break = true;
    }

    fn handle_task_marker(&mut self, is_checked: bool) {
        if let Some(pending) = self.current_text.as_mut()
            && let BlockKind::ListItem { checked, .. } = &mut pending.kind
        {
            *checked = Some(is_checked);
        }
    }

    fn start_inline(
        &mut self,
        style: InlineStyle,
        link_target: Option<String>,
        range: &Range<usize>,
    ) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.start_inline(style, link_target);
            return;
        }
        self.ensure_continuation_paragraph(range);
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.start_inline(style, link_target);
        }
    }

    fn end_inline(&mut self, style: InlineStyle) {
        if let Some(table) = self.current_table.as_mut()
            && let Some(cell) = table.active_cell.as_mut()
        {
            cell.end_inline(style);
            return;
        }
        if let Some(pending) = self.current_text.as_mut() {
            pending.buffer.end_inline(style);
        }
    }

    fn flush_text_block(&mut self) {
        let Some(pending) = self.current_text.take() else {
            return;
        };
        if should_drop_pending_block(&pending) {
            return;
        }

        let start_line = byte_to_line(self.line_starts, pending.start_byte);
        let last_byte = pending.end_byte.saturating_sub(1);
        let end_line = byte_to_line(self.line_starts, last_byte).max(start_line);
        let (text, spans) = pending.buffer.into_parts();

        self.blocks.push(RenderBlock {
            kind: pending.kind,
            start_line,
            end_line,
            text,
            spans,
        });
    }

    fn flush_table(&mut self) {
        let Some(table) = self.current_table.take() else {
            return;
        };
        if table.alignments.is_empty() || table.row_count == 0 {
            return;
        }
        let Ok(column_count) = u16::try_from(table.alignments.len()) else {
            return;
        };
        let start_line = byte_to_line(self.line_starts, table.start_byte);
        let last_byte = table.end_byte.saturating_sub(1);
        let end_line = byte_to_line(self.line_starts, last_byte).max(start_line);

        self.blocks.push(RenderBlock {
            kind: BlockKind::Table {
                alignments: table.alignments,
                column_count,
                row_count: table.row_count,
                cells: table.cells,
            },
            start_line,
            end_line,
            text: String::new(),
            spans: Vec::new(),
        });
    }
}

fn should_drop_pending_block(pending: &PendingTextBlock) -> bool {
    if pending.is_html_block {
        let trimmed = pending.buffer.text.trim();
        return trimmed.is_empty() || is_single_html_comment(trimmed);
    }
    if pending.buffer.is_empty() {
        return matches!(
            pending.kind,
            BlockKind::Paragraph
                | BlockKind::ListItem {
                    ordered: false,
                    checked: None,
                    ..
                }
        );
    }
    false
}

fn is_single_html_comment(trimmed: &str) -> bool {
    trimmed.starts_with("<!--")
        && trimmed.ends_with("-->")
        && trimmed.len() >= 7
        && !trimmed[4..trimmed.len() - 3].contains("-->")
}

fn is_html_line_break(raw: &str) -> bool {
    let trimmed = raw.trim();
    let Some(inner) = trimmed.strip_prefix('<').and_then(|s| s.strip_suffix('>')) else {
        return false;
    };
    let tag = inner.trim().strip_suffix('/').unwrap_or(inner).trim();
    tag.eq_ignore_ascii_case("br")
}

fn trim_single_trailing_newline(buffer: &mut TextBuffer) {
    if buffer.text.ends_with('\n') {
        buffer.text.pop();
        buffer.utf16_len = buffer.utf16_len.saturating_sub(1);
        if buffer.text.ends_with('\r') {
            buffer.text.pop();
            buffer.utf16_len = buffer.utf16_len.saturating_sub(1);
        }
    }
}

fn extract_code_language(kind: &CodeBlockKind<'_>) -> String {
    match kind {
        CodeBlockKind::Indented => String::new(),
        CodeBlockKind::Fenced(info) => {
            let token = info
                .trim()
                .split(|ch: char| ch.is_whitespace() || ch == ',')
                .next()
                .unwrap_or("");
            truncate_utf8(token, MAX_LANGUAGE_BYTES).to_string()
        }
    }
}

/// Strips ASCII/Unicode control characters and bounds URL byte length.
///
/// Trust boundary: this function performs syntactic cleanup only. The Android Reader UI layer
/// MUST strictly allowlist safe URI schemes (`https`, `http`, `mailto`, relative/fragment)
/// before dispatching any external Android `Intent`.
fn sanitize_link_url(raw: &str) -> String {
    let cleaned: String = raw.trim().chars().filter(|ch| !ch.is_control()).collect();
    truncate_utf8(&cleaned, MAX_LINK_URL_BYTES).to_string()
}

fn truncate_utf8(input: &str, max_bytes: usize) -> &str {
    if input.len() <= max_bytes {
        return input;
    }
    let mut end = max_bytes;
    while end > 0 && !input.is_char_boundary(end) {
        end -= 1;
    }
    &input[..end]
}

fn map_alignment(alignment: Alignment) -> TableAlignment {
    match alignment {
        Alignment::None => TableAlignment::None,
        Alignment::Left => TableAlignment::Left,
        Alignment::Center => TableAlignment::Center,
        Alignment::Right => TableAlignment::Right,
    }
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

fn usize_to_u32(value: usize) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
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
    use linum_core::DocumentId;

    use super::*;
    use crate::model::{extract_toc, find_block_for_line};

    #[test]
    fn parses_headings_paragraphs_code_with_language_and_line_anchors() {
        let md = "# Linum MD\n\nCalm **bold** *italic* ~~old~~ `code`.\n\n```rust,no_run\nfn main() {}\n```\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 3);
        assert_eq!(blocks[0].kind, BlockKind::Heading { level: 1 });
        assert_eq!(blocks[0].start_line, 0);
        assert_eq!(blocks[0].text, "Linum MD");

        assert_eq!(blocks[1].kind, BlockKind::Paragraph);
        assert_eq!(blocks[1].start_line, 2);
        assert_eq!(blocks[1].text, "Calm bold italic old code.");
        assert_eq!(blocks[1].spans.len(), 4);
        assert_eq!(blocks[1].spans[0].style, InlineStyle::Strong);
        assert_eq!(blocks[1].spans[1].style, InlineStyle::Emphasis);
        assert_eq!(blocks[1].spans[2].style, InlineStyle::Strikethrough);
        assert_eq!(blocks[1].spans[3].style, InlineStyle::Code);

        assert_eq!(
            blocks[2].kind,
            BlockKind::CodeBlock {
                language: "rust".to_string()
            }
        );
        assert_eq!(blocks[2].text, "fn main() {}");
        assert_eq!(blocks[2].start_line, 4);
        assert_eq!(blocks[2].end_line, 6);
    }

    #[test]
    fn soft_break_joins_with_space_hard_break_inserts_newline_and_no_smart_punctuation() {
        let md = "Title line 1\nTitle line 2\n===\n\nRun --flag \"exact\"...\nwrapped line  \nsecond line\\\nthird line\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].kind, BlockKind::Heading { level: 1 });
        assert_eq!(blocks[0].text, "Title line 1 Title line 2");
        assert_eq!(
            blocks[1].text,
            "Run --flag \"exact\"... wrapped line\nsecond line\nthird line"
        );
    }

    #[test]
    fn parses_nested_lists_without_parent_end_line_overlap_and_preserves_empty_ordered_item() {
        let md = "- [x] Done 🌿\n  - [ ] Nested\n\n3. Third\n4. Fourth\n\n---\n\n1. \n   ```rust\n   let x = 1;\n   ```\n2. Next\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 8);
        assert_eq!(
            blocks[0].kind,
            BlockKind::ListItem {
                ordered: false,
                ordinal: 0,
                depth: 0,
                checked: Some(true),
            }
        );
        assert_eq!(blocks[0].start_line, 0);
        assert_eq!(blocks[0].end_line, 0);

        assert_eq!(
            blocks[1].kind,
            BlockKind::ListItem {
                ordered: false,
                ordinal: 0,
                depth: 1,
                checked: Some(false),
            }
        );
        assert_eq!(blocks[1].start_line, 1);
        assert_eq!(blocks[1].end_line, 1);

        assert_eq!(
            blocks[2].kind,
            BlockKind::ListItem {
                ordered: true,
                ordinal: 3,
                depth: 0,
                checked: None,
            }
        );
        assert_eq!(
            blocks[3].kind,
            BlockKind::ListItem {
                ordered: true,
                ordinal: 4,
                depth: 0,
                checked: None,
            }
        );
        assert_eq!(blocks[4].kind, BlockKind::ThematicBreak);
        // Empty ordered item 1. before nested fenced code block is preserved.
        assert_eq!(
            blocks[5].kind,
            BlockKind::ListItem {
                ordered: true,
                ordinal: 1,
                depth: 0,
                checked: None,
            }
        );
        assert_eq!(
            blocks[6].kind,
            BlockKind::CodeBlock {
                language: "rust".to_string()
            }
        );
        assert_eq!(
            blocks[7].kind,
            BlockKind::ListItem {
                ordered: true,
                ordinal: 2,
                depth: 0,
                checked: None,
            }
        );
    }

    #[test]
    fn parses_nested_blockquotes_and_embedded_rule_in_order() {
        let md = "> outer\n> > inner\n> ---\n> after\n\nNext\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 5);
        assert_eq!(blocks[0].kind, BlockKind::BlockQuote { depth: 1 });
        assert_eq!(blocks[0].text, "outer");
        assert_eq!(blocks[1].kind, BlockKind::BlockQuote { depth: 2 });
        assert_eq!(blocks[1].text, "inner");
        assert_eq!(blocks[2].kind, BlockKind::ThematicBreak);
        assert_eq!(blocks[3].kind, BlockKind::BlockQuote { depth: 1 });
        assert_eq!(blocks[3].text, "after");
        assert_eq!(blocks[4].kind, BlockKind::Paragraph);
        assert_eq!(blocks[4].start_line, 5);
    }

    #[test]
    fn parses_gfm_table_alignments_cell_br_and_inline_styles() {
        let md = "| Left | Center | Right |\n|:---|:---:|---:|\n| **A**<br />B | `C` | [D](https://linum.app) |\n";
        let blocks = parse_blocks(md);

        assert_eq!(blocks.len(), 1);
        let BlockKind::Table {
            alignments,
            column_count,
            row_count,
            cells,
        } = &blocks[0].kind
        else {
            assert_eq!(blocks.len(), 0);
            return;
        };

        assert_eq!(*column_count, 3);
        assert_eq!(*row_count, 2);
        assert_eq!(
            alignments,
            &vec![
                TableAlignment::Left,
                TableAlignment::Center,
                TableAlignment::Right,
            ]
        );
        assert_eq!(cells.len(), 6);
        assert!(cells[0].is_header);
        assert!(!cells[3].is_header);
        assert_eq!(cells[3].text, "A\nB");
        assert_eq!(cells[3].spans[0].style, InlineStyle::Strong);
        assert_eq!(cells[4].spans[0].style, InlineStyle::Code);
        assert_eq!(cells[5].spans[0].style, InlineStyle::Link);
        assert_eq!(
            cells[5].spans[0].link_target.as_deref(),
            Some("https://linum.app")
        );
    }

    #[test]
    fn parses_email_autolinks_images_html_blocks_and_ignores_html_comments() {
        let md = "\
Contact <dev@linum.app> or <https://linum.app>.

See ![Linum logo](logo.png) and ![](empty.png) and [![CI](badge.svg)](https://ci.linum.app).

<!-- hidden comment -->

<details>
<summary>Notes</summary>
</details>
";
        let blocks = parse_blocks(md);
        assert_eq!(blocks.len(), 3);

        assert_eq!(
            blocks[0].spans[0].link_target.as_deref(),
            Some("mailto:dev@linum.app")
        );
        assert_eq!(
            blocks[0].spans[1].link_target.as_deref(),
            Some("https://linum.app")
        );

        assert_eq!(blocks[1].text, "See [Linum logo] and [image] and [CI].");
        assert_eq!(blocks[1].spans.len(), 3);
        assert_eq!(blocks[1].spans[0].link_target.as_deref(), Some("logo.png"));
        assert_eq!(blocks[1].spans[1].link_target.as_deref(), Some("empty.png"));
        assert_eq!(
            blocks[1].spans[2].link_target.as_deref(),
            Some("https://ci.linum.app")
        );

        assert_eq!(
            blocks[2].kind,
            BlockKind::CodeBlock {
                language: "html".to_string()
            }
        );
        assert!(blocks[2].text.contains("<details>"));
    }

    #[test]
    fn parse_document_matches_linum_core_lines_across_crlf_and_unicode_separators() {
        let raw = "# Heading\r\n\r\nLine\u{2028}with separator\r\n\r\n## Second\r\n";
        let doc = Document::from_text(DocumentId(1), raw);
        let blocks = parse_document(&doc);

        assert_eq!(blocks.len(), 3);
        assert_eq!(blocks[0].start_line, 0);
        assert_eq!(blocks[1].start_line, 2);
        assert_eq!(blocks[2].start_line, 4);
        assert_eq!(doc.line_text(4).ok().as_deref(), Some("## Second\r\n"));
    }

    #[test]
    fn inline_utf16_offsets_handle_cyrillic_emoji_empty_inputs_and_toc_lookup() {
        assert_eq!(parse_blocks(""), Vec::new());
        assert_eq!(parse_blocks("   \n\n\t\n"), Vec::new());

        let md = "\n\n# Заголовок 1\n\n🌿 [**Лён**](https://example.org)\n\n## Раздел 2\n";
        let blocks = parse_blocks(md);

        // "🌿 " is 3 UTF-16 units -> "Лён" spans [3..6).
        assert_eq!(blocks[1].text, "🌿 Лён");
        assert_eq!(blocks[1].spans.len(), 2);
        for span in &blocks[1].spans {
            assert_eq!(span.start_utf16, 3);
            assert_eq!(span.end_utf16, 6);
        }

        let toc = extract_toc(&blocks);
        assert_eq!(toc.len(), 2);
        assert_eq!(toc[0].block_index, 0);
        assert_eq!(toc[1].block_index, 2);
        assert_eq!(toc[1].heading_level, 2);
        assert_eq!(find_block_for_line(&[], 0), None);
        assert_eq!(find_block_for_line(&blocks, 0), Some(0)); // leading blank line
        assert_eq!(find_block_for_line(&blocks, 2), Some(0));
        assert_eq!(find_block_for_line(&blocks, 6), Some(2));
        assert_eq!(find_block_for_line(&blocks, 99), Some(2));
    }

    #[test]
    fn find_block_for_line_returns_first_block_on_duplicate_start_lines() {
        let blocks = vec![
            RenderBlock {
                kind: BlockKind::Paragraph,
                start_line: 0,
                end_line: 0,
                text: "a".to_string(),
                spans: Vec::new(),
            },
            RenderBlock {
                kind: BlockKind::Paragraph,
                start_line: 2,
                end_line: 2,
                text: "b1".to_string(),
                spans: Vec::new(),
            },
            RenderBlock {
                kind: BlockKind::Paragraph,
                start_line: 2,
                end_line: 3,
                text: "b2".to_string(),
                spans: Vec::new(),
            },
            RenderBlock {
                kind: BlockKind::Paragraph,
                start_line: 5,
                end_line: 5,
                text: "c".to_string(),
                spans: Vec::new(),
            },
        ];

        assert_eq!(find_block_for_line(&blocks, 2), Some(1));
        assert_eq!(find_block_for_line(&blocks, 3), Some(2));
        assert_eq!(find_block_for_line(&blocks, 4), Some(2));
    }

    #[test]
    fn truncates_multibyte_language_and_sanitizes_control_chars_in_urls() {
        let lang = "🦀".repeat(30); // 120 bytes -> truncated safely on char boundary <= 64
        let md = format!("```{lang}\ncode\n```\n\n[x](<https://a.test/\u{0007}ok>)\n");
        let blocks = parse_blocks(&md);
        let BlockKind::CodeBlock { language } = &blocks[0].kind else {
            assert_eq!(blocks.len(), 0);
            return;
        };
        assert!(language.len() <= MAX_LANGUAGE_BYTES);
        assert_eq!(language.len() % 4, 0);
        assert_eq!(
            blocks[1].spans[0].link_target.as_deref(),
            Some("https://a.test/ok")
        );
        assert_eq!(
            sanitize_link_url("  https://a.test/\u{0000}\u{0007}\nok  "),
            "https://a.test/ok"
        );

        let long_url = format!("https://example.org/{}", "я".repeat(3_000));
        let sanitized = sanitize_link_url(&long_url);
        assert!(sanitized.len() <= MAX_LINK_URL_BYTES);
    }

    #[test]
    fn parses_inline_and_display_latex_math_blocks_and_preserves_currency_prices() {
        let md = "\
Energy is $E = mc^2$ and costs $5 or $10.

Consider:
$$
\\int_0^1 x^2\\,dx = \\frac{1}{3}
$$
**after** $x$.

| Expr | Value |
|---|---|
| $\\alpha + \\beta$ | $$\\pi$$ |
";
        let blocks = parse_blocks(md);
        assert_eq!(blocks.len(), 5);

        // Paragraph 0: inline math for `E = mc^2`, currency `$5 or $10` stays plain text.
        assert_eq!(blocks[0].kind, BlockKind::Paragraph);
        assert_eq!(blocks[0].spans.len(), 1);
        assert_eq!(blocks[0].spans[0].style, InlineStyle::Math);
        assert!(blocks[0].spans[0].math_ast.is_some());
        assert!(blocks[0].text.contains("$5 or $10"));

        // Paragraph 1 ("Consider:"), MathBlock 2, continuation Paragraph 3 ("after x."), Table 4.
        assert_eq!(blocks[1].kind, BlockKind::Paragraph);
        assert_eq!(blocks[1].text, "Consider:");
        assert!(matches!(blocks[2].kind, BlockKind::MathBlock { .. }));
        assert!(blocks[2].text.contains(r"\int_0^1"));
        assert_eq!(blocks[3].kind, BlockKind::Paragraph);
        assert_eq!(blocks[3].text, "after x.");
        assert!(
            blocks[3]
                .spans
                .iter()
                .any(|s| s.style == InlineStyle::Strong)
        );
        assert!(blocks[3].spans.iter().any(|s| s.style == InlineStyle::Math));

        let BlockKind::Table { cells, .. } = &blocks[4].kind else {
            assert!(matches!(blocks[4].kind, BlockKind::Table { .. }));
            return;
        };
        assert_eq!(cells[2].spans[0].style, InlineStyle::Math);
        assert_eq!(cells[3].spans[0].style, InlineStyle::Math);

        // I4 regression: paragraph before DisplayMath must not overlap MathBlock's end_line.
        assert!(blocks[1].end_line < blocks[2].start_line);

        // C3 regression: tight list item containing DisplayMath must preserve trailing text.
        let list_md = "- Before $$x^2$$ after\n";
        let list_blocks = parse_blocks(list_md);
        assert_eq!(list_blocks.len(), 3);
        assert!(matches!(list_blocks[0].kind, BlockKind::ListItem { .. }));
        assert!(matches!(list_blocks[1].kind, BlockKind::MathBlock { .. }));
        assert_eq!(list_blocks[2].kind, BlockKind::Paragraph);
        assert!(list_blocks[2].text.contains("after"));

        // I3 regression: DisplayMath wrapped inside bold/link stays inline and preserves spans.
        let wrapped_md = "**bold $$x^2$$ end** and [go $$y$$](https://linum.app)\n";
        let wrapped = parse_blocks(wrapped_md);
        assert_eq!(wrapped.len(), 1);
        assert!(
            wrapped[0]
                .spans
                .iter()
                .any(|s| s.style == InlineStyle::Strong)
        );
        assert!(
            wrapped[0]
                .spans
                .iter()
                .any(|s| s.style == InlineStyle::Link)
        );
        assert_eq!(
            wrapped[0]
                .spans
                .iter()
                .filter(|s| s.style == InlineStyle::Math)
                .count(),
            2
        );
    }

    #[test]
    fn parses_latex_paren_and_bracket_math_preserving_lines_and_code() {
        let md = concat!(
            "Derivative \\( y' \\) and \\(a\\)\\(b\\) here.\n",
            "\n",
            "\\[\n",
            "E = mc^2 \\tag{1}\n",
            "\\]\n",
            "\n",
            "After line 6.\n",
            "\n",
            "`\\(not math\\)` and [link](https://linum.app) and \\[esc](https://linum.app)\n",
            "\n",
            "```\n",
            "\\[not math\\]\n",
            "```\n",
            "<!-- \\(comment\\) -->\n",
            "Escaped \\\\(not math\\)\n",
            "Cost \\( \\text{price } $5 \\) done.\n",
        );
        let blocks = parse_blocks(md);

        // Paragraph 0 has three inline math spans (`y'`, `a`, `b`).
        assert_eq!(blocks[0].kind, BlockKind::Paragraph);
        assert_eq!(blocks[0].start_line, 0);
        let p0_math_count = blocks[0]
            .spans
            .iter()
            .filter(|s| s.style == InlineStyle::Math && s.math_ast.is_some())
            .count();
        assert_eq!(p0_math_count, 3);

        // Display block `\[ ... \]` stays strictly anchored to lines 2..=4.
        assert_eq!(blocks[1].start_line, 2);
        assert_eq!(blocks[1].end_line, 4);
        assert!(matches!(
            blocks[1].kind,
            BlockKind::MathBlock {
                ast: linum_math::MathNode::Tagged { starred: false, .. }
            }
        ));

        // Paragraph after `\[...\]` stays anchored to exact line 6!
        assert_eq!(blocks[2].kind, BlockKind::Paragraph);
        assert_eq!(blocks[2].text, "After line 6.");
        assert_eq!(blocks[2].start_line, 6);

        // Inline code and escaped link `\[esc](...)` are untouched.
        assert_eq!(blocks[3].kind, BlockKind::Paragraph);
        assert!(blocks[3].spans.iter().all(|s| s.style != InlineStyle::Math));
        assert!(blocks[3].text.contains("\\(not math\\)"));

        // Fenced code block preserves `\[not math\]` verbatim.
        assert!(matches!(blocks[4].kind, BlockKind::CodeBlock { .. }));
        assert!(blocks[4].text.contains(r"\[not math\]"));

        // Final paragraph: `\\(` stays literal, while `\(...\)` containing bare `$` parses cleanly.
        let tail = blocks.last();
        assert!(tail.is_some());
        if let Some(last) = tail {
            assert_eq!(
                last.spans
                    .iter()
                    .filter(|s| s.style == InlineStyle::Math)
                    .count(),
                1
            );
            assert!(last.text.contains("price"));
        }
    }

    #[test]
    fn normalizes_latex_delimiters_safely_across_quotes_links_lists_and_unclosed_dollars() {
        // Review regressions: C2 (fence inside blockquote), C3 (escaped link before `\[x\]`),
        // C4 (list continuation math), I5 (backticked closer inside `\(...\)`), I6 (unclosed `$$`).
        let edge_md = concat!(
            "> ```\n",
            "> \\(code\\)\n",
            "> ```\n",
            "\n",
            "See \\[link](https://linum.app) and \\[x\\].\n",
            "\n",
            "10. Item\n",
            "    \\(y'\\)\n",
            "\n",
            "Price $$100\n",
            "\n",
            "After unclosed \\(z\\).\n",
            "\n",
            "\\(a `\\)` b\\)\n",
            "\n",
            "\\(\ny'\n\\)\n",
        );
        let edge_blocks = parse_blocks(edge_md);
        // C2: fenced code inside blockquote keeps `\(code\)` literal.
        assert!(
            edge_blocks
                .iter()
                .any(|b| matches!(b.kind, BlockKind::CodeBlock { .. })
                    && b.text.contains(r"\(code\)"))
        );
        // C3: escaped link is NOT swallowed into display math; `\[x\]` IS a math block.
        assert!(
            edge_blocks
                .iter()
                .any(|b| b.kind == BlockKind::Paragraph && b.text.contains("https://linum.app"))
        );
        assert!(
            edge_blocks
                .iter()
                .any(|b| matches!(b.kind, BlockKind::MathBlock { .. }))
        );
        // C4: list-continuation `\(y'\)` parses as inline math.
        assert!(
            edge_blocks
                .iter()
                .any(|b| b.spans.iter().any(|s| s.style == InlineStyle::Math)
                    && b.text.contains("y'"))
        );
        // I6: unclosed `$$100` resets on blank line so `\(z\)` still parses as math.
        assert!(edge_blocks.iter().any(|b| b.text.contains("After unclosed")
            && b.spans.iter().any(|s| s.style == InlineStyle::Math)));
        // I5: backticked `\)` inside `\(...\)` does not prematurely close inline math.
        assert!(edge_blocks.iter().any(|b| {
            b.spans
                .iter()
                .any(|s| s.style == InlineStyle::Math && b.text.contains(r"\)"))
        }));
    }
}
