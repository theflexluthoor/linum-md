//! Strictly linear-time `O(n)` inline Markdown + GFM scanner producing sorted,
//! non-overlapping UTF-16 [`HighlightSpan`] entries.

use std::collections::HashMap;

use crate::model::{HighlightSpan, LineState, MAX_SPANS_PER_LINE, TokenKind};

/// Maximum single-line byte length scanned for inline syntax (prevents frame drops on
/// pathological minified single-line files).
pub(crate) const MAX_INLINE_SCAN_BYTES: usize = 65_536;

/// Maximum length of a single inline HTML tag or autolink (`<...>`) scanned on one line.
const MAX_INLINE_HTML_TAG_BYTES: usize = 256;

/// Number of small backtick run lengths stored inline without heap allocation.
const BACKTICK_CACHE_SLOTS: usize = 16;

/// Sink receiving emitted highlight spans, allowing [`crate::scan_line_state`] and
/// [`crate::highlight_line_with_state`] to share one exact scanning implementation with zero
/// heap allocation in state-only mode.
pub(crate) trait SpanSink {
    fn is_collecting(&self) -> bool;
    fn push(&mut self, start_utf16: usize, end_utf16: usize, kind: TokenKind);
    fn extend_or_push_html_tag(&mut self, start_utf16: usize, end_utf16: usize);
}

pub(crate) struct VecSink<'a>(pub(crate) &'a mut Vec<HighlightSpan>);

impl SpanSink for VecSink<'_> {
    fn is_collecting(&self) -> bool {
        true
    }

    fn push(&mut self, start_utf16: usize, end_utf16: usize, kind: TokenKind) {
        if self.0.len() >= MAX_SPANS_PER_LINE {
            return;
        }
        if let (Ok(start), Ok(end)) = (u32::try_from(start_utf16), u32::try_from(end_utf16))
            && start < end
        {
            self.0.push(HighlightSpan {
                start_utf16: start,
                end_utf16: end,
                kind,
            });
        }
    }

    fn extend_or_push_html_tag(&mut self, start_utf16: usize, end_utf16: usize) {
        if let Some(last) = self.0.last_mut()
            && last.kind == TokenKind::HtmlTag
            && let Ok(end) = u32::try_from(end_utf16)
            && end > last.end_utf16
            && (last.end_utf16 as usize) == start_utf16
        {
            last.end_utf16 = end;
            return;
        }
        self.push(start_utf16, end_utf16, TokenKind::HtmlTag);
    }
}

pub(crate) struct NoopSink;

impl SpanSink for NoopSink {
    fn is_collecting(&self) -> bool {
        false
    }

    fn push(&mut self, _start_utf16: usize, _end_utf16: usize, _kind: TokenKind) {}

    fn extend_or_push_html_tag(&mut self, _start_utf16: usize, _end_utf16: usize) {}
}

#[derive(Clone, Copy)]
enum DelimSlot {
    DoubleStar = 0,
    SingleStar = 1,
    DoubleUnder = 2,
    SingleUnder = 3,
    DoubleTilde = 4,
}

enum AngleOutcome {
    NotMatched,
    Consumed,
    EnterHtmlComment,
}

/// `O(1)` lookup table of the rightmost start offset for every backtick run length on a line.
struct BacktickIndex {
    small: [usize; BACKTICK_CACHE_SLOTS],
    large: Option<HashMap<usize, usize>>,
}

impl BacktickIndex {
    fn build(bytes: &[u8]) -> Self {
        let mut small = [0usize; BACKTICK_CACHE_SLOTS];
        let mut large: Option<HashMap<usize, usize>> = None;
        let mut i = 0;
        while i < bytes.len() {
            if bytes[i] == b'`' {
                let run = count_same_byte(bytes, i, b'`');
                if run < BACKTICK_CACHE_SLOTS {
                    small[run] = i;
                } else {
                    large.get_or_insert_with(HashMap::new).insert(run, i);
                }
                i += run;
            } else {
                i += 1;
            }
        }
        Self { small, large }
    }

    fn has_later(&self, run_len: usize, pos: usize) -> bool {
        if run_len < BACKTICK_CACHE_SLOTS {
            self.small[run_len] > pos
        } else {
            self.large
                .as_ref()
                .and_then(|map| map.get(&run_len))
                .is_some_and(|&last| last > pos)
        }
    }
}

/// Scans `slice` (which begins at `base_utf16` within its owning line) for inline Markdown
/// syntax, appending strictly ascending non-overlapping spans into `sink`.
///
/// When `fill_gap_kind` is `Some(kind)` (for example [`TokenKind::HeadingText`]), every
/// un-highlighted segment between emitted inline spans is filled with `kind`.
///
/// Returns `LineState::InHtmlComment` if an unclosed `<!--` starts on this line; otherwise
/// returns `LineState::Normal`.
pub(crate) fn scan_inline_spans<S: SpanSink>(
    slice: &str,
    base_utf16: usize,
    highlight_table_pipes: bool,
    fill_gap_kind: Option<TokenKind>,
    sink: &mut S,
) -> LineState {
    if slice.is_empty() {
        return LineState::Normal;
    }

    let limit = truncate_to_char_boundary(slice, MAX_INLINE_SCAN_BYTES);
    let scan_slice = &slice[..limit];
    let mut scanner = InlineScanner::new(
        scan_slice,
        base_utf16,
        highlight_table_pipes,
        fill_gap_kind,
        sink,
    );
    let exit_state = scanner.run();

    if limit < slice.len() && scanner.sink.is_collecting() {
        let tail_start = scanner.utf16_pos;
        let tail_end = tail_start.saturating_add(slice[limit..].encode_utf16().count());
        if exit_state == LineState::InHtmlComment {
            scanner.sink.extend_or_push_html_tag(tail_start, tail_end);
        } else if let Some(gap_kind) = fill_gap_kind {
            scanner.sink.push(tail_start, tail_end, gap_kind);
        }
    }

    exit_state
}

struct InlineScanner<'a, S: SpanSink> {
    slice: &'a str,
    bytes: &'a [u8],
    byte_pos: usize,
    utf16_pos: usize,
    gap_start_utf16: usize,
    highlight_table_pipes: bool,
    fill_gap_kind: Option<TokenKind>,
    sink: &'a mut S,
    backticks: BacktickIndex,
    /// Lazily computed `O(n)` matching `)` offsets keyed by the `(` offset of `](` link openers.
    link_parens: Option<HashMap<usize, usize>>,
    exhausted_delim: [bool; 5],
    /// `[inline $, display $$, inline \(...\), inline \[...\]]` exhaustion flags for `O(n)` scanning.
    exhausted_math: [bool; 4],
}

impl<'a, S: SpanSink> InlineScanner<'a, S> {
    fn new(
        slice: &'a str,
        base_utf16: usize,
        highlight_table_pipes: bool,
        fill_gap_kind: Option<TokenKind>,
        sink: &'a mut S,
    ) -> Self {
        let bytes = slice.as_bytes();
        let backticks = BacktickIndex::build(bytes);
        Self {
            slice,
            bytes,
            byte_pos: 0,
            utf16_pos: base_utf16,
            gap_start_utf16: base_utf16,
            highlight_table_pipes,
            fill_gap_kind,
            sink,
            backticks,
            link_parens: None,
            exhausted_delim: [false; 5],
            exhausted_math: [false; 4],
        }
    }

    fn run(&mut self) -> LineState {
        while self.byte_pos < self.bytes.len() {
            if let Some(exit_state) = self.step() {
                return exit_state;
            }
        }
        self.flush_gap();
        LineState::Normal
    }

    fn step(&mut self) -> Option<LineState> {
        let b = self.bytes[self.byte_pos];
        match b {
            b'\\' => {
                if !self.try_paren_or_bracket_math() && !self.try_escape() {
                    self.advance_one_char();
                }
            }
            b'`' => {
                if !self.try_inline_code() {
                    self.advance_run(b'`');
                }
            }
            b'$' => {
                if !self.try_inline_or_display_math() {
                    self.advance_run(b'$');
                }
            }
            b'<' => match self.try_angle_construct() {
                AngleOutcome::NotMatched => self.advance_one_char(),
                AngleOutcome::Consumed => {}
                AngleOutcome::EnterHtmlComment => return Some(LineState::InHtmlComment),
            },
            b'!' if self.bytes.get(self.byte_pos + 1) == Some(&b'[') => {
                if !self.try_link_or_image(true) {
                    self.advance_one_char();
                }
            }
            b'[' => {
                if !self.try_link_or_image(false) {
                    self.advance_one_char();
                }
            }
            b'*' | b'_' | b'~' => {
                if !self.try_emphasis_or_strike(b) {
                    self.advance_one_char();
                }
            }
            b'|' if self.highlight_table_pipes => {
                self.emit_token_bytes(1, TokenKind::TableDelimiter);
            }
            _ => self.advance_one_char(),
        }
        None
    }

    fn try_paren_or_bracket_math(&mut self) -> bool {
        let start = self.byte_pos;
        let Some(&next) = self.bytes.get(start + 1) else {
            return false;
        };
        let (close_byte, slot_idx) = match next {
            b'(' => (b')', 2),
            b'[' => (b']', 3),
            _ => return false,
        };
        if self.exhausted_math[slot_idx] {
            return false;
        }
        let content_start = start + 2;
        let Some(close_pos) =
            find_closing_backslash_delim(self.bytes, &self.backticks, content_start, close_byte)
        else {
            self.exhausted_math[slot_idx] = true;
            return false;
        };
        if close_pos == content_start {
            return false;
        }
        self.emit_token_bytes(2, TokenKind::MathDelimiter);
        self.emit_token_bytes(close_pos - content_start, TokenKind::MathContent);
        self.emit_token_bytes(2, TokenKind::MathDelimiter);
        true
    }

    fn try_escape(&mut self) -> bool {
        if let Some(&next) = self.bytes.get(self.byte_pos + 1)
            && next.is_ascii_punctuation()
        {
            self.emit_token_bytes(1, TokenKind::MarkupPunctuation);
            self.advance_one_char();
            return true;
        }
        false
    }

    fn try_inline_code(&mut self) -> bool {
        let start = self.byte_pos;
        let run_len = count_same_byte(self.bytes, start, b'`');
        if run_len == 0 || !self.backticks.has_later(run_len, start) {
            return false;
        }
        let mut cursor = start + run_len;
        while cursor < self.bytes.len() {
            if self.bytes[cursor] == b'`' {
                let close_len = count_same_byte(self.bytes, cursor, b'`');
                if close_len == run_len {
                    self.emit_token_bytes(cursor + close_len - start, TokenKind::InlineCode);
                    return true;
                }
                cursor += close_len;
            } else {
                cursor += 1;
            }
        }
        false
    }

    fn try_inline_or_display_math(&mut self) -> bool {
        let start = self.byte_pos;
        let run = count_same_byte(self.bytes, start, b'$');
        if run == 2 {
            if self.exhausted_math[1] {
                return false;
            }
            let content_start = start + 2;
            let Some(close_pos) =
                find_closing_double_dollar(self.bytes, &self.backticks, content_start)
            else {
                self.exhausted_math[1] = true;
                return false;
            };
            if close_pos == content_start {
                return false;
            }
            self.emit_token_bytes(2, TokenKind::MathDelimiter);
            self.emit_token_bytes(close_pos - content_start, TokenKind::MathContent);
            self.emit_token_bytes(2, TokenKind::MathDelimiter);
            return true;
        }
        if run == 1 {
            if self.exhausted_math[0] {
                return false;
            }
            let content_start = start + 1;
            let Some(first_ch) = self.slice[content_start..].chars().next() else {
                self.exhausted_math[0] = true;
                return false;
            };
            if first_ch.is_whitespace() || first_ch == '$' {
                return false;
            }
            let Some(close_pos) =
                find_closing_single_dollar(self.slice, &self.backticks, content_start)
            else {
                self.exhausted_math[0] = true;
                return false;
            };
            if close_pos == content_start {
                return false;
            }
            self.emit_token_bytes(1, TokenKind::MathDelimiter);
            self.emit_token_bytes(close_pos - content_start, TokenKind::MathContent);
            self.emit_token_bytes(1, TokenKind::MathDelimiter);
            return true;
        }
        false
    }

    fn try_angle_construct(&mut self) -> AngleOutcome {
        let rest = &self.slice[self.byte_pos..];
        if rest.starts_with("<!--") {
            return self.consume_html_comment();
        }
        if let Some(inner_len) = match_autolink(rest) {
            self.emit_token_bytes(1, TokenKind::MarkupPunctuation);
            self.emit_token_bytes(inner_len, TokenKind::LinkUrl);
            self.emit_token_bytes(1, TokenKind::MarkupPunctuation);
            return AngleOutcome::Consumed;
        }
        if let Some(tag_len) = match_inline_html_tag(rest) {
            self.emit_token_bytes(tag_len, TokenKind::HtmlTag);
            return AngleOutcome::Consumed;
        }
        AngleOutcome::NotMatched
    }

    fn consume_html_comment(&mut self) -> AngleOutcome {
        let rest = &self.slice[self.byte_pos..];
        if let Some(rel_end) = rest[4..].find("-->") {
            let total_len = 4 + rel_end + 3;
            self.emit_token_bytes(total_len, TokenKind::HtmlTag);
            return AngleOutcome::Consumed;
        }
        let remaining = self.bytes.len() - self.byte_pos;
        self.emit_token_bytes(remaining, TokenKind::HtmlTag);
        AngleOutcome::EnterHtmlComment
    }

    fn try_link_or_image(&mut self, is_image: bool) -> bool {
        let prefix_len = if is_image { 2 } else { 1 };
        let label_start = self.byte_pos + prefix_len;
        let Some(label_end) = find_simple_closing_bracket(self.bytes, label_start) else {
            return false;
        };
        if self.bytes.get(label_end + 1) != Some(&b'(') {
            return false;
        }
        let open_paren = label_end + 1;
        let Some(url_end) = self.find_matching_link_paren(open_paren) else {
            return false;
        };

        let url_start = open_paren + 1;
        self.emit_token_bytes(prefix_len, TokenKind::MarkupPunctuation);
        if label_end > label_start {
            self.emit_token_bytes(label_end - label_start, TokenKind::LinkText);
        }
        self.emit_token_bytes(2, TokenKind::MarkupPunctuation); // "]("
        if url_end > url_start {
            self.emit_token_bytes(url_end - url_start, TokenKind::LinkUrl);
        }
        self.emit_token_bytes(1, TokenKind::MarkupPunctuation); // ")"
        true
    }

    fn find_matching_link_paren(&mut self, open_paren: usize) -> Option<usize> {
        let bytes = self.bytes;
        let map = self
            .link_parens
            .get_or_insert_with(|| build_link_paren_map(bytes));
        map.get(&open_paren).copied()
    }

    fn try_emphasis_or_strike(&mut self, delim: u8) -> bool {
        let is_double = self.bytes.get(self.byte_pos + 1) == Some(&delim);
        if delim == b'~' && !is_double {
            return false;
        }

        let (delim_len, slot, token_kind) = match (delim, is_double) {
            (b'*', true) => (2, DelimSlot::DoubleStar, TokenKind::Strong),
            (b'*', false) => (1, DelimSlot::SingleStar, TokenKind::Emphasis),
            (b'_', true) => (2, DelimSlot::DoubleUnder, TokenKind::Strong),
            (b'_', false) => (1, DelimSlot::SingleUnder, TokenKind::Emphasis),
            (b'~', true) => (2, DelimSlot::DoubleTilde, TokenKind::Strikethrough),
            _ => return false,
        };

        if self.exhausted_delim[slot as usize] {
            return false;
        }
        if !is_valid_opener(self.slice, self.byte_pos, delim, delim_len) {
            return false;
        }

        let content_start = self.byte_pos + delim_len;
        let Some(close_pos) =
            find_closing_delim(self.slice, &self.backticks, content_start, delim, delim_len)
        else {
            self.exhausted_delim[slot as usize] = true;
            return false;
        };
        if close_pos == content_start {
            return false;
        }

        self.emit_token_bytes(delim_len, TokenKind::MarkupPunctuation);
        self.emit_token_bytes(close_pos - content_start, token_kind);
        self.emit_token_bytes(delim_len, TokenKind::MarkupPunctuation);
        true
    }

    fn emit_token_bytes(&mut self, byte_len: usize, kind: TokenKind) {
        self.flush_gap();
        let end_byte = (self.byte_pos + byte_len).min(self.bytes.len());
        if self.sink.is_collecting() {
            let start_utf16 = self.utf16_pos;
            let segment = &self.slice[self.byte_pos..end_byte];
            self.utf16_pos = self
                .utf16_pos
                .saturating_add(segment.encode_utf16().count());
            self.sink.push(start_utf16, self.utf16_pos, kind);
            self.gap_start_utf16 = self.utf16_pos;
        }
        self.byte_pos = end_byte;
    }

    fn flush_gap(&mut self) {
        if self.sink.is_collecting()
            && let Some(gap_kind) = self.fill_gap_kind
            && self.gap_start_utf16 < self.utf16_pos
        {
            self.sink
                .push(self.gap_start_utf16, self.utf16_pos, gap_kind);
        }
        self.gap_start_utf16 = self.utf16_pos;
    }

    fn advance_one_char(&mut self) {
        if let Some(ch) = self.slice[self.byte_pos..].chars().next() {
            self.byte_pos += ch.len_utf8();
            if self.sink.is_collecting() {
                self.utf16_pos = self.utf16_pos.saturating_add(ch.len_utf16());
            }
        } else {
            self.byte_pos = self.bytes.len();
        }
    }

    fn advance_run(&mut self, byte: u8) {
        let len = count_same_byte(self.bytes, self.byte_pos, byte).max(1);
        self.byte_pos = (self.byte_pos + len).min(self.bytes.len());
        if self.sink.is_collecting() {
            self.utf16_pos = self.utf16_pos.saturating_add(len);
        }
    }
}

/// Single `O(n)` stack pass mapping each `(` immediately preceded by `]` to its balanced
/// closing `)` byte offset. Guarantees `O(n)` total link scanning on any adversarial input.
fn build_link_paren_map(bytes: &[u8]) -> HashMap<usize, usize> {
    let mut map = HashMap::new();
    let mut stack: Vec<usize> = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'\\' => i += 2,
            b'(' => {
                stack.push(i);
                i += 1;
            }
            b')' => {
                if let Some(open) = stack.pop()
                    && open > 0
                    && bytes[open - 1] == b']'
                {
                    map.insert(open, i);
                }
                i += 1;
            }
            _ => i += 1,
        }
    }
    map
}

fn count_same_byte(bytes: &[u8], start: usize, target: u8) -> usize {
    bytes[start..].iter().take_while(|&&b| b == target).count()
}

fn is_valid_opener(slice: &str, pos: usize, delim: u8, delim_len: usize) -> bool {
    let Some(after) = slice[pos + delim_len..].chars().next() else {
        return false;
    };
    if after.is_whitespace() || after == char::from(delim) {
        return false;
    }
    if delim == b'_'
        && let Some(before) = slice[..pos].chars().next_back()
        && before.is_alphanumeric()
    {
        return false;
    }
    true
}

fn is_valid_closer(slice: &str, pos: usize, delim: u8, delim_len: usize) -> bool {
    let Some(before) = slice[..pos].chars().next_back() else {
        return false;
    };
    if before.is_whitespace() {
        return false;
    }
    if delim == b'_'
        && let Some(after) = slice[pos + delim_len..].chars().next()
        && after.is_alphanumeric()
    {
        return false;
    }
    true
}

fn find_closing_delim(
    slice: &str,
    backticks: &BacktickIndex,
    start: usize,
    delim: u8,
    delim_len: usize,
) -> Option<usize> {
    let bytes = slice.as_bytes();
    let mut i = start;
    while i + delim_len <= bytes.len() {
        match bytes[i] {
            b'\\' => i += 2,
            b'`' => {
                let run = count_same_byte(bytes, i, b'`');
                if !backticks.has_later(run, i) {
                    i += run;
                    continue;
                }
                i = skip_matching_backtick_run(bytes, i, run);
            }
            b if b == delim => {
                let run = count_same_byte(bytes, i, delim);
                if run >= delim_len && is_valid_closer(slice, i, delim, delim_len) {
                    return Some(i);
                }
                i += run;
            }
            _ => i += 1,
        }
    }
    None
}

fn skip_matching_backtick_run(bytes: &[u8], start: usize, run: usize) -> usize {
    let mut j = start + run;
    while j < bytes.len() {
        if bytes[j] == b'`' {
            let close_run = count_same_byte(bytes, j, b'`');
            if close_run == run {
                return j + close_run;
            }
            j += close_run;
        } else {
            j += 1;
        }
    }
    start + run
}

fn find_closing_double_dollar(
    bytes: &[u8],
    backticks: &BacktickIndex,
    start: usize,
) -> Option<usize> {
    let mut i = start;
    while i + 1 < bytes.len() {
        match bytes[i] {
            b'\\' => i += 2,
            b'`' => {
                let run = count_same_byte(bytes, i, b'`');
                if backticks.has_later(run, i) {
                    i = skip_matching_backtick_run(bytes, i, run);
                } else {
                    i += run;
                }
            }
            b'$' if bytes[i + 1] == b'$' => return Some(i),
            _ => i += 1,
        }
    }
    None
}

fn find_closing_backslash_delim(
    bytes: &[u8],
    backticks: &BacktickIndex,
    start: usize,
    close_byte: u8,
) -> Option<usize> {
    let mut i = start;
    while i + 1 < bytes.len() {
        match bytes[i] {
            b'\\' => {
                if bytes[i + 1] == close_byte {
                    return Some(i);
                }
                i += 2;
            }
            b'`' => {
                let run = count_same_byte(bytes, i, b'`');
                if backticks.has_later(run, i) {
                    i = skip_matching_backtick_run(bytes, i, run);
                } else {
                    i += run;
                }
            }
            _ => i += 1,
        }
    }
    None
}

fn find_closing_single_dollar(
    slice: &str,
    backticks: &BacktickIndex,
    start: usize,
) -> Option<usize> {
    let bytes = slice.as_bytes();
    let mut i = start;
    while i < bytes.len() {
        match bytes[i] {
            b'\\' => i += 2,
            b'`' => {
                let run = count_same_byte(bytes, i, b'`');
                if backticks.has_later(run, i) {
                    i = skip_matching_backtick_run(bytes, i, run);
                } else {
                    i += run;
                }
            }
            b'$' => {
                let run = count_same_byte(bytes, i, b'$');
                if run == 1 {
                    let prev_ok = slice[..i]
                        .chars()
                        .next_back()
                        .is_some_and(|ch| !ch.is_whitespace());
                    let next_ok = !bytes.get(i + 1).is_some_and(u8::is_ascii_digit);
                    if prev_ok && next_ok {
                        return Some(i);
                    }
                }
                i += run;
            }
            _ => i += 1,
        }
    }
    None
}

fn find_simple_closing_bracket(bytes: &[u8], start: usize) -> Option<usize> {
    let mut i = start;
    while i < bytes.len() {
        match bytes[i] {
            b'\\' => i += 2,
            b'[' => return None,
            b']' => return Some(i),
            _ => i += 1,
        }
    }
    None
}

fn match_autolink(rest: &str) -> Option<usize> {
    let bytes = rest.as_bytes();
    let search_end = bytes.len().min(MAX_INLINE_HTML_TAG_BYTES + 1);
    let close = bytes[..search_end].iter().position(|&b| b == b'>')?;
    if close <= 3 {
        return None;
    }
    let inner_bytes = &bytes[1..close];
    if inner_bytes
        .iter()
        .any(|&b| b.is_ascii_whitespace() || b == b'<' || b == b'>')
    {
        return None;
    }
    let is_uri = starts_with_ignore_ascii_case(inner_bytes, b"https://")
        || starts_with_ignore_ascii_case(inner_bytes, b"http://")
        || starts_with_ignore_ascii_case(inner_bytes, b"mailto:");
    let is_email = !is_uri && is_email_autolink(inner_bytes);
    if is_uri || is_email {
        Some(inner_bytes.len())
    } else {
        None
    }
}

fn starts_with_ignore_ascii_case(bytes: &[u8], prefix: &[u8]) -> bool {
    bytes.len() >= prefix.len() && bytes[..prefix.len()].eq_ignore_ascii_case(prefix)
}

fn is_email_autolink(inner: &[u8]) -> bool {
    let Some(at) = inner.iter().position(|&b| b == b'@') else {
        return false;
    };
    let local = &inner[..at];
    let domain = &inner[at + 1..];
    !local.is_empty() && !domain.is_empty() && !domain.contains(&b'@') && domain.contains(&b'.')
}

fn match_inline_html_tag(rest: &str) -> Option<usize> {
    let bytes = rest.as_bytes();
    if bytes.len() < 3 {
        return None;
    }
    let name_start = if bytes[1] == b'/' { 2 } else { 1 };
    if !bytes.get(name_start).is_some_and(u8::is_ascii_alphabetic) {
        return None;
    }
    let search_end = bytes.len().min(MAX_INLINE_HTML_TAG_BYTES);
    let close = bytes[..search_end].iter().position(|&b| b == b'>')?;
    if bytes[1..close].contains(&b'<') {
        return None;
    }
    Some(close + 1)
}

fn truncate_to_char_boundary(s: &str, max_bytes: usize) -> usize {
    if s.len() <= max_bytes {
        return s.len();
    }
    let mut end = max_bytes;
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    end
}
