//! Line-level Markdown + GFM syntax lexer with `CommonMark`-compliant fenced code block
//! and multi-line HTML comment state transitions.

use crate::inline::{NoopSink, SpanSink, VecSink, scan_inline_spans};
use crate::model::{FenceMarker, HighlightSpan, LineState, TokenKind};

/// Computes only the exit [`LineState`] of `line` given `entry_state`, without allocating
/// any [`HighlightSpan`] buffer.
///
/// Guaranteed to produce the exact same exit [`LineState`] as
/// [`highlight_line_with_state`] on every input.
pub fn scan_line_state(line: &str, entry_state: LineState) -> LineState {
    let trimmed = line.trim_end_matches(['\r', '\n']);
    if trimmed.is_empty() {
        return if entry_state == LineState::InBracketMathBlock {
            LineState::Normal
        } else {
            entry_state
        };
    }
    match entry_state {
        LineState::InCodeFence { marker, len } => {
            if is_closing_fence(trimmed, marker, len) {
                LineState::Normal
            } else {
                entry_state
            }
        }
        LineState::InHtmlComment => {
            if !trimmed.contains("-->") {
                return LineState::InHtmlComment;
            }
            highlight_inside_html_comment_into(trimmed, &mut NoopSink)
        }
        LineState::InMathBlock => {
            if !trimmed.contains("$$") {
                return LineState::InMathBlock;
            }
            highlight_inside_math_block_into(trimmed, &mut NoopSink)
        }
        LineState::InBracketMathBlock => {
            if !trimmed.contains("\\]") {
                return LineState::InBracketMathBlock;
            }
            highlight_inside_bracket_math_block_into(trimmed, &mut NoopSink)
        }
        LineState::Normal => {
            if let Some((marker, len, _)) = parse_opening_fence(trimmed) {
                return LineState::InCodeFence { marker, len };
            }
            if parse_opening_math_block(trimmed).is_some()
                || parse_opening_bracket_math_block(trimmed).is_some()
            {
                return highlight_normal_line_into(trimmed, &mut NoopSink);
            }
            // Fast path: `InHtmlComment` can only be entered if `"<!--"` occurs on this line.
            if !trimmed.contains("<!--") {
                return LineState::Normal;
            }
            highlight_normal_line_into(trimmed, &mut NoopSink)
        }
    }
}

/// Tokenizes a single Markdown line starting in [`LineState::Normal`] in linear `O(n)` time.
pub fn highlight_line(line: &str) -> Vec<HighlightSpan> {
    highlight_line_with_state(line, LineState::Normal).0
}

/// Tokenizes a single Markdown line given its multi-line `entry_state`, returning both the
/// sorted, non-overlapping UTF-16 spans and the resulting exit [`LineState`].
pub fn highlight_line_with_state(
    line: &str,
    entry_state: LineState,
) -> (Vec<HighlightSpan>, LineState) {
    let mut spans = Vec::new();
    let exit = highlight_line_into(line, entry_state, &mut spans);
    (spans, exit)
}

/// Appends highlighted spans for `line` directly into an existing `spans` buffer and returns
/// the resulting exit [`LineState`].
pub(crate) fn highlight_line_into(
    line: &str,
    entry_state: LineState,
    spans: &mut Vec<HighlightSpan>,
) -> LineState {
    let trimmed = line.trim_end_matches(['\r', '\n']);
    if trimmed.is_empty() {
        return if entry_state == LineState::InBracketMathBlock {
            LineState::Normal
        } else {
            entry_state
        };
    }

    let mut sink = VecSink(spans);
    match entry_state {
        LineState::InCodeFence { marker, len } => {
            highlight_inside_code_fence_into(trimmed, marker, len, &mut sink)
        }
        LineState::InHtmlComment => highlight_inside_html_comment_into(trimmed, &mut sink),
        LineState::InMathBlock => highlight_inside_math_block_into(trimmed, &mut sink),
        LineState::InBracketMathBlock => {
            highlight_inside_bracket_math_block_into(trimmed, &mut sink)
        }
        LineState::Normal => highlight_normal_line_into(trimmed, &mut sink),
    }
}

fn highlight_inside_code_fence_into<S: SpanSink>(
    trimmed: &str,
    marker: FenceMarker,
    len: u16,
    sink: &mut S,
) -> LineState {
    if is_closing_fence(trimmed, marker, len) {
        if sink.is_collecting() {
            let leading = count_leading_spaces(trimmed);
            let fence_end =
                leading + count_same_byte(trimmed.as_bytes(), leading, marker.as_byte());
            sink.push(leading, fence_end, TokenKind::CodeFence);
        }
        return LineState::Normal;
    }
    if sink.is_collecting() {
        let total_utf16 = trimmed.encode_utf16().count();
        sink.push(0, total_utf16, TokenKind::CodeBlockContent);
    }
    LineState::InCodeFence { marker, len }
}

fn highlight_inside_html_comment_into<S: SpanSink>(trimmed: &str, sink: &mut S) -> LineState {
    if let Some(after_close) = find_html_comment_close(trimmed) {
        let close_utf16 = if sink.is_collecting() {
            let utf16 = trimmed[..after_close].encode_utf16().count();
            sink.push(0, utf16, TokenKind::HtmlTag);
            utf16
        } else {
            0
        };
        return scan_inline_spans(&trimmed[after_close..], close_utf16, false, None, sink);
    }
    if sink.is_collecting() {
        let total_utf16 = trimmed.encode_utf16().count();
        sink.push(0, total_utf16, TokenKind::HtmlTag);
    }
    LineState::InHtmlComment
}

fn highlight_inside_math_block_into<S: SpanSink>(trimmed: &str, sink: &mut S) -> LineState {
    if let Some(close_byte) = find_unescaped_double_dollar(trimmed) {
        let after_delim_utf16 = if sink.is_collecting() {
            let content_utf16 = trimmed[..close_byte].encode_utf16().count();
            if content_utf16 > 0 {
                sink.push(0, content_utf16, TokenKind::MathContent);
            }
            sink.push(content_utf16, content_utf16 + 2, TokenKind::MathDelimiter);
            content_utf16 + 2
        } else {
            0
        };
        return scan_inline_spans(
            &trimmed[close_byte + 2..],
            after_delim_utf16,
            false,
            None,
            sink,
        );
    }
    if sink.is_collecting() {
        let total_utf16 = trimmed.encode_utf16().count();
        sink.push(0, total_utf16, TokenKind::MathContent);
    }
    LineState::InMathBlock
}

fn highlight_inside_bracket_math_block_into<S: SpanSink>(trimmed: &str, sink: &mut S) -> LineState {
    if let Some(close_byte) = find_unescaped_close_bracket_math(trimmed) {
        let after_delim_utf16 = if sink.is_collecting() {
            let content_utf16 = trimmed[..close_byte].encode_utf16().count();
            if content_utf16 > 0 {
                sink.push(0, content_utf16, TokenKind::MathContent);
            }
            sink.push(content_utf16, content_utf16 + 2, TokenKind::MathDelimiter);
            content_utf16 + 2
        } else {
            0
        };
        return scan_inline_spans(
            &trimmed[close_byte + 2..],
            after_delim_utf16,
            false,
            None,
            sink,
        );
    }
    if sink.is_collecting() {
        let total_utf16 = trimmed.encode_utf16().count();
        sink.push(0, total_utf16, TokenKind::MathContent);
    }
    LineState::InBracketMathBlock
}

fn highlight_opening_math_line_into<S: SpanSink>(
    trimmed: &str,
    leading: usize,
    find_close: fn(&str) -> Option<usize>,
    block_state: LineState,
    sink: &mut S,
) -> LineState {
    let open_end = leading + 2;
    if sink.is_collecting() {
        sink.push(leading, open_end, TokenKind::MathDelimiter);
    }
    let rest = &trimmed[open_end..];
    if let Some(rel_close) = find_close(rest) {
        let after_close_utf16 = if sink.is_collecting() {
            let inner_utf16 = rest[..rel_close].encode_utf16().count();
            if inner_utf16 > 0 {
                sink.push(open_end, open_end + inner_utf16, TokenKind::MathContent);
            }
            let close_utf16 = open_end + inner_utf16;
            sink.push(close_utf16, close_utf16 + 2, TokenKind::MathDelimiter);
            close_utf16 + 2
        } else {
            0
        };
        return scan_inline_spans(&rest[rel_close + 2..], after_close_utf16, false, None, sink);
    }
    if sink.is_collecting() && !rest.is_empty() {
        let rest_utf16 = rest.encode_utf16().count();
        sink.push(open_end, open_end + rest_utf16, TokenKind::MathContent);
    }
    block_state
}

fn highlight_normal_line_into<S: SpanSink>(trimmed: &str, sink: &mut S) -> LineState {
    if let Some((marker, len, fence_end)) = parse_opening_fence(trimmed) {
        if sink.is_collecting() {
            let leading = count_leading_spaces(trimmed);
            sink.push(leading, fence_end, TokenKind::CodeFence);
            emit_fence_language(trimmed, fence_end, sink);
        }
        return LineState::InCodeFence { marker, len };
    }

    if let Some(leading) = parse_opening_math_block(trimmed) {
        return highlight_opening_math_line_into(
            trimmed,
            leading,
            find_unescaped_double_dollar,
            LineState::InMathBlock,
            sink,
        );
    }

    if let Some(leading) = parse_opening_bracket_math_block(trimmed) {
        return highlight_opening_math_line_into(
            trimmed,
            leading,
            find_unescaped_close_bracket_math,
            LineState::InBracketMathBlock,
            sink,
        );
    }

    let mut byte_pos = 0usize;
    let mut utf16_pos = 0usize;

    // 1. Consume nested blockquote prefixes (`> `, `> > `).
    consume_blockquote_prefixes(trimmed, &mut byte_pos, &mut utf16_pos, sink);

    let indent = count_leading_spaces(&trimmed[byte_pos..]);
    let rest_start = byte_pos + indent;
    let rest_utf16 = utf16_pos + indent;
    let rest = &trimmed[rest_start..];

    if rest.is_empty() {
        return LineState::Normal;
    }

    // 2. Thematic break (`---`, `***`, `___`) – checked before list markers so `- - -` wins.
    if indent <= 3 && is_thematic_break(rest) {
        if sink.is_collecting() {
            let end_utf16 = rest_utf16.saturating_add(rest.encode_utf16().count());
            sink.push(rest_utf16, end_utf16, TokenKind::ThematicBreak);
        }
        return LineState::Normal;
    }

    // 3. GFM table alignment separator row (`| :--- | :---: | ---: |`).
    if is_table_separator_row(rest) {
        if sink.is_collecting() {
            let end_utf16 = rest_utf16.saturating_add(rest.encode_utf16().count());
            sink.push(rest_utf16, end_utf16, TokenKind::TableDelimiter);
        }
        return LineState::Normal;
    }

    // 4. ATX heading (`#`..`######`).
    if indent <= 3
        && let Some(hashes) = count_atx_heading_hashes(rest)
    {
        return highlight_atx_heading_into(rest, rest_utf16, hashes, sink);
    }

    // 5. Unordered or ordered list marker + optional GFM tasklist checkbox.
    byte_pos = rest_start;
    utf16_pos = rest_utf16;
    if let Some(marker_len) = match_list_marker(rest) {
        sink.push(utf16_pos, utf16_pos + marker_len, TokenKind::ListMarker);
        byte_pos += marker_len;
        utf16_pos += marker_len;
        consume_optional_task_marker(trimmed, &mut byte_pos, &mut utf16_pos, sink);
    }

    let remaining = &trimmed[byte_pos..];
    let is_table_row = remaining.starts_with('|');
    scan_inline_spans(remaining, utf16_pos, is_table_row, None, sink)
}

fn highlight_atx_heading_into<S: SpanSink>(
    rest: &str,
    rest_utf16: usize,
    hashes: usize,
    sink: &mut S,
) -> LineState {
    sink.push(rest_utf16, rest_utf16 + hashes, TokenKind::HeadingMarker);

    let after_hashes = &rest[hashes..];
    if after_hashes.is_empty() {
        return LineState::Normal;
    }

    let sep_len = usize::from(matches!(
        after_hashes.as_bytes().first(),
        Some(b' ' | b'\t')
    ));
    let content_start = hashes + sep_len;
    let content_utf16 = rest_utf16 + content_start;
    let content_slice = &rest[content_start..];
    if content_slice.is_empty() {
        return LineState::Normal;
    }

    if let Some((text_end, close_start, close_end)) = find_closing_atx_hashes(content_slice) {
        let title_slice = &content_slice[..text_end];
        let exit = scan_inline_spans(
            title_slice,
            content_utf16,
            false,
            Some(TokenKind::HeadingText),
            sink,
        );
        if exit == LineState::InHtmlComment {
            if sink.is_collecting() {
                let title_end_utf16 =
                    content_utf16.saturating_add(title_slice.encode_utf16().count());
                let full_end_utf16 =
                    content_utf16.saturating_add(content_slice.encode_utf16().count());
                sink.extend_or_push_html_tag(title_end_utf16, full_end_utf16);
            }
            return LineState::InHtmlComment;
        }
        if sink.is_collecting() {
            let close_start_utf16 =
                content_utf16.saturating_add(content_slice[..close_start].encode_utf16().count());
            let close_end_utf16 = close_start_utf16.saturating_add(close_end - close_start);
            sink.push(close_start_utf16, close_end_utf16, TokenKind::HeadingMarker);
        }
        return exit;
    }

    scan_inline_spans(
        content_slice,
        content_utf16,
        false,
        Some(TokenKind::HeadingText),
        sink,
    )
}

fn emit_fence_language<S: SpanSink>(trimmed: &str, fence_end: usize, sink: &mut S) {
    let tail = &trimmed[fence_end..];
    let ws_before = tail.len() - tail.trim_start_matches([' ', '\t']).len();
    let after_ws = &tail[ws_before..];
    let trimmed_info = after_ws.trim_end_matches([' ', '\t']);
    if trimmed_info.is_empty() {
        return;
    }
    let lang_bytes = trimmed_info
        .find(|ch: char| ch.is_whitespace() || ch == ',')
        .unwrap_or(trimmed_info.len());
    if lang_bytes == 0 {
        return;
    }
    let start_utf16 = fence_end + ws_before;
    let end_utf16 = start_utf16.saturating_add(trimmed_info[..lang_bytes].encode_utf16().count());
    sink.push(start_utf16, end_utf16, TokenKind::CodeFenceLanguage);
}

fn consume_blockquote_prefixes<S: SpanSink>(
    trimmed: &str,
    byte_pos: &mut usize,
    utf16_pos: &mut usize,
    sink: &mut S,
) {
    let bytes = trimmed.as_bytes();
    loop {
        let spaces = count_leading_spaces(&trimmed[*byte_pos..]);
        if spaces > 3 {
            break;
        }
        let quote_idx = *byte_pos + spaces;
        if bytes.get(quote_idx) != Some(&b'>') {
            break;
        }
        let quote_utf16 = *utf16_pos + spaces;
        sink.push(quote_utf16, quote_utf16 + 1, TokenKind::BlockQuoteMarker);
        let mut next = quote_idx + 1;
        if matches!(bytes.get(next), Some(b' ' | b'\t')) {
            next += 1;
        }
        *utf16_pos += next - *byte_pos;
        *byte_pos = next;
    }
}

fn consume_optional_task_marker<S: SpanSink>(
    trimmed: &str,
    byte_pos: &mut usize,
    utf16_pos: &mut usize,
    sink: &mut S,
) {
    let rest = &trimmed[*byte_pos..];
    let ws = rest
        .bytes()
        .take_while(|&b| b == b' ' || b == b'\t')
        .count();
    let after_ws = &rest[ws..];
    let bytes = after_ws.as_bytes();
    if bytes.len() >= 3
        && bytes[0] == b'['
        && matches!(bytes[1], b' ' | b'x' | b'X')
        && bytes[2] == b']'
        && matches!(bytes.get(3), None | Some(b' ' | b'\t'))
    {
        let start = *utf16_pos + ws;
        sink.push(start, start + 3, TokenKind::TaskMarker);
        *byte_pos += ws + 3;
        *utf16_pos = start + 3;
    }
}

fn parse_opening_math_block(trimmed: &str) -> Option<usize> {
    let leading = count_leading_spaces(trimmed);
    if leading > 3 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    if bytes.get(leading) == Some(&b'$')
        && bytes.get(leading + 1) == Some(&b'$')
        && bytes.get(leading + 2) != Some(&b'$')
    {
        Some(leading)
    } else {
        None
    }
}

fn find_unescaped_double_dollar(text: &str) -> Option<usize> {
    let bytes = text.as_bytes();
    let mut i = 0usize;
    while i + 1 < bytes.len() {
        match bytes[i] {
            b'\\' => i += 2,
            b'$' if bytes[i + 1] == b'$' => return Some(i),
            _ => i += 1,
        }
    }
    None
}

fn parse_opening_bracket_math_block(trimmed: &str) -> Option<usize> {
    let leading = count_leading_spaces(trimmed);
    if leading > 3 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    if bytes.get(leading) != Some(&b'\\') || bytes.get(leading + 1) != Some(&b'[') {
        return None;
    }
    // Reject escaped Markdown links like `\[label](https://...)` from opening math blocks.
    let rest = &trimmed[leading + 2..];
    if rest.contains("](") && find_unescaped_close_bracket_math(rest).is_none() {
        return None;
    }
    Some(leading)
}

fn find_unescaped_close_bracket_math(text: &str) -> Option<usize> {
    let bytes = text.as_bytes();
    let mut i = 0usize;
    while i < bytes.len() {
        match bytes[i] {
            b'`' => {
                let run = count_same_byte(bytes, i, b'`');
                let mut j = i + run;
                let mut matched = false;
                while j < bytes.len() {
                    if bytes[j] == b'`' {
                        let close_run = count_same_byte(bytes, j, b'`');
                        if close_run == run {
                            i = j + close_run;
                            matched = true;
                            break;
                        }
                        j += close_run;
                    } else {
                        j += 1;
                    }
                }
                if !matched {
                    i += run;
                }
            }
            b'\\' => {
                if bytes.get(i + 1) == Some(&b']') {
                    return Some(i);
                }
                i += 2;
            }
            _ => i += 1,
        }
    }
    None
}

fn parse_opening_fence(trimmed: &str) -> Option<(FenceMarker, u16, usize)> {
    let leading = count_leading_spaces(trimmed);
    if leading > 3 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    let first = *bytes.get(leading)?;
    let marker = match first {
        b'`' => FenceMarker::Backtick,
        b'~' => FenceMarker::Tilde,
        _ => return None,
    };
    let count = count_same_byte(bytes, leading, first);
    if count < 3 {
        return None;
    }
    let fence_end = leading + count;
    // CommonMark §4.5: backtick code fence info strings cannot contain backticks.
    if marker == FenceMarker::Backtick && trimmed[fence_end..].contains('`') {
        return None;
    }
    let len = u16::try_from(count).unwrap_or(u16::MAX);
    Some((marker, len, fence_end))
}

fn is_closing_fence(trimmed: &str, marker: FenceMarker, min_len: u16) -> bool {
    let leading = count_leading_spaces(trimmed);
    if leading > 3 {
        return false;
    }
    let bytes = trimmed.as_bytes();
    let count = count_same_byte(bytes, leading, marker.as_byte());
    if count < usize::from(min_len) {
        return false;
    }
    trimmed[leading + count..]
        .bytes()
        .all(|b| b == b' ' || b == b'\t')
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

fn find_closing_atx_hashes(content: &str) -> Option<(usize, usize, usize)> {
    let trimmed_right = content.trim_end_matches([' ', '\t']);
    let close_end = trimmed_right.len();
    let hash_count = trimmed_right
        .bytes()
        .rev()
        .take_while(|&b| b == b'#')
        .count();
    if hash_count == 0 {
        return None;
    }
    let close_start = close_end - hash_count;
    if close_start == 0 {
        return Some((0, 0, close_end));
    }
    if matches!(trimmed_right.as_bytes()[close_start - 1], b' ' | b'\t') {
        let text_end = trimmed_right[..close_start]
            .trim_end_matches([' ', '\t'])
            .len();
        return Some((text_end, close_start, close_end));
    }
    None
}

fn match_list_marker(rest: &str) -> Option<usize> {
    let bytes = rest.as_bytes();
    if bytes.len() >= 2
        && matches!(bytes[0], b'-' | b'*' | b'+')
        && matches!(bytes[1], b' ' | b'\t')
    {
        return Some(1);
    }
    let digits = bytes.iter().take_while(|b| b.is_ascii_digit()).count();
    if (1..=9).contains(&digits)
        && matches!(bytes.get(digits), Some(b'.' | b')'))
        && matches!(bytes.get(digits + 1), Some(b' ' | b'\t'))
    {
        return Some(digits + 1);
    }
    None
}

fn is_thematic_break(rest: &str) -> bool {
    let mut marker: Option<u8> = None;
    let mut count = 0usize;
    for &b in rest.as_bytes() {
        match b {
            b' ' | b'\t' => {}
            b'-' | b'*' | b'_' => {
                if let Some(m) = marker {
                    if m != b {
                        return false;
                    }
                } else {
                    marker = Some(b);
                }
                count += 1;
            }
            _ => return false,
        }
    }
    count >= 3
}

/// Validates a GFM table alignment separator row (e.g. `| :--- | :---: | ---: |` or `--- | ---`)
/// without falsely capturing unordered list items like `"- |"`.
fn is_table_separator_row(rest: &str) -> bool {
    if !rest.contains('|') {
        return false;
    }
    let trimmed = rest.trim_matches([' ', '\t']);
    // Reject single-dash list markers with trailing pipe like `"- |"`.
    if !trimmed.starts_with('|') && match_list_marker(trimmed).is_some() {
        return false;
    }
    let inner = trimmed
        .strip_prefix('|')
        .unwrap_or(trimmed)
        .strip_suffix('|')
        .unwrap_or_else(|| trimmed.strip_prefix('|').unwrap_or(trimmed));
    if inner.is_empty() {
        return false;
    }
    let mut cell_count = 0usize;
    for cell in inner.split('|') {
        let c = cell.trim_matches([' ', '\t']);
        let core = c.strip_prefix(':').unwrap_or(c);
        let core = core.strip_suffix(':').unwrap_or(core);
        if core.is_empty() || !core.bytes().all(|b| b == b'-') {
            return false;
        }
        cell_count += 1;
    }
    cell_count > 0
}

fn find_html_comment_close(text: &str) -> Option<usize> {
    text.find("-->").map(|idx| idx + 3)
}

fn count_leading_spaces(s: &str) -> usize {
    s.bytes().take_while(|&b| b == b' ').count()
}

fn count_same_byte(bytes: &[u8], start: usize, target: u8) -> usize {
    bytes[start..].iter().take_while(|&&b| b == target).count()
}
