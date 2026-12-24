//! Bounded, memory-capped Undo / Redo history with O(1) smart typing coalescing
//! and zero-copy peek/commit semantics.

use std::collections::VecDeque;

/// Default maximum number of undo steps retained per document.
pub const DEFAULT_MAX_UNDO_STEPS: usize = 500;

/// Default maximum byte budget for stored undo/redo text payloads per document (8 MiB).
pub const DEFAULT_MAX_HISTORY_BYTES: usize = 8 * 1024 * 1024;

/// Maximum UTF-8 byte length of a single edit eligible for typing coalescing
/// (prevents large pastes from merging with adjacent keystrokes).
const MAX_COALESCABLE_EDIT_BYTES: usize = 16;

/// Maximum UTF-8 byte length of a single coalesced undo chunk (bounds worst-case merge cost
/// and keeps each undo step predictable).
const MAX_COALESCED_CHUNK_BYTES: usize = 256;

/// A single reversible edit operation addressed in UTF-16 code unit offsets.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EditRecord {
    /// Inclusive UTF-16 start offset where the edit occurred.
    pub start_utf16: usize,
    /// Original UTF-8 slice removed from `[start_utf16 .. start_utf16 + deleted_utf16_len)`.
    pub deleted_text: String,
    /// Cached UTF-16 code unit length of `deleted_text`.
    pub deleted_utf16_len: usize,
    /// Replacement UTF-8 slice inserted at `start_utf16`.
    pub inserted_text: String,
    /// Cached UTF-16 code unit length of `inserted_text`.
    pub inserted_utf16_len: usize,
    /// Whether this record can absorb subsequent contiguous single-character typing edits.
    pub coalescable: bool,
}

impl EditRecord {
    /// Creates a new [`EditRecord`] with precomputed UTF-16 lengths.
    pub fn new(
        start_utf16: usize,
        deleted_text: String,
        inserted_text: String,
        coalescable: bool,
    ) -> Self {
        let deleted_utf16_len = deleted_text.encode_utf16().count();
        let inserted_utf16_len = inserted_text.encode_utf16().count();
        Self {
            start_utf16,
            deleted_text,
            deleted_utf16_len,
            inserted_text,
            inserted_utf16_len,
            coalescable,
        }
    }

    /// Returns the cached length of `deleted_text` in UTF-16 code units (`O(1)`).
    pub fn deleted_utf16_len(&self) -> usize {
        self.deleted_utf16_len
    }

    /// Returns the cached length of `inserted_text` in UTF-16 code units (`O(1)`).
    pub fn inserted_utf16_len(&self) -> usize {
        self.inserted_utf16_len
    }

    /// Approximate heap footprint in bytes for memory budgeting.
    pub fn approx_bytes(&self) -> usize {
        self.deleted_text
            .len()
            .saturating_add(self.inserted_text.len())
    }
}

/// Result returned after applying an edit, undo, or redo operation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EditOutcome {
    /// Monotonically increasing document revision after the operation.
    pub revision: u64,
    /// Recommended caret position in UTF-16 code units after the operation.
    pub cursor_utf16: usize,
    /// Whether at least one undo step is now available.
    pub can_undo: bool,
    /// Whether at least one redo step is now available.
    pub can_redo: bool,
}

/// Bounded undo/redo stacks with contiguous-word typing coalescing.
#[derive(Debug, Clone)]
pub struct EditHistory {
    undo_stack: VecDeque<EditRecord>,
    redo_stack: Vec<EditRecord>,
    max_steps: usize,
    max_bytes: usize,
    total_bytes: usize,
}

impl Default for EditHistory {
    fn default() -> Self {
        Self::with_limits(DEFAULT_MAX_UNDO_STEPS, DEFAULT_MAX_HISTORY_BYTES)
    }
}

impl EditHistory {
    /// Creates an empty history with explicit step and byte limits.
    pub fn with_limits(max_steps: usize, max_bytes: usize) -> Self {
        Self {
            undo_stack: VecDeque::new(),
            redo_stack: Vec::new(),
            max_steps: max_steps.max(1),
            max_bytes: max_bytes.max(1024),
            total_bytes: 0,
        }
    }

    /// Records a newly applied edit, clearing any redo history and coalescing sequential typing
    /// edits when safe and requested.
    pub fn record(&mut self, mut entry: EditRecord) {
        self.clear_redo();

        if !Self::is_entry_coalescable(&entry) {
            entry.coalescable = false;
        }

        if entry.coalescable
            && let Some(prev) = self.undo_stack.back_mut()
            && Self::can_coalesce_insert(prev, &entry)
        {
            let added = entry.inserted_text.len();
            prev.inserted_text.push_str(&entry.inserted_text);
            prev.inserted_utf16_len = prev
                .inserted_utf16_len
                .saturating_add(entry.inserted_utf16_len);
            self.total_bytes = self.total_bytes.saturating_add(added);
            self.enforce_limits();
            return;
        }

        if entry.coalescable
            && let Some(prev) = self.undo_stack.back_mut()
            && Self::can_coalesce_backspace(prev, &entry)
        {
            let added = entry.deleted_text.len();
            let mut merged = String::with_capacity(added.saturating_add(prev.deleted_text.len()));
            merged.push_str(&entry.deleted_text);
            merged.push_str(&prev.deleted_text);
            prev.start_utf16 = entry.start_utf16;
            prev.deleted_text = merged;
            prev.deleted_utf16_len = prev
                .deleted_utf16_len
                .saturating_add(entry.deleted_utf16_len);
            self.total_bytes = self.total_bytes.saturating_add(added);
            self.enforce_limits();
            return;
        }

        self.total_bytes = self.total_bytes.saturating_add(entry.approx_bytes());
        self.undo_stack.push_back(entry);
        self.enforce_limits();
    }

    /// Prevents the next edit from merging into the most recent undo entry (e.g. on focus loss,
    /// save, or mode switch).
    pub fn break_coalescing(&mut self) {
        if let Some(last) = self.undo_stack.back_mut() {
            last.coalescable = false;
        }
    }

    /// Borrows the next record to undo without mutating stacks (enables zero-copy validation).
    pub fn peek_undo(&self) -> Option<&EditRecord> {
        self.undo_stack.back()
    }

    /// Moves the top undo record onto the redo stack after the edit has been safely applied.
    pub fn commit_undo(&mut self) {
        if let Some(mut entry) = self.undo_stack.pop_back() {
            entry.coalescable = false;
            self.redo_stack.push(entry);
        }
    }

    /// Borrows the next record to redo without mutating stacks (enables zero-copy validation).
    pub fn peek_redo(&self) -> Option<&EditRecord> {
        self.redo_stack.last()
    }

    /// Moves the top redo record back onto the undo stack after the edit has been safely applied.
    pub fn commit_redo(&mut self) {
        if let Some(mut entry) = self.redo_stack.pop() {
            entry.coalescable = false;
            self.undo_stack.push_back(entry);
        }
    }

    /// Returns `true` if at least one undo step exists.
    pub fn can_undo(&self) -> bool {
        !self.undo_stack.is_empty()
    }

    /// Returns `true` if at least one redo step exists.
    pub fn can_redo(&self) -> bool {
        !self.redo_stack.is_empty()
    }

    /// Number of undo steps currently stored.
    pub fn undo_len(&self) -> usize {
        self.undo_stack.len()
    }

    /// Number of redo steps currently stored.
    pub fn redo_len(&self) -> usize {
        self.redo_stack.len()
    }

    /// Total approximate payload bytes tracked across undo and redo stacks.
    pub fn total_bytes(&self) -> usize {
        self.total_bytes
    }

    fn clear_redo(&mut self) {
        for entry in self.redo_stack.drain(..) {
            self.total_bytes = self.total_bytes.saturating_sub(entry.approx_bytes());
        }
    }

    fn enforce_limits(&mut self) {
        while self.undo_stack.len() > self.max_steps
            || (self.undo_stack.len() > 1 && self.total_bytes > self.max_bytes)
        {
            if let Some(evicted) = self.undo_stack.pop_front() {
                self.total_bytes = self.total_bytes.saturating_sub(evicted.approx_bytes());
            } else {
                break;
            }
        }
    }

    fn is_entry_coalescable(entry: &EditRecord) -> bool {
        if !entry.coalescable {
            return false;
        }
        let pure_insert = entry.deleted_text.is_empty() && !entry.inserted_text.is_empty();
        let pure_delete = entry.inserted_text.is_empty() && !entry.deleted_text.is_empty();
        if !pure_insert && !pure_delete {
            return false;
        }
        let payload = if pure_insert {
            &entry.inserted_text
        } else {
            &entry.deleted_text
        };
        payload.len() <= MAX_COALESCABLE_EDIT_BYTES && !payload.contains(['\n', '\r'])
    }

    /// Coalesces consecutive pure insertions typed at the exact end of the previous insertion,
    /// stopping at whitespace boundaries, line breaks, or chunk cap.
    fn can_coalesce_insert(prev: &EditRecord, next: &EditRecord) -> bool {
        if !prev.coalescable || !prev.deleted_text.is_empty() || !next.deleted_text.is_empty() {
            return false;
        }
        if prev.inserted_text.is_empty() || next.inserted_text.is_empty() {
            return false;
        }
        if prev
            .inserted_text
            .len()
            .saturating_add(next.inserted_text.len())
            > MAX_COALESCED_CHUNK_BYTES
        {
            return false;
        }
        if prev.inserted_text.contains(['\n', '\r']) || next.inserted_text.contains(['\n', '\r']) {
            return false;
        }
        let expected_start = prev.start_utf16.saturating_add(prev.inserted_utf16_len);
        if next.start_utf16 != expected_start {
            return false;
        }
        let prev_ends_word_break = prev
            .inserted_text
            .chars()
            .next_back()
            .is_some_and(char::is_whitespace);
        !prev_ends_word_break
    }

    /// Coalesces consecutive backward deletions (backspace presses) within a single word and
    /// bounded chunk cap.
    fn can_coalesce_backspace(prev: &EditRecord, next: &EditRecord) -> bool {
        if !prev.coalescable || !prev.inserted_text.is_empty() || !next.inserted_text.is_empty() {
            return false;
        }
        if prev.deleted_text.is_empty() || next.deleted_text.is_empty() {
            return false;
        }
        if prev
            .deleted_text
            .len()
            .saturating_add(next.deleted_text.len())
            > MAX_COALESCED_CHUNK_BYTES
        {
            return false;
        }
        if prev.deleted_text.contains(['\n', '\r']) || next.deleted_text.contains(['\n', '\r']) {
            return false;
        }
        let next_end = next.start_utf16.saturating_add(next.deleted_utf16_len);
        if next_end != prev.start_utf16 {
            return false;
        }
        // Break backspace coalescing when crossing a whitespace boundary.
        let prev_starts_whitespace = prev
            .deleted_text
            .chars()
            .next()
            .is_some_and(char::is_whitespace);
        let next_is_whitespace = next
            .deleted_text
            .chars()
            .next_back()
            .is_some_and(char::is_whitespace);
        !prev_starts_whitespace || next_is_whitespace
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn coalesces_contiguous_word_inserts_and_breaks_at_space() {
        let mut history = EditHistory::default();
        history.record(EditRecord::new(0, String::new(), "L".to_string(), true));
        history.record(EditRecord::new(1, String::new(), "i".to_string(), true));
        history.record(EditRecord::new(2, String::new(), " ".to_string(), true));
        history.record(EditRecord::new(3, String::new(), "M".to_string(), true));

        assert_eq!(history.undo_len(), 2);
        assert_eq!(
            history.peek_undo().map(|e| e.inserted_text.as_str()),
            Some("M")
        );
        history.commit_undo();
        assert_eq!(
            history.peek_undo().map(|e| e.inserted_text.as_str()),
            Some("Li ")
        );
    }

    #[test]
    fn coalesces_backspaces_per_word_and_does_not_absorb_multiline_pastes() {
        let mut history = EditHistory::default();
        // Backspace "ab" then " " then "c" -> two groups ("c" and " ab").
        history.record(EditRecord::new(4, "b".to_string(), String::new(), true));
        history.record(EditRecord::new(3, "a".to_string(), String::new(), true));
        history.record(EditRecord::new(2, " ".to_string(), String::new(), true));
        history.record(EditRecord::new(1, "c".to_string(), String::new(), true));
        assert_eq!(history.undo_len(), 2);
        assert_eq!(
            history.peek_undo().map(|e| e.deleted_text.as_str()),
            Some("c")
        );

        // Multi-line paste must never absorb a subsequent keystroke.
        let mut paste_history = EditHistory::default();
        paste_history.record(EditRecord::new(
            0,
            String::new(),
            "line1\nline2".to_string(),
            true,
        ));
        paste_history.record(EditRecord::new(11, String::new(), "!".to_string(), true));
        assert_eq!(paste_history.undo_len(), 2);
    }

    #[test]
    fn break_coalescing_and_redo_clearing_work() {
        let mut history = EditHistory::default();
        history.record(EditRecord::new(0, String::new(), "a".to_string(), true));
        history.break_coalescing();
        history.record(EditRecord::new(1, String::new(), "b".to_string(), true));
        assert_eq!(history.undo_len(), 2);

        history.commit_undo();
        assert!(history.can_redo());
        history.record(EditRecord::new(1, String::new(), "c".to_string(), false));
        assert!(!history.can_redo());
        assert_eq!(history.redo_len(), 0);
    }

    #[test]
    fn enforces_max_step_and_byte_budget_eviction() {
        let mut step_limited = EditHistory::with_limits(2, 1024);
        for idx in 0..4 {
            step_limited.record(EditRecord::new(idx, String::new(), "x".to_string(), false));
        }
        assert_eq!(step_limited.undo_len(), 2);

        // Byte budget floor is 1024 bytes: three 600-byte entries must evict down to 1 entry.
        let mut byte_limited = EditHistory::with_limits(100, 1024);
        let chunk = "a".repeat(600);
        byte_limited.record(EditRecord::new(0, String::new(), chunk.clone(), false));
        byte_limited.record(EditRecord::new(600, String::new(), chunk.clone(), false));
        byte_limited.record(EditRecord::new(1200, String::new(), chunk, false));
        assert_eq!(byte_limited.undo_len(), 1);
        assert_eq!(byte_limited.total_bytes(), 600);
    }
}
