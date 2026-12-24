//! Core document model, `Rope`-backed text buffer, and UTF-8 / UTF-16 coordinate mapping
//! for **Linum MD**.

#![forbid(unsafe_code)]

use ropey::Rope;
use thiserror::Error;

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

/// Errors produced by core document operations.
#[derive(Debug, Error, PartialEq, Eq)]
pub enum DocumentError {
    /// Requested UTF-16 range is inverted or exceeds document bounds.
    #[error("invalid UTF-16 range [{start}..{end}) for document of length {len}")]
    InvalidUtf16Range {
        /// Inclusive start offset in UTF-16 code units.
        start: usize,
        /// Exclusive end offset in UTF-16 code units.
        end: usize,
        /// Current document length in UTF-16 code units.
        len: usize,
    },

    /// Requested UTF-16 offset falls inside a surrogate pair (not a Unicode scalar boundary).
    #[error("UTF-16 offset {offset} falls inside a surrogate pair")]
    InvalidUtf16Boundary {
        /// Offending UTF-16 code unit offset.
        offset: usize,
    },

    /// Requested line index is out of bounds.
    #[error("line index {index} out of bounds (line_count = {line_count})")]
    LineOutOfBounds {
        /// Requested zero-based line index.
        index: usize,
        /// Total number of lines in the document.
        line_count: usize,
    },
}

/// In-memory Markdown document backed by a `Rope` for `O(log n)` incremental edits.
#[derive(Debug, Clone)]
pub struct Document {
    id: DocumentId,
    rope: Rope,
    revision: u64,
}

impl Document {
    /// Creates a new document from a UTF-8 string slice.
    pub fn from_text(id: DocumentId, text: &str) -> Self {
        Self {
            id,
            rope: Rope::from_str(text),
            revision: 0,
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

    /// Applies an incremental edit addressed in Android UTF-16 code unit offsets.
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

        if start_char < end_char {
            self.rope.remove(start_char..end_char);
        }
        if !replacement.is_empty() {
            self.rope.insert(start_char, replacement);
        }

        self.revision = self.revision.saturating_add(1);
        Ok(self.revision)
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
        // '🌿' occupies 2 UTF-16 units; ' ' is at index 2; "Linum" starts at index 3.
        let revision = doc.apply_edit_utf16(3, 8, "Linum MD");

        assert_eq!(revision, Ok(1));
        assert_eq!(doc.to_utf8_string(), "🌿 Linum MD");
        assert_eq!(doc.revision(), 1);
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
        // 'Л' is 2 bytes (0..2); byte 1 is mid-char -> snaps to 0.
        assert_eq!(Document::utf8_byte_to_utf16_offset(text, 1), 0);
        // '🌿' starts at byte 7 (after 6 bytes Cyrillic + 1 space) and spans 4 bytes (7..11).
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
}
