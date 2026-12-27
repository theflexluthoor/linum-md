//! Strictly linear-time, fence/code/comment-aware pre-pass translating LaTeX `\( ... \)` and
//! `\[ ... \]` math delimiters into `$ ... $` and `$$ ... $$` for `pulldown-cmark`.
//!
//! Guarantees:
//! - Zero-allocation fast path when neither `\(` nor `\[` occurs in `source`.
//! - Exact line-count preservation (zero `\n` characters inserted or removed) so all block
//!   `start_line` / `end_line` anchors, TOC jumps, and checkbox toggles remain exact.
//! - Leaves fenced code blocks (including inside blockquotes and lists), true indented code
//!   blocks, inline code spans, HTML comments, escaped `\\(` / `\\[`, and unmatched delimiters
//!   (such as escaped Markdown links `\[label](url)`) completely untouched.

use std::borrow::Cow;

/// Translates valid `\(...\)` and `\[...\]` LaTeX math spans in `source` into `$...$` and
/// `$$...$$` while preserving exact zero-based line numbers.
pub(crate) fn normalize_latex_delimiters(source: &str) -> Cow<'_, str> {
    if !source.contains("\\(") && !source.contains("\\[") {
        return Cow::Borrowed(source);
    }

    let mut norm = Normalizer::new(source);
    norm.run();
    if norm.changed {
        Cow::Owned(norm.out)
    } else {
        Cow::Borrowed(source)
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ScanMode {
    Normal,
    Fence { marker: u8, min_len: usize },
    HtmlComment,
    DollarDisplay,
}

struct Normalizer<'a> {
    source: &'a str,
    bytes: &'a [u8],
    out: String,
    pos: usize,
    at_line_start: bool,
    mode: ScanMode,
    /// `true` after start-of-document, a blank line, or a preceding indented code line.
    allow_indented_code: bool,
    /// Active list-item content column (`None` outside list items); indented lines below this
    /// threshold inside a list continuation are normal content, not indented code blocks.
    active_list_indent: Option<usize>,
    /// Running count of consecutive `\` bytes immediately preceding `self.pos` (`O(1)`).
    preceding_backslashes: usize,
    no_close_paren_until: usize,
    no_close_bracket_until: usize,
    failed_backticks: [bool; 16],
    changed: bool,
}

impl<'a> Normalizer<'a> {
    fn new(source: &'a str) -> Self {
        Self {
            source,
            bytes: source.as_bytes(),
            out: String::with_capacity(source.len()),
            pos: 0,
            at_line_start: true,
            mode: ScanMode::Normal,
            allow_indented_code: true,
            active_list_indent: None,
            preceding_backslashes: 0,
            no_close_paren_until: 0,
            no_close_bracket_until: 0,
            failed_backticks: [false; 16],
            changed: false,
        }
    }

    fn run(&mut self) {
        while self.pos < self.bytes.len() {
            if self.at_line_start && self.consume_line_start_block() {
                continue;
            }
            if self.mode == ScanMode::HtmlComment {
                self.consume_html_comment();
                continue;
            }
            if self.try_consume_non_math_construct() || self.try_rewrite_math_delim() {
                continue;
            }
            let Some(ch) = self.source[self.pos..].chars().next() else {
                break;
            };
            self.out.push(ch);
            self.pos += ch.len_utf8();
            if ch == '\\' {
                self.preceding_backslashes = self.preceding_backslashes.saturating_add(1);
            } else {
                self.preceding_backslashes = 0;
            }
            if ch == '\n' {
                self.at_line_start = true;
                self.allow_indented_code = false;
            }
        }
    }

    fn consume_line_start_block(&mut self) -> bool {
        let line_end = find_line_end(self.bytes, self.pos);
        let line = &self.source[self.pos..line_end];
        let content_no_nl = line.trim_end_matches(['\r', '\n']);

        if content_no_nl.bytes().all(|b| b == b' ' || b == b'\t') {
            if self.mode == ScanMode::DollarDisplay {
                self.mode = ScanMode::Normal;
            }
            self.out.push_str(line);
            self.pos = line_end;
            self.at_line_start = true;
            self.preceding_backslashes = 0;
            self.allow_indented_code = true;
            return true;
        }

        let stripped = strip_container_prefixes(content_no_nl);
        if let ScanMode::Fence { marker, min_len } = self.mode {
            self.out.push_str(line);
            if is_closing_fence(stripped, marker, min_len) {
                self.mode = ScanMode::Normal;
            }
            self.pos = line_end;
            self.at_line_start = true;
            self.preceding_backslashes = 0;
            self.allow_indented_code = false;
            return true;
        }

        if self.mode == ScanMode::Normal {
            if let Some((marker, min_len)) = parse_opening_fence(stripped) {
                self.out.push_str(line);
                self.mode = ScanMode::Fence { marker, min_len };
                self.pos = line_end;
                self.at_line_start = true;
                self.preceding_backslashes = 0;
                self.allow_indented_code = false;
                return true;
            }

            let leading_cols = count_leading_columns(content_no_nl);
            if let Some(list_content_col) = detect_list_marker_content_col(stripped) {
                let quote_cols = count_leading_columns(content_no_nl)
                    .saturating_sub(count_leading_columns(stripped));
                self.active_list_indent = Some(quote_cols + list_content_col);
                self.allow_indented_code = false;
            } else if self.allow_indented_code {
                let inside_list_content = self
                    .active_list_indent
                    .is_some_and(|col| leading_cols >= col && leading_cols < col + 4);
                let is_true_indented_code = if let Some(col) = self.active_list_indent {
                    leading_cols >= col + 4
                } else {
                    leading_cols >= 4
                };
                if is_true_indented_code && !inside_list_content {
                    self.out.push_str(line);
                    self.pos = line_end;
                    self.at_line_start = true;
                    self.preceding_backslashes = 0;
                    self.allow_indented_code = true;
                    return true;
                }
                if !inside_list_content && leading_cols == 0 {
                    self.active_list_indent = None;
                }
                self.allow_indented_code = false;
            } else if leading_cols == 0 && !is_blockquote_line(content_no_nl) {
                self.active_list_indent = None;
            }
        }

        self.at_line_start = false;
        self.preceding_backslashes = 0;
        false
    }

    fn consume_html_comment(&mut self) {
        if let Some(rel) = self.source[self.pos..].find("-->") {
            let end = self.pos + rel + 3;
            let chunk = &self.source[self.pos..end];
            self.out.push_str(chunk);
            self.at_line_start = chunk.ends_with('\n');
            self.pos = end;
            self.preceding_backslashes = 0;
            self.mode = ScanMode::Normal;
        } else {
            self.out.push_str(&self.source[self.pos..]);
            self.pos = self.bytes.len();
            self.preceding_backslashes = 0;
        }
    }

    fn try_consume_non_math_construct(&mut self) -> bool {
        let b = self.bytes[self.pos];
        if self.mode == ScanMode::Normal && b == b'<' && self.source[self.pos..].starts_with("<!--")
        {
            self.out.push_str("<!--");
            self.pos += 4;
            self.preceding_backslashes = 0;
            self.mode = ScanMode::HtmlComment;
            return true;
        }
        if b == b'`'
            && self.mode == ScanMode::Normal
            && self.preceding_backslashes.is_multiple_of(2)
        {
            let run = count_same_byte(self.bytes, self.pos, b'`');
            let close_end = if run <= 16 && !self.failed_backticks[run - 1] {
                if let Some(end) = find_matching_backtick_end(self.bytes, self.pos, run) {
                    Some(end)
                } else {
                    self.failed_backticks[run - 1] = true;
                    None
                }
            } else {
                None
            };
            if let Some(end) = close_end {
                let span = &self.source[self.pos..end];
                self.out.push_str(span);
                self.at_line_start = span.ends_with('\n');
                self.pos = end;
            } else {
                self.out.push_str(&self.source[self.pos..self.pos + run]);
                self.pos += run;
            }
            self.preceding_backslashes = 0;
            return true;
        }
        if b == b'$' {
            let run = count_same_byte(self.bytes, self.pos, b'$');
            if run == 2 && self.preceding_backslashes.is_multiple_of(2) {
                if self.mode == ScanMode::DollarDisplay {
                    self.mode = ScanMode::Normal;
                } else if has_closing_double_dollar_in_block(self.bytes, self.pos + 2) {
                    self.mode = ScanMode::DollarDisplay;
                }
            }
            self.out.push_str(&self.source[self.pos..self.pos + run]);
            self.pos += run;
            self.preceding_backslashes = 0;
            return true;
        }
        false
    }

    fn try_rewrite_math_delim(&mut self) -> bool {
        if self.mode != ScanMode::Normal || self.bytes[self.pos] != b'\\' {
            return false;
        }
        let next = self.bytes.get(self.pos + 1);
        if !matches!(next, Some(b'(' | b'[')) || !self.preceding_backslashes.is_multiple_of(2) {
            return false;
        }
        match next {
            Some(&b'(') if self.pos >= self.no_close_paren_until => self.try_rewrite_inline(),
            Some(&b'[') if self.pos >= self.no_close_bracket_until => self.try_rewrite_display(),
            _ => false,
        }
    }

    fn try_rewrite_inline(&mut self) -> bool {
        match find_inline_paren_close(self.bytes, self.pos + 2) {
            Ok(close_pos) => {
                let inner = &self.source[self.pos + 2..close_pos];
                let trimmed = inner.trim_matches([' ', '\t']);
                // `pulldown-cmark` rejects leading/trailing newlines inside single-`$` inline math.
                if trimmed.is_empty()
                    || trimmed.starts_with(['\n', '\r'])
                    || trimmed.ends_with(['\n', '\r'])
                {
                    return false;
                }
                self.out.push('$');
                push_escaping_bare_dollars(&mut self.out, trimmed);
                self.out.push('$');
                self.at_line_start = false;
                self.preceding_backslashes = 0;
                self.pos = close_pos + 2;
                self.changed = true;
                true
            }
            Err(fail_end) => {
                self.no_close_paren_until = fail_end;
                false
            }
        }
    }

    fn try_rewrite_display(&mut self) -> bool {
        match find_display_bracket_close(self.bytes, self.pos + 2) {
            Ok(close_pos) => {
                let inner = &self.source[self.pos + 2..close_pos];
                if inner.trim().is_empty() {
                    return false;
                }
                self.out.push_str("$$");
                push_escaping_bare_dollars(&mut self.out, inner);
                self.out.push_str("$$");
                self.at_line_start = false;
                self.preceding_backslashes = 0;
                self.pos = close_pos + 2;
                self.changed = true;
                true
            }
            Err(fail_end) => {
                self.no_close_bracket_until = fail_end;
                false
            }
        }
    }
}

fn push_escaping_bare_dollars(out: &mut String, text: &str) {
    let bytes = text.as_bytes();
    let mut i = 0usize;
    let mut bs_run = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'$' && bs_run.is_multiple_of(2) {
            out.push_str("\\$");
            bs_run = 0;
            i += 1;
        } else {
            let Some(ch) = text[i..].chars().next() else {
                break;
            };
            out.push(ch);
            bs_run = if ch == '\\' {
                bs_run.saturating_add(1)
            } else {
                0
            };
            i += ch.len_utf8();
        }
    }
}

fn skip_code_or_comment_in_search(bytes: &[u8], i: usize, bs_run: usize) -> Option<usize> {
    if bytes[i] == b'<' && bytes[i..].starts_with(b"<!--") {
        let rel = bytes[i + 4..].windows(3).position(|w| w == b"-->")?;
        return Some(i + 4 + rel + 3);
    }
    if bytes[i] == b'`' && bs_run.is_multiple_of(2) {
        let run = count_same_byte(bytes, i, b'`');
        if run <= 16 {
            return find_matching_backtick_end(bytes, i, run);
        }
    }
    None
}

fn find_inline_paren_close(bytes: &[u8], start: usize) -> Result<usize, usize> {
    let mut i = start;
    let mut bs_run = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'\n' && is_blank_line_ahead(bytes, i + 1) {
            return Err(i + 1);
        }
        if let Some(next_i) = skip_code_or_comment_in_search(bytes, i, bs_run) {
            bs_run = 0;
            i = next_i;
            continue;
        }
        if bytes[i] == b'\\' && bs_run.is_multiple_of(2) {
            if bytes.get(i + 1) == Some(&b')') {
                return Ok(i);
            }
            if bytes.get(i + 1) == Some(&b'(') {
                return Err(i);
            }
        }
        bs_run = if bytes[i] == b'\\' {
            bs_run.saturating_add(1)
        } else {
            0
        };
        i += 1;
    }
    Err(bytes.len())
}

fn find_display_bracket_close(bytes: &[u8], start: usize) -> Result<usize, usize> {
    let mut i = start;
    let mut bs_run = 0usize;
    let mut saw_newline = false;
    while i < bytes.len() {
        if bytes[i] == b'\n' {
            saw_newline = true;
            if is_blank_line_ahead(bytes, i + 1) {
                return Err(i + 1);
            }
        } else if saw_newline {
            let line_end = find_line_end(bytes, i);
            let line = std::str::from_utf8(&bytes[i..line_end]).unwrap_or("");
            if parse_opening_fence(strip_container_prefixes(
                line.trim_end_matches(['\r', '\n']),
            ))
            .is_some()
            {
                return Err(i);
            }
            saw_newline = false;
        }
        if let Some(next_i) = skip_code_or_comment_in_search(bytes, i, bs_run) {
            bs_run = 0;
            i = next_i;
            continue;
        }
        // Bail out on link syntax `](`, nested `\[`, or `$$` so escaped links are never corrupted.
        if bytes[i] == b']' && bytes.get(i + 1) == Some(&b'(') && bs_run.is_multiple_of(2) {
            return Err(i + 2);
        }
        if bytes[i] == b'$' && bytes.get(i + 1) == Some(&b'$') && bs_run.is_multiple_of(2) {
            return Err(i + 2);
        }
        if bytes[i] == b'\\' && bs_run.is_multiple_of(2) {
            if bytes.get(i + 1) == Some(&b']') {
                return Ok(i);
            }
            if bytes.get(i + 1) == Some(&b'[') {
                return Err(i);
            }
        }
        bs_run = if bytes[i] == b'\\' {
            bs_run.saturating_add(1)
        } else {
            0
        };
        i += 1;
    }
    Err(bytes.len())
}

fn has_closing_double_dollar_in_block(bytes: &[u8], start: usize) -> bool {
    let mut i = start;
    let mut bs_run = 0usize;
    while i + 1 < bytes.len() {
        if bytes[i] == b'\n' && is_blank_line_ahead(bytes, i + 1) {
            return false;
        }
        if bytes[i] == b'$' && bytes[i + 1] == b'$' && bs_run.is_multiple_of(2) {
            return true;
        }
        bs_run = if bytes[i] == b'\\' {
            bs_run.saturating_add(1)
        } else {
            0
        };
        i += 1;
    }
    false
}

fn is_blank_line_ahead(bytes: &[u8], mut i: usize) -> bool {
    while i < bytes.len() {
        match bytes[i] {
            b' ' | b'\t' | b'\r' => i += 1,
            b'\n' => return true,
            _ => return false,
        }
    }
    false
}

fn find_line_end(bytes: &[u8], start: usize) -> usize {
    let mut i = start;
    while i < bytes.len() {
        if bytes[i] == b'\n' {
            return i + 1;
        }
        i += 1;
    }
    bytes.len()
}

fn count_leading_columns(line: &str) -> usize {
    let mut cols = 0usize;
    for b in line.bytes() {
        match b {
            b' ' => cols += 1,
            b'\t' => cols += 4 - (cols % 4),
            _ => break,
        }
    }
    cols
}

fn is_blockquote_line(line: &str) -> bool {
    let spaces = line.bytes().take_while(|&b| b == b' ').count();
    spaces <= 3 && line.as_bytes().get(spaces) == Some(&b'>')
}

/// Strips leading blockquote (`> `) and list marker prefixes (`- `, `1. `) so fenced code blocks
/// nested inside quotes or lists are recognized faithfully without mutating code contents.
fn strip_container_prefixes(mut s: &str) -> &str {
    loop {
        let bytes = s.as_bytes();
        let spaces = bytes.iter().take_while(|&&b| b == b' ').count();
        if spaces <= 3 && bytes.get(spaces) == Some(&b'>') {
            let mut next = spaces + 1;
            if matches!(bytes.get(next), Some(b' ' | b'\t')) {
                next += 1;
            }
            s = &s[next..];
            continue;
        }
        if let Some(content_offset) = detect_list_marker_byte_offset(s) {
            s = &s[content_offset..];
            continue;
        }
        break;
    }
    s
}

fn detect_list_marker_byte_offset(s: &str) -> Option<usize> {
    let bytes = s.as_bytes();
    let spaces = bytes.iter().take_while(|&&b| b == b' ').count();
    if spaces > 3 {
        return None;
    }
    let after_spaces = &bytes[spaces..];
    if after_spaces.len() >= 2
        && matches!(after_spaces[0], b'-' | b'*' | b'+')
        && matches!(after_spaces[1], b' ' | b'\t')
    {
        return Some(spaces + 2);
    }
    let digits = after_spaces
        .iter()
        .take_while(|b| b.is_ascii_digit())
        .count();
    if (1..=9).contains(&digits)
        && matches!(after_spaces.get(digits), Some(b'.' | b')'))
        && matches!(after_spaces.get(digits + 1), Some(b' ' | b'\t'))
    {
        return Some(spaces + digits + 2);
    }
    None
}

fn detect_list_marker_content_col(s: &str) -> Option<usize> {
    let offset = detect_list_marker_byte_offset(s)?;
    Some(count_leading_columns(&s[..offset]) + s[..offset].trim_start_matches(' ').len())
}

fn parse_opening_fence(line: &str) -> Option<(u8, usize)> {
    let trimmed = line.trim_end_matches(['\r', '\n']);
    let spaces = trimmed.bytes().take_while(|&b| b == b' ').count();
    if spaces > 3 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    let marker = *bytes.get(spaces)?;
    if marker != b'`' && marker != b'~' {
        return None;
    }
    let count = count_same_byte(bytes, spaces, marker);
    if count < 3 {
        return None;
    }
    if marker == b'`' && trimmed[spaces + count..].contains('`') {
        return None;
    }
    Some((marker, count))
}

fn is_closing_fence(line: &str, marker: u8, min_len: usize) -> bool {
    let trimmed = line.trim_end_matches(['\r', '\n']);
    let spaces = trimmed.bytes().take_while(|&b| b == b' ').count();
    if spaces > 3 {
        return false;
    }
    let bytes = trimmed.as_bytes();
    let count = count_same_byte(bytes, spaces, marker);
    count >= min_len
        && trimmed[spaces + count..]
            .bytes()
            .all(|b| b == b' ' || b == b'\t')
}

fn find_matching_backtick_end(bytes: &[u8], start: usize, run: usize) -> Option<usize> {
    let mut i = start + run;
    while i < bytes.len() {
        if bytes[i] == b'`' {
            let close_run = count_same_byte(bytes, i, b'`');
            if close_run == run {
                return Some(i + close_run);
            }
            i += close_run;
        } else {
            i += 1;
        }
    }
    None
}

fn count_same_byte(bytes: &[u8], start: usize, target: u8) -> usize {
    bytes[start..].iter().take_while(|&&b| b == target).count()
}
