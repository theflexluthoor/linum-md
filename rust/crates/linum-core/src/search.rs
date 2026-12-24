//! Streaming `O(n + m)` time, `O(m)` memory KMP Unicode search over a `Document`
//! with exact original UTF-16 match coordinates (immune to `ReDoS`, OOM on huge lines,
//! and partial-character matches inside multi-char case-folding expansions).
//!
//! Case-insensitive mode uses Unicode `char::to_lowercase()` (matching Cyrillic, Latin,
//! and Turkish `İ`), and multiline queries match `\n` literally.

use std::collections::VecDeque;

use crate::Document;

/// Default maximum number of matches returned per search query.
pub const DEFAULT_MAX_SEARCH_MATCHES: usize = 5_000;

/// Configuration for in-document literal search.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SearchOptions {
    /// Whether character case must match exactly.
    pub case_sensitive: bool,
    /// Whether matches must start and end on Unicode word boundaries.
    pub whole_word: bool,
    /// Upper bound on returned matches to protect memory on repetitive documents.
    pub max_matches: usize,
}

impl Default for SearchOptions {
    fn default() -> Self {
        Self {
            case_sensitive: false,
            whole_word: false,
            max_matches: DEFAULT_MAX_SEARCH_MATCHES,
        }
    }
}

/// A single match located inside a document in Android UTF-16 coordinates.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SearchMatch {
    /// Zero-based logical line index containing the start of the match.
    pub line_index: usize,
    /// Inclusive document-wide start offset in UTF-16 code units.
    pub start_utf16: usize,
    /// Exclusive document-wide end offset in UTF-16 code units.
    pub end_utf16: usize,
}

/// Encodes search matches into flat `i32` triples `[line_index, start_utf16, end_utf16, ...]`
/// for zero-allocation JNI transfer.
pub fn encode_flat_matches(matches: &[SearchMatch]) -> Vec<i32> {
    let mut encoded = Vec::with_capacity(matches.len().saturating_mul(3));
    for item in matches {
        encoded.push(i32::try_from(item.line_index).unwrap_or(i32::MAX));
        encoded.push(i32::try_from(item.start_utf16).unwrap_or(i32::MAX));
        encoded.push(i32::try_from(item.end_utf16).unwrap_or(i32::MAX));
    }
    encoded
}

/// Searches `document` for all non-overlapping occurrences of `query` in strictly linear
/// `O(n + m)` time and `O(m)` auxiliary memory by streaming directly over the `Rope`.
pub fn search_document(
    document: &Document,
    query: &str,
    options: SearchOptions,
) -> Vec<SearchMatch> {
    if query.is_empty() || options.max_matches == 0 {
        return Vec::new();
    }

    let pattern = fold_chars(query, options.case_sensitive);
    if pattern.is_empty() {
        return Vec::new();
    }

    let mut runner = StreamingKmp::new(pattern, options);
    let mut line_index: usize = 0;
    let mut utf16_pos: usize = 0;

    for ch in document.rope().chars() {
        if runner.is_full() {
            break;
        }
        let ch_len = ch.len_utf16();
        let ch_start = utf16_pos;
        let ch_end = utf16_pos.saturating_add(ch_len);
        let word_flag = is_word_char(ch);

        if options.case_sensitive {
            runner.push(FoldedItem {
                ch,
                meta: FoldedMeta {
                    line_index,
                    orig_start_utf16: ch_start,
                    orig_end_utf16: ch_end,
                    is_word: word_flag,
                    is_char_start: true,
                    is_char_end: true,
                },
            });
        } else {
            let mut lower_iter = ch.to_lowercase().peekable();
            let mut first = true;
            while let Some(lower_ch) = lower_iter.next() {
                let last = lower_iter.peek().is_none();
                runner.push(FoldedItem {
                    ch: lower_ch,
                    meta: FoldedMeta {
                        line_index,
                        orig_start_utf16: ch_start,
                        orig_end_utf16: ch_end,
                        is_word: word_flag,
                        is_char_start: first,
                        is_char_end: last,
                    },
                });
                first = false;
                if runner.is_full() {
                    break;
                }
            }
        }

        utf16_pos = ch_end;
        if ch == '\n' {
            line_index = line_index.saturating_add(1);
        }
    }

    runner.finish()
}

#[derive(Debug, Clone, Copy)]
struct FoldedMeta {
    line_index: usize,
    orig_start_utf16: usize,
    orig_end_utf16: usize,
    is_word: bool,
    is_char_start: bool,
    is_char_end: bool,
}

#[derive(Debug, Clone, Copy)]
struct FoldedItem {
    ch: char,
    meta: FoldedMeta,
}

/// Streaming KMP automaton with 1-item lookahead and an `O(m)` sliding metadata window.
struct StreamingKmp {
    pattern: Vec<char>,
    lps: Vec<usize>,
    options: SearchOptions,
    /// Trailing `m + 1` processed items (back = current item, front = item before match).
    recent: VecDeque<FoldedMeta>,
    /// 1-element lookahead slot so `whole_word` right-boundary checks have exact context.
    pending: Option<FoldedItem>,
    matched_len: usize,
    results: Vec<SearchMatch>,
}

impl StreamingKmp {
    fn new(pattern: Vec<char>, options: SearchOptions) -> Self {
        let lps = build_kmp_table(&pattern);
        let window_cap = pattern.len().saturating_add(2);
        Self {
            pattern,
            lps,
            options,
            recent: VecDeque::with_capacity(window_cap),
            pending: None,
            matched_len: 0,
            results: Vec::new(),
        }
    }

    fn is_full(&self) -> bool {
        self.results.len() >= self.options.max_matches
    }

    fn push(&mut self, next_item: FoldedItem) {
        if self.is_full() {
            return;
        }
        if let Some(curr) = self.pending.replace(next_item) {
            self.step(curr, Some(next_item.meta));
        }
    }

    fn finish(mut self) -> Vec<SearchMatch> {
        if !self.is_full()
            && let Some(last) = self.pending.take()
        {
            self.step(last, None);
        }
        self.results
    }

    fn step(&mut self, curr: FoldedItem, lookahead: Option<FoldedMeta>) {
        let pat_len = self.pattern.len();
        self.recent.push_back(curr.meta);
        if self.recent.len() > pat_len.saturating_add(1) {
            self.recent.pop_front();
        }

        while self.matched_len > 0 && curr.ch != self.pattern[self.matched_len] {
            self.matched_len = self.lps[self.matched_len - 1];
        }
        if curr.ch == self.pattern[self.matched_len] {
            self.matched_len += 1;
        }

        if self.matched_len == pat_len {
            let start_idx = self.recent.len() - pat_len;
            let start_meta = self.recent[start_idx];
            let end_meta = curr.meta;

            // Reject partial-character matches inside multi-char case-folding expansions
            // (e.g. matching only 'i' or '\u{0307}' inside Turkish 'İ' U+0130).
            let char_aligned = start_meta.is_char_start && end_meta.is_char_end;

            let word_ok = if self.options.whole_word {
                let left_word = start_idx > 0 && self.recent[start_idx - 1].is_word;
                let right_word = lookahead.is_some_and(|next| next.is_word);
                !left_word && !right_word
            } else {
                true
            };

            if char_aligned && word_ok {
                self.results.push(SearchMatch {
                    line_index: start_meta.line_index,
                    start_utf16: start_meta.orig_start_utf16,
                    end_utf16: end_meta.orig_end_utf16,
                });
                // Non-overlapping match advancement.
                self.matched_len = 0;
            } else {
                self.matched_len = self.lps[self.matched_len - 1];
            }
        }
    }
}

fn is_word_char(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_'
}

fn fold_chars(input: &str, case_sensitive: bool) -> Vec<char> {
    if case_sensitive {
        input.chars().collect()
    } else {
        input.chars().flat_map(char::to_lowercase).collect()
    }
}

fn build_kmp_table(pattern: &[char]) -> Vec<usize> {
    let mut lps = vec![0usize; pattern.len()];
    let mut len: usize = 0;
    let mut i: usize = 1;

    while i < pattern.len() {
        if pattern[i] == pattern[len] {
            len += 1;
            lps[i] = len;
            i += 1;
        } else if len > 0 {
            len = lps[len - 1];
        } else {
            lps[i] = 0;
            i += 1;
        }
    }
    lps
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::DocumentId;

    #[test]
    fn case_insensitive_cyrillic_and_emoji_offsets_are_exact() {
        let doc = Document::from_text(DocumentId(1), "🌿 ЛЁН и лён\nВторой Лён");
        let matches = search_document(&doc, "лён", SearchOptions::default());

        assert_eq!(
            matches,
            vec![
                SearchMatch {
                    line_index: 0,
                    start_utf16: 3,
                    end_utf16: 6,
                },
                SearchMatch {
                    line_index: 0,
                    start_utf16: 9,
                    end_utf16: 12,
                },
                SearchMatch {
                    line_index: 1,
                    start_utf16: 20,
                    end_utf16: 23,
                },
            ]
        );
    }

    #[test]
    fn turkish_dotted_i_rejects_partial_char_matches_and_preserves_offsets() {
        // '\u{0130}' (1 UTF-16 unit) lowercases to 'i' + '\u{0307}' (2 chars).
        let doc = Document::from_text(DocumentId(2), "a\u{0130} ok");

        // Exact full match for "ok" after 'İ' has exact original UTF-16 offsets [3..5).
        assert_eq!(
            search_document(&doc, "ok", SearchOptions::default()),
            vec![SearchMatch {
                line_index: 0,
                start_utf16: 3,
                end_utf16: 5,
            }]
        );

        // Partial matches splitting 'İ' must be rejected cleanly.
        assert_eq!(
            search_document(&doc, "i", SearchOptions::default()),
            Vec::new()
        );
        assert_eq!(
            search_document(&doc, "ai", SearchOptions::default()),
            Vec::new()
        );
        assert_eq!(
            search_document(&doc, "\u{0307} ok", SearchOptions::default()),
            Vec::new()
        );

        // Full match including 'İ' succeeds with exact UTF-16 range [0..2).
        assert_eq!(
            search_document(&doc, "a\u{0130}", SearchOptions::default()),
            vec![SearchMatch {
                line_index: 0,
                start_utf16: 0,
                end_utf16: 2,
            }]
        );
    }

    #[test]
    fn whole_word_and_case_sensitive_filters_work() {
        let doc = Document::from_text(DocumentId(3), "md linum-md MD md_file");
        let matches = search_document(
            &doc,
            "md",
            SearchOptions {
                case_sensitive: true,
                whole_word: true,
                max_matches: 100,
            },
        );

        assert_eq!(
            matches,
            vec![
                SearchMatch {
                    line_index: 0,
                    start_utf16: 0,
                    end_utf16: 2,
                },
                SearchMatch {
                    line_index: 0,
                    start_utf16: 9,
                    end_utf16: 11,
                },
            ]
        );
    }

    #[test]
    fn multiline_search_resolves_line_index_and_stops_at_max_matches() {
        let doc = Document::from_text(DocumentId(4), "alpha\nbeta\ngamma\nbeta\ngamma");
        let single = search_document(
            &doc,
            "beta\ngamma",
            SearchOptions {
                case_sensitive: false,
                whole_word: false,
                max_matches: 1,
            },
        );

        assert_eq!(single.len(), 1);
        assert_eq!(single[0].line_index, 1);
        assert_eq!(encode_flat_matches(&single), vec![1, 6, 16]);
    }
}
