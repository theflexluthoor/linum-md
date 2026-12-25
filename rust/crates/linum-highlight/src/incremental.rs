//! Incremental per-document multi-line state index for `O(1)` amortized syntax updates
//! and bounded, viewport-only line highlighting.

use linum_core::{Document, DocumentError};

use crate::lexer::{highlight_line_into, highlight_line_with_state, scan_line_state};
use crate::model::{HighlightSpan, LineState, MAX_SPANS_PER_LINE};

/// Describes a single document revision transition and affected zero-based line bounds
/// for incremental syntax state updates.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LineEditDelta {
    /// Document revision immediately before the edit.
    pub prev_revision: u64,
    /// Document revision immediately after the edit.
    pub new_revision: u64,
    /// Inclusive zero-based starting line of the mutation.
    pub start_line: usize,
    /// Inclusive zero-based post-edit end line of the mutation.
    pub affected_end_line: usize,
    /// Total document line count before the edit.
    pub old_line_count: usize,
    /// Total document line count after the edit.
    pub new_line_count: usize,
}

/// Maintains per-line multi-line lexical exit states (`InCodeFence`, `InHtmlComment`) for a
/// live [`Document`], updating incrementally from the edited line range and stopping
/// immediately once line states converge.
///
/// Tracks revision continuity (`tracked_revision`) so out-of-order concurrent edit
/// notifications automatically degrade safely to a full zero-allocation state scan without
/// ever caching stale line states.
#[derive(Debug, Default, Clone)]
pub struct DocumentHighlighter {
    synced_revision: Option<u64>,
    tracked_revision: Option<u64>,
    exit_states: Vec<LineState>,
    /// Inclusive dirty line range `(min_dirty, max_dirty)` queued by [`Self::mark_dirty`].
    dirty_range: Option<(usize, usize)>,
}

impl DocumentHighlighter {
    /// Creates an empty incremental highlighter.
    pub fn new() -> Self {
        Self::default()
    }

    /// Invalidates all cached revision tracking, forcing a clean state scan on the next sync.
    pub fn invalidate(&mut self) {
        self.synced_revision = None;
        self.tracked_revision = None;
        self.dirty_range = None;
    }

    /// Records a line-range mutation so the next [`Self::sync`] recomputes states
    /// incrementally and halts as soon as exit states converge past `delta.affected_end_line`.
    pub fn mark_dirty(&mut self, delta: LineEditDelta) {
        if delta.prev_revision == delta.new_revision {
            return;
        }
        if self.tracked_revision != Some(delta.prev_revision)
            || self.exit_states.len() != delta.old_line_count
            || delta.new_line_count == 0
        {
            self.invalidate();
            return;
        }

        let clamped_start = delta.start_line.min(delta.old_line_count);
        if !self.apply_line_count_delta(clamped_start, delta.old_line_count, delta.new_line_count) {
            self.invalidate();
            return;
        }

        let last_line = delta.new_line_count.saturating_sub(1);
        let edit_min = clamped_start.min(last_line);
        let edit_max = delta.affected_end_line.max(edit_min).min(last_line);

        self.dirty_range = Some(match self.dirty_range {
            Some((prev_min, prev_max)) => (
                prev_min.min(edit_min).min(last_line),
                prev_max.max(edit_max).min(last_line),
            ),
            None => (edit_min, edit_max),
        });
        self.tracked_revision = Some(delta.new_revision);
        self.synced_revision = None;
    }

    fn apply_line_count_delta(
        &mut self,
        clamped_start: usize,
        old_line_count: usize,
        new_line_count: usize,
    ) -> bool {
        if new_line_count > old_line_count {
            let added = new_line_count - old_line_count;
            let fill = if clamped_start > 0 {
                self.exit_states[clamped_start - 1]
            } else {
                LineState::Normal
            };
            self.exit_states.splice(
                clamped_start..clamped_start,
                std::iter::repeat_n(fill, added),
            );
            if let Some((prev_min, prev_max)) = self.dirty_range {
                let shifted_min = if prev_min >= clamped_start {
                    prev_min.saturating_add(added)
                } else {
                    prev_min
                };
                let shifted_max = if prev_max >= clamped_start {
                    prev_max.saturating_add(added)
                } else {
                    prev_max
                };
                self.dirty_range = Some((shifted_min, shifted_max));
            }
        } else if old_line_count > new_line_count {
            let removed = old_line_count - new_line_count;
            let Some(remove_end) = clamped_start.checked_add(removed) else {
                return false;
            };
            if remove_end > old_line_count {
                return false;
            }
            self.exit_states.drain(clamped_start..remove_end);
            if let Some((prev_min, prev_max)) = self.dirty_range {
                let shift_del = |pos: usize| {
                    if pos >= remove_end {
                        pos - removed
                    } else {
                        pos.min(clamped_start)
                    }
                };
                self.dirty_range = Some((shift_del(prev_min), shift_del(prev_max)));
            }
        }
        true
    }

    /// Synchronizes the cached per-line exit states with `doc`.
    ///
    /// - Returns in `O(1)` when `doc.revision()` is already synced.
    /// - Recomputes only touched lines until state convergence when `tracked_revision` matches
    ///   `doc.revision()`.
    /// - Falls back cleanly to a zero-allocation state-only pass when uninitialized or after
    ///   out-of-order concurrent edits.
    pub fn sync(&mut self, doc: &Document) {
        let rev = doc.revision();
        let line_count = doc.metrics().line_count;

        if self.synced_revision == Some(rev)
            && self.tracked_revision == Some(rev)
            && self.exit_states.len() == line_count
            && self.dirty_range.is_none()
        {
            return;
        }

        if self.tracked_revision == Some(rev)
            && self.exit_states.len() == line_count
            && let Some((min_dirty, max_dirty)) = self.dirty_range.take()
            && min_dirty < line_count
        {
            let mut state = if min_dirty == 0 {
                LineState::Normal
            } else {
                self.exit_states[min_dirty - 1]
            };
            let exit_states = &mut self.exit_states;
            doc.visit_lines_from(min_dirty, |idx, line| {
                let next_state = scan_line_state(line, state);
                let prev_state = exit_states[idx];
                exit_states[idx] = next_state;
                state = next_state;
                !(idx >= max_dirty && next_state == prev_state)
            });
            self.synced_revision = Some(rev);
            return;
        }

        // Full zero-allocation state-only scan (cold open or revision discontinuity).
        self.exit_states.clear();
        self.exit_states.reserve(line_count);
        let mut state = LineState::Normal;
        let exit_states = &mut self.exit_states;
        doc.visit_lines_from(0, |_idx, line| {
            state = scan_line_state(line, state);
            exit_states.push(state);
            true
        });
        self.dirty_range = None;
        self.tracked_revision = Some(rev);
        self.synced_revision = Some(rev);
    }

    /// Returns the cached entry [`LineState`] at the start of `line_index`.
    pub fn entry_state(&self, line_index: usize) -> LineState {
        if line_index == 0 {
            LineState::Normal
        } else {
            self.exit_states
                .get(line_index - 1)
                .copied()
                .unwrap_or(LineState::Normal)
        }
    }

    /// Highlights a single zero-based `line_index` of `doc` using its accurate multi-line state.
    ///
    /// # Errors
    /// Returns [`DocumentError::LineOutOfBounds`] when `line_index >= line_count`.
    pub fn highlight_line_at(
        &mut self,
        doc: &Document,
        line_index: usize,
    ) -> Result<Vec<HighlightSpan>, DocumentError> {
        self.sync(doc);
        let line = doc.line_text(line_index)?;
        let entry = self.entry_state(line_index);
        Ok(highlight_line_with_state(&line, entry).0)
    }

    /// Highlights only the visible viewport `[start_line .. start_line + count)` of `doc`,
    /// reusing the cached multi-line entry state for `start_line` without scanning earlier lines.
    pub fn highlight_viewport(
        &mut self,
        doc: &Document,
        start_line: usize,
        count: usize,
    ) -> Vec<Vec<HighlightSpan>> {
        self.sync(doc);
        let line_count = doc.metrics().line_count;
        if start_line >= line_count || count == 0 {
            return Vec::new();
        }
        let end_line = start_line.saturating_add(count).min(line_count);
        let mut results = Vec::with_capacity(end_line - start_line);
        let mut state = self.entry_state(start_line);

        doc.visit_lines_from(start_line, |idx, line| {
            if idx >= end_line {
                return false;
            }
            let (spans, next_state) = highlight_line_with_state(line, state);
            results.push(spans);
            state = next_state;
            true
        });
        results
    }

    /// Streams highlighted spans for `[start_line .. start_line + count)` directly into a
    /// single flat `i32` buffer using one reusable scratch buffer, aborting before exceeding
    /// `max_ints` (returns `None` on cap overflow).
    pub fn highlight_viewport_flat_bounded(
        &mut self,
        doc: &Document,
        start_line: usize,
        count: usize,
        max_ints: usize,
    ) -> Option<Vec<i32>> {
        self.sync(doc);
        let line_count = doc.metrics().line_count;
        let actual_lines = if start_line >= line_count || count == 0 {
            0
        } else {
            start_line
                .saturating_add(count)
                .min(line_count)
                .saturating_sub(start_line)
        };

        if actual_lines == 0 {
            return if max_ints >= 1 { Some(vec![0]) } else { None };
        }
        let min_needed = 1usize.checked_add(actual_lines)?;
        if min_needed > max_ints {
            return None;
        }

        let mut out = Vec::with_capacity(min_needed.saturating_add(actual_lines.saturating_mul(9)));
        out.push(i32::try_from(actual_lines).unwrap_or(i32::MAX));

        let end_line = start_line + actual_lines;
        let mut state = self.entry_state(start_line);
        let mut scratch = Vec::with_capacity(16);
        let mut exceeded = false;

        doc.visit_lines_from(start_line, |idx, line| {
            if idx >= end_line {
                return false;
            }
            scratch.clear();
            state = highlight_line_into(line, state, &mut scratch);
            let span_count = scratch.len().min(MAX_SPANS_PER_LINE);
            let added_ints = 1usize.saturating_add(span_count.saturating_mul(3));
            if out.len().saturating_add(added_ints) > max_ints {
                exceeded = true;
                return false;
            }
            out.push(i32::try_from(span_count).unwrap_or(i32::MAX));
            for span in &scratch[..span_count] {
                out.push(i32::try_from(span.start_utf16).unwrap_or(i32::MAX));
                out.push(i32::try_from(span.end_utf16).unwrap_or(i32::MAX));
                out.push(i32::try_from(span.kind as u32).unwrap_or(0));
            }
            true
        });

        if exceeded { None } else { Some(out) }
    }

    /// Highlights the visible viewport `[start_line .. start_line + count)` and encodes the
    /// result into a single compact flat `i32` buffer for JNI transfer.
    pub fn highlight_viewport_flat(
        &mut self,
        doc: &Document,
        start_line: usize,
        count: usize,
    ) -> Vec<i32> {
        self.highlight_viewport_flat_bounded(doc, start_line, count, usize::MAX)
            .unwrap_or_else(|| vec![0])
    }
}
