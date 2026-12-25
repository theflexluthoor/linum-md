//! `Rope`-backed in-memory Markdown document with UTF-16 incremental edits,
//! viewport line reads, and zero-copy, exception-safe Undo / Redo history.

use ropey::Rope;

use crate::error::DocumentError;
use crate::history::{EditHistory, EditOutcome, EditRecord};

/// Opaque identifier of a live document managed by the Rust engine.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct DocumentId(pub u64);

/// Summary metrics of a loaded document.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DocumentMetrics {
    /// Total number of logical lines (at least 1 for an empty document).
    pub line_count: usize,
    /// Total length in UTF-8 bytes.
    pub utf8_bytes: usize,
    /// Total length in UTF-16 code units (Android `CharSequence` coordinates).
    pub utf16_units: usize,
    /// Total number of Unicode scalar values.
    pub char_count: usize,
}

/// In-memory Markdown document backed by a `Rope` for `O(log n)` incremental edits.
#[derive(Debug, Clone)]
pub struct Document {
    id: DocumentId,
    rope: Rope,
    revision: u64,
    history: EditHistory,
}

impl Document {
    /// Creates a new document from a UTF-8 string slice.
    pub fn from_text(id: DocumentId, text: &str) -> Self {
        Self {
            id,
            rope: Rope::from_str(text),
            revision: 0,
            history: EditHistory::default(),
        }
    }

    /// Returns the document's identifier.
    pub fn id(&self) -> DocumentId {
        self.id
    }

    /// Returns the monotonically increasing edit revision counter.
    pub fn revision(&self) -> u64 {
        self.revision
    }

    /// Returns `true` if at least one undo step is available.
    pub fn can_undo(&self) -> bool {
        self.history.can_undo()
    }

    /// Returns `true` if at least one redo step is available.
    pub fn can_redo(&self) -> bool {
        self.history.can_redo()
    }

    /// Breaks undo coalescing so the next edit starts a fresh undo group.
    pub fn break_undo_coalescing(&mut self) {
        self.history.break_coalescing();
    }

    /// Provides read-only access to the underlying `Rope` for internal core algorithms.
    pub(crate) fn rope(&self) -> &Rope {
        &self.rope
    }

    /// Computes summary document metrics in `O(1)` time from the `Rope` metadata.
    pub fn metrics(&self) -> DocumentMetrics {
        DocumentMetrics {
            line_count: self.rope.len_lines(),
            utf8_bytes: self.rope.len_bytes(),
            utf16_units: self.rope.len_utf16_cu(),
            char_count: self.rope.len_chars(),
        }
    }

    /// Returns the full document contents as an owned UTF-8 `String`.
    pub fn to_utf8_string(&self) -> String {
        self.rope.to_string()
    }

    /// Returns a single zero-based line as a UTF-8 `String` (including its line ending if any).
    ///
    /// # Errors
    /// Returns [`DocumentError::LineOutOfBounds`] when `line_index >= line_count`.
    pub fn line_text(&self, line_index: usize) -> Result<String, DocumentError> {
        let line_count = self.rope.len_lines();
        if line_index >= line_count {
            return Err(DocumentError::LineOutOfBounds {
                index: line_index,
                line_count,
            });
        }
        Ok(self.rope.line(line_index).to_string())
    }

    /// Reads a viewport window of up to `count` lines starting at `start_line` without
    /// copying the entire document.
    pub fn read_lines_range(&self, start_line: usize, count: usize) -> Vec<String> {
        let line_count = self.rope.len_lines();
        if start_line >= line_count || count == 0 {
            return Vec::new();
        }
        let end_line = start_line.saturating_add(count).min(line_count);
        let mut lines = Vec::with_capacity(end_line - start_line);
        for idx in start_line..end_line {
            lines.push(self.rope.line(idx).to_string());
        }
        lines
    }

    /// Resolves a UTF-16 code unit offset to its zero-based line index in `O(log n)` time.
    /// Offsets past the end of the document clamp safely to the last line.
    pub fn line_index_for_utf16(&self, utf16_offset: usize) -> usize {
        let clamped = utf16_offset.min(self.rope.len_utf16_cu());
        let char_idx = self.rope.utf16_cu_to_char(clamped);
        let line_count = self.rope.len_lines();
        self.rope
            .char_to_line(char_idx)
            .min(line_count.saturating_sub(1))
    }

    /// Returns the zero-based starting line of the next undo step, if one exists.
    pub fn next_undo_line(&self) -> Option<usize> {
        self.history
            .peek_undo()
            .map(|entry| self.line_index_for_utf16(entry.start_utf16))
    }

    /// Returns the zero-based starting line of the next redo step, if one exists.
    pub fn next_redo_line(&self) -> Option<usize> {
        self.history
            .peek_redo()
            .map(|entry| self.line_index_for_utf16(entry.start_utf16))
    }

    /// Visits lines starting at `start_line` in `O(1)` amortized time per line without
    /// per-line heap allocations whenever a line lies within a single `Rope` chunk, reusing
    /// one scratch buffer for chunk-straddling lines. Stops immediately if `visitor` returns
    /// `false`.
    pub fn visit_lines_from<F>(&self, start_line: usize, mut visitor: F)
    where
        F: FnMut(usize, &str) -> bool,
    {
        let line_count = self.rope.len_lines();
        if start_line >= line_count {
            return;
        }
        let mut scratch = String::new();
        for (offset, slice) in self.rope.lines_at(start_line).enumerate() {
            let idx = start_line + offset;
            let keep_going = if let Some(text) = slice.as_str() {
                visitor(idx, text)
            } else {
                scratch.clear();
                for chunk in slice.chunks() {
                    scratch.push_str(chunk);
                }
                visitor(idx, &scratch)
            };
            if !keep_going {
                break;
            }
        }
    }

    /// Applies an incremental edit addressed in Android UTF-16 code unit offsets without
    /// coalescing (compatibility convenience returning the new revision).
    ///
    /// # Errors
    /// - Returns [`DocumentError::InvalidUtf16Range`] if `start_utf16 > end_utf16` or
    ///   `end_utf16 > len_utf16_cu`.
    /// - Returns [`DocumentError::InvalidUtf16Boundary`] if either offset splits a UTF-16
    ///   surrogate pair.
    pub fn apply_edit_utf16(
        &mut self,
        start_utf16: usize,
        end_utf16: usize,
        replacement: &str,
    ) -> Result<u64, DocumentError> {
        let outcome = self.edit_utf16(start_utf16, end_utf16, replacement, false)?;
        Ok(outcome.revision)
    }

    /// Applies an incremental UTF-16 edit, records it in the Undo/Redo stack, and returns
    /// the updated revision, cursor position, and history availability.
    ///
    /// # Errors
    /// - Returns [`DocumentError::InvalidUtf16Range`] if `start_utf16 > end_utf16` or
    ///   `end_utf16 > len_utf16_cu`.
    /// - Returns [`DocumentError::InvalidUtf16Boundary`] if either offset splits a UTF-16
    ///   surrogate pair.
    pub fn edit_utf16(
        &mut self,
        start_utf16: usize,
        end_utf16: usize,
        replacement: &str,
        allow_coalesce: bool,
    ) -> Result<EditOutcome, DocumentError> {
        let (start_char, end_char) = self.validate_utf16_range(start_utf16, end_utf16)?;

        let deleted_text = if start_char < end_char {
            self.rope.slice(start_char..end_char).to_string()
        } else {
            String::new()
        };

        if deleted_text == replacement {
            return Ok(EditOutcome {
                revision: self.revision,
                cursor_utf16: start_utf16.saturating_add(replacement.encode_utf16().count()),
                can_undo: self.history.can_undo(),
                can_redo: self.history.can_redo(),
            });
        }

        if start_char < end_char {
            self.rope.remove(start_char..end_char);
        }
        if !replacement.is_empty() {
            self.rope.insert(start_char, replacement);
        }

        let record = EditRecord::new(
            start_utf16,
            deleted_text,
            replacement.to_string(),
            allow_coalesce,
        );
        let inserted_utf16 = record.inserted_utf16_len();
        self.history.record(record);
        self.revision = self.revision.saturating_add(1);

        Ok(EditOutcome {
            revision: self.revision,
            cursor_utf16: start_utf16.saturating_add(inserted_utf16),
            can_undo: self.history.can_undo(),
            can_redo: self.history.can_redo(),
        })
    }

    /// Reverts the most recent edit group atomically without cloning the edit payload.
    /// Returns `Ok(None)` when there is nothing to undo.
    ///
    /// # Errors
    /// Returns [`DocumentError`] if internal history bounds ever diverge from the buffer
    /// (leaving the undo/redo stacks intact).
    pub fn undo(&mut self) -> Result<Option<EditOutcome>, DocumentError> {
        let Some(entry) = self.history.peek_undo() else {
            return Ok(None);
        };

        let start_utf16 = entry.start_utf16;
        let end_utf16 = start_utf16.saturating_add(entry.inserted_utf16_len());
        let cursor_utf16 = start_utf16.saturating_add(entry.deleted_utf16_len());

        let (start_char, end_char) = self.validate_utf16_range(start_utf16, end_utf16)?;
        if start_char < end_char {
            self.rope.remove(start_char..end_char);
        }
        if !entry.deleted_text.is_empty() {
            self.rope.insert(start_char, &entry.deleted_text);
        }

        self.history.commit_undo();
        self.revision = self.revision.saturating_add(1);

        Ok(Some(EditOutcome {
            revision: self.revision,
            cursor_utf16,
            can_undo: self.history.can_undo(),
            can_redo: self.history.can_redo(),
        }))
    }

    /// Re-applies the most recently undone edit group atomically without cloning the edit payload.
    /// Returns `Ok(None)` when redo is empty.
    ///
    /// # Errors
    /// Returns [`DocumentError`] if internal history bounds ever diverge from the buffer
    /// (leaving the undo/redo stacks intact).
    pub fn redo(&mut self) -> Result<Option<EditOutcome>, DocumentError> {
        let Some(entry) = self.history.peek_redo() else {
            return Ok(None);
        };

        let start_utf16 = entry.start_utf16;
        let end_utf16 = start_utf16.saturating_add(entry.deleted_utf16_len());
        let cursor_utf16 = start_utf16.saturating_add(entry.inserted_utf16_len());

        let (start_char, end_char) = self.validate_utf16_range(start_utf16, end_utf16)?;
        if start_char < end_char {
            self.rope.remove(start_char..end_char);
        }
        if !entry.inserted_text.is_empty() {
            self.rope.insert(start_char, &entry.inserted_text);
        }

        self.history.commit_redo();
        self.revision = self.revision.saturating_add(1);

        Ok(Some(EditOutcome {
            revision: self.revision,
            cursor_utf16,
            can_undo: self.history.can_undo(),
            can_redo: self.history.can_redo(),
        }))
    }

    /// Converts a UTF-8 byte offset inside a line slice into a UTF-16 code unit offset.
    ///
    /// If `byte_offset` falls inside a multi-byte UTF-8 sequence or past the end of `slice`,
    /// it safely snaps down to the nearest valid UTF-8 scalar boundary without panicking.
    pub fn utf8_byte_to_utf16_offset(slice: &str, byte_offset: usize) -> usize {
        let mut clamped = byte_offset.min(slice.len());
        while clamped > 0 && !slice.is_char_boundary(clamped) {
            clamped -= 1;
        }
        slice[..clamped].encode_utf16().count()
    }

    fn validate_utf16_range(
        &self,
        start_utf16: usize,
        end_utf16: usize,
    ) -> Result<(usize, usize), DocumentError> {
        let total_utf16 = self.rope.len_utf16_cu();
        if start_utf16 > end_utf16 || end_utf16 > total_utf16 {
            return Err(DocumentError::InvalidUtf16Range {
                start: start_utf16,
                end: end_utf16,
                len: total_utf16,
            });
        }

        let start_char = self.rope.utf16_cu_to_char(start_utf16);
        if self.rope.char_to_utf16_cu(start_char) != start_utf16 {
            return Err(DocumentError::InvalidUtf16Boundary {
                offset: start_utf16,
            });
        }

        let end_char = self.rope.utf16_cu_to_char(end_utf16);
        if self.rope.char_to_utf16_cu(end_char) != end_utf16 {
            return Err(DocumentError::InvalidUtf16Boundary { offset: end_utf16 });
        }

        Ok((start_char, end_char))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn metrics_handle_cyrillic_and_emoji_surrogate_pairs() {
        let doc = Document::from_text(DocumentId(1), "# Лён 🌿\nТекст");
        let metrics = doc.metrics();

        assert_eq!(metrics.line_count, 2);
        assert_eq!(metrics.char_count, 13);
        assert_eq!(metrics.utf16_units, 14);
    }

    #[test]
    fn incremental_utf16_edit_updates_text_and_revision() {
        let mut doc = Document::from_text(DocumentId(7), "🌿 Linum");
        let revision = doc.apply_edit_utf16(3, 8, "Linum MD");

        assert_eq!(revision, Ok(1));
        assert_eq!(doc.to_utf8_string(), "🌿 Linum MD");
        assert_eq!(doc.revision(), 1);
    }

    #[test]
    fn undo_and_redo_restore_text_and_cursor_accurately() {
        let mut doc = Document::from_text(DocumentId(10), "Привет ");
        assert_eq!(
            doc.edit_utf16(7, 7, "л", true).map(|o| o.cursor_utf16),
            Ok(8)
        );
        assert_eq!(
            doc.edit_utf16(8, 8, "ё", true).map(|o| o.cursor_utf16),
            Ok(9)
        );
        assert_eq!(
            doc.edit_utf16(9, 9, "н", true).map(|o| o.cursor_utf16),
            Ok(10)
        );
        assert_eq!(doc.to_utf8_string(), "Привет лён");

        let undone = doc.undo();
        assert_eq!(
            undone,
            Ok(Some(EditOutcome {
                revision: 4,
                cursor_utf16: 7,
                can_undo: false,
                can_redo: true,
            }))
        );
        assert_eq!(doc.to_utf8_string(), "Привет ");

        let redone = doc.redo();
        assert_eq!(
            redone,
            Ok(Some(EditOutcome {
                revision: 5,
                cursor_utf16: 10,
                can_undo: true,
                can_redo: false,
            }))
        );
        assert_eq!(doc.to_utf8_string(), "Привет лён");
    }

    #[test]
    fn read_lines_range_slices_viewport_safely() {
        let doc = Document::from_text(DocumentId(11), "a\nb\nc\nd");
        assert_eq!(
            doc.read_lines_range(1, 2),
            vec!["b\n".to_string(), "c\n".to_string()]
        );
        assert_eq!(doc.read_lines_range(3, 10), vec!["d".to_string()]);
        assert_eq!(doc.read_lines_range(10, 5), Vec::<String>::new());
    }

    #[test]
    fn edit_splitting_surrogate_pair_returns_boundary_error() {
        let mut doc = Document::from_text(DocumentId(8), "🌿 ok");
        assert_eq!(
            doc.apply_edit_utf16(1, 2, "x"),
            Err(DocumentError::InvalidUtf16Boundary { offset: 1 })
        );
        assert_eq!(
            doc.apply_edit_utf16(0, 1, ""),
            Err(DocumentError::InvalidUtf16Boundary { offset: 1 })
        );
        assert_eq!(doc.revision(), 0);
    }

    #[test]
    fn utf8_byte_to_utf16_offset_snaps_safely_on_non_char_boundaries() {
        let text = "Лён 🌿";
        assert_eq!(Document::utf8_byte_to_utf16_offset(text, 1), 0);
        assert_eq!(Document::utf8_byte_to_utf16_offset(text, 9), 4);
        assert_eq!(Document::utf8_byte_to_utf16_offset(text, 999), 6);
    }

    #[test]
    fn invalid_utf16_range_returns_error() {
        let mut doc = Document::from_text(DocumentId(2), "abc");
        let err = doc.apply_edit_utf16(2, 10, "x");

        assert_eq!(
            err,
            Err(DocumentError::InvalidUtf16Range {
                start: 2,
                end: 10,
                len: 3,
            })
        );
    }

    #[test]
    fn line_out_of_bounds_returns_error() {
        let doc = Document::from_text(DocumentId(3), "one\ntwo");
        assert_eq!(doc.line_text(0), Ok("one\n".to_string()));
        assert_eq!(
            doc.line_text(5),
            Err(DocumentError::LineOutOfBounds {
                index: 5,
                line_count: 2,
            })
        );
    }

    #[test]
    fn line_count_ignores_unicode_line_separators_matching_parser() {
        let doc = Document::from_text(DocumentId(9), "a\u{2028}b\nc");
        assert_eq!(doc.metrics().line_count, 2);
    }

    #[test]
    fn line_index_for_utf16_and_visit_lines_from_stop_early() {
        let doc = Document::from_text(DocumentId(12), "🌿\nsecond\nthird");
        // "🌿\n" is 3 UTF-16 units (2 + 1) -> offset 3 starts line 1.
        assert_eq!(doc.line_index_for_utf16(0), 0);
        assert_eq!(doc.line_index_for_utf16(3), 1);
        assert_eq!(doc.line_index_for_utf16(999), 2);

        let mut visited = Vec::new();
        doc.visit_lines_from(1, |idx, text| {
            visited.push((idx, text.to_string()));
            false
        });
        assert_eq!(visited, vec![(1, "second\n".to_string())]);
    }
}
