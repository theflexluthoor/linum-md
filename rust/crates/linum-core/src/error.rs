//! Error types produced by `linum-core` document and store operations.

use thiserror::Error;

use crate::DocumentId;

/// Errors produced by core document and store operations.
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

    /// Referenced document handle does not exist in the store (closed or never opened).
    #[error("document handle {} not found", id.0)]
    DocumentNotFound {
        /// Missing document identifier.
        id: DocumentId,
    },

    /// Internal store synchronization lock was poisoned by an external panic.
    #[error("document store lock poisoned")]
    StorePoisoned,
}
