//! Core document engine for **Linum MD**: `Rope`-backed text buffer, bounded Undo/Redo
//! history, linear-time Unicode KMP search, and thread-safe [`DocumentStore`].

#![forbid(unsafe_code)]

mod document;
mod error;
mod history;
mod search;
mod store;

pub use document::{Document, DocumentId, DocumentMetrics};
pub use error::DocumentError;
pub use history::{
    DEFAULT_MAX_HISTORY_BYTES, DEFAULT_MAX_UNDO_STEPS, EditHistory, EditOutcome, EditRecord,
};
pub use search::{
    DEFAULT_MAX_SEARCH_MATCHES, SearchMatch, SearchOptions, encode_flat_matches, search_document,
};
pub use store::DocumentStore;
