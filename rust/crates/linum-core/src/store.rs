//! Thread-safe registry of live open Markdown documents keyed by [`DocumentId`],
//! using per-document `Arc<RwLock<Document>>` locking so background work on one document
//! never blocks interactive edits on another.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, RwLock};

use crate::document::{Document, DocumentId, DocumentMetrics};
use crate::error::DocumentError;
use crate::history::EditOutcome;
use crate::search::{SearchMatch, SearchOptions, search_document};

/// Thread-safe in-memory store managing active [`Document`] instances shared between
/// Reading and Editing views.
#[derive(Debug)]
pub struct DocumentStore {
    next_id: AtomicU64,
    documents: RwLock<HashMap<DocumentId, Arc<RwLock<Document>>>>,
}

impl Default for DocumentStore {
    fn default() -> Self {
        Self::new()
    }
}

impl DocumentStore {
    /// Creates an empty [`DocumentStore`] whose first issued handle is `DocumentId(1)`.
    pub fn new() -> Self {
        Self {
            next_id: AtomicU64::new(1),
            documents: RwLock::new(HashMap::new()),
        }
    }

    /// Loads UTF-8 Markdown content into the store and returns a fresh positive [`DocumentId`].
    ///
    /// # Errors
    /// Returns [`DocumentError::StorePoisoned`] if the internal lock is poisoned.
    pub fn open(&self, text: &str) -> Result<DocumentId, DocumentError> {
        let raw_id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let id = DocumentId(raw_id.max(1));
        let doc = Arc::new(RwLock::new(Document::from_text(id, text)));
        let mut guard = self
            .documents
            .write()
            .map_err(|_| DocumentError::StorePoisoned)?;
        guard.insert(id, doc);
        Ok(id)
    }

    /// Closes and frees a document, dropping the removed document outside the registry write lock.
    /// Returns `true` if the handle existed.
    ///
    /// # Errors
    /// Returns [`DocumentError::StorePoisoned`] if the internal lock is poisoned.
    pub fn close(&self, id: DocumentId) -> Result<bool, DocumentError> {
        let removed = {
            let mut guard = self
                .documents
                .write()
                .map_err(|_| DocumentError::StorePoisoned)?;
            guard.remove(&id)
        };
        let existed = removed.is_some();
        drop(removed);
        Ok(existed)
    }

    /// Returns the number of currently open documents.
    ///
    /// # Errors
    /// Returns [`DocumentError::StorePoisoned`] if the internal lock is poisoned.
    pub fn open_count(&self) -> Result<usize, DocumentError> {
        let guard = self
            .documents
            .read()
            .map_err(|_| DocumentError::StorePoisoned)?;
        Ok(guard.len())
    }

    fn get_handle(&self, id: DocumentId) -> Result<Arc<RwLock<Document>>, DocumentError> {
        let guard = self
            .documents
            .read()
            .map_err(|_| DocumentError::StorePoisoned)?;
        guard
            .get(&id)
            .cloned()
            .ok_or(DocumentError::DocumentNotFound { id })
    }

    /// Executes a read-only closure against a live document under a per-document shared lock.
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn with_document<T>(
        &self,
        id: DocumentId,
        f: impl FnOnce(&Document) -> T,
    ) -> Result<T, DocumentError> {
        let handle = self.get_handle(id)?;
        let doc = handle.read().map_err(|_| DocumentError::StorePoisoned)?;
        Ok(f(&doc))
    }

    /// Executes a mutating closure against a live document under a per-document exclusive lock.
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn with_document_mut<T>(
        &self,
        id: DocumentId,
        f: impl FnOnce(&mut Document) -> Result<T, DocumentError>,
    ) -> Result<T, DocumentError> {
        let handle = self.get_handle(id)?;
        let mut doc = handle.write().map_err(|_| DocumentError::StorePoisoned)?;
        f(&mut doc)
    }

    /// Returns document metrics, revision, and Undo/Redo flags for `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn snapshot_status(
        &self,
        id: DocumentId,
    ) -> Result<(DocumentMetrics, u64, bool, bool), DocumentError> {
        self.with_document(id, |doc| {
            (
                doc.metrics(),
                doc.revision(),
                doc.can_undo(),
                doc.can_redo(),
            )
        })
    }

    /// Returns a single zero-based line from document `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError`] if the handle is missing, line is out of bounds, or lock poisoned.
    pub fn line_text(&self, id: DocumentId, line_index: usize) -> Result<String, DocumentError> {
        let handle = self.get_handle(id)?;
        let doc = handle.read().map_err(|_| DocumentError::StorePoisoned)?;
        doc.line_text(line_index)
    }

    /// Reads a viewport window of lines starting at `start_line`.
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn read_lines_range(
        &self,
        id: DocumentId,
        start_line: usize,
        count: usize,
    ) -> Result<Vec<String>, DocumentError> {
        self.with_document(id, |doc| doc.read_lines_range(start_line, count))
    }

    /// Returns the full UTF-8 document text (used for atomic SAF writes).
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn read_full_text(&self, id: DocumentId) -> Result<String, DocumentError> {
        self.with_document(id, Document::to_utf8_string)
    }

    /// Applies an incremental UTF-16 edit to document `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError`] if the handle is missing or the UTF-16 range/boundary is invalid.
    pub fn edit_utf16(
        &self,
        id: DocumentId,
        start_utf16: usize,
        end_utf16: usize,
        replacement: &str,
        allow_coalesce: bool,
    ) -> Result<EditOutcome, DocumentError> {
        self.with_document_mut(id, |doc| {
            doc.edit_utf16(start_utf16, end_utf16, replacement, allow_coalesce)
        })
    }

    /// Breaks undo coalescing on document `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn break_undo_coalescing(&self, id: DocumentId) -> Result<(), DocumentError> {
        self.with_document_mut(id, |doc| {
            doc.break_undo_coalescing();
            Ok(())
        })
    }

    /// Undoes the latest edit group on document `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError`] if the handle is missing or lock is poisoned.
    pub fn undo(&self, id: DocumentId) -> Result<Option<EditOutcome>, DocumentError> {
        self.with_document_mut(id, Document::undo)
    }

    /// Redoes the latest undone edit group on document `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError`] if the handle is missing or lock is poisoned.
    pub fn redo(&self, id: DocumentId) -> Result<Option<EditOutcome>, DocumentError> {
        self.with_document_mut(id, Document::redo)
    }

    /// Runs a linear-time Unicode search over document `id`.
    ///
    /// # Errors
    /// Returns [`DocumentError::DocumentNotFound`] or [`DocumentError::StorePoisoned`].
    pub fn search(
        &self,
        id: DocumentId,
        query: &str,
        options: SearchOptions,
    ) -> Result<Vec<SearchMatch>, DocumentError> {
        self.with_document(id, |doc| search_document(doc, query, options))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_store_starts_handles_at_one() {
        let store = DocumentStore::default();
        assert_eq!(store.open("hi"), Ok(DocumentId(1)));
    }

    #[test]
    fn lifecycle_open_edit_search_undo_close() {
        let store = DocumentStore::new();
        let id = store.open("# Linum\n\nТекст").ok();
        assert!(id.is_some());
        let Some(id) = id else {
            return;
        };

        assert_eq!(store.open_count(), Ok(1));

        let edited = store.edit_utf16(id, 7, 7, " MD", false);
        assert!(edited.is_ok());
        assert_eq!(
            store.read_full_text(id),
            Ok("# Linum MD\n\nТекст".to_string())
        );
        assert_eq!(store.line_text(id, 0), Ok("# Linum MD\n".to_string()));

        let matches = store.search(id, "md", SearchOptions::default());
        assert_eq!(matches.as_ref().map(Vec::len), Ok(1));

        assert!(store.undo(id).ok().flatten().is_some());
        assert_eq!(store.read_full_text(id), Ok("# Linum\n\nТекст".to_string()));

        assert_eq!(store.close(id), Ok(true));
        assert_eq!(store.close(id), Ok(false));
        assert_eq!(
            store.read_full_text(id),
            Err(DocumentError::DocumentNotFound { id })
        );
    }
}
