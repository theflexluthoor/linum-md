# ADR-0002: Separated Read / Edit Modes and Smooth Pinch-to-Zoom

- **Status:** Accepted
- **Date:** 2026-12-25

## Context

On compact mobile screens, live WYSIWYG editing directly over formatted prose frequently triggers accidental taps, unwanted soft-keyboard popups, and unintended edits while reading. Conversely, editors with separated read and edit screens often feel sluggish when toggling modes and lose the reader's scroll position.

## Decision

1. Separate interaction into two explicit modes – **Reading** (strictly read-only with clean book typography) and **Editing** (plain Markdown source with subtle syntax highlighting).
2. Keep each open document in a single shared Rust `DocumentStore` instance so switching modes never re-reads the file from storage and hands off an exact `ScrollAnchor` (source line index and fractional progress).
3. Support smooth two-finger pinch-to-zoom in both modes using a hardware scale preview during the active gesture followed by a clean typographic reflow on release while anchoring the visible line.

## Consequences

- **Benefits:** Zero accidental edits during reading, instant mode transitions (~130 ms visual cross-fade without reload delay), comfortable one-handed reading, and intuitive gesture zoom.
- **Trade-offs:** The Markdown parser (`linum-parser`) must maintain exact source line range mappings on every emitted render block so Reading and Editing anchors always align accurately.
