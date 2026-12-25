# Linum MD Engineering Roadmap

Linum MD is built incrementally to production standards – no throwaway prototypes – progressing through verifiable engineering milestones.

## Stage 0 – Engineering Foundation
- [x] Multi-module Android architecture (`app`, `core:*`, `feature:*`, `build-logic`).
- [x] Multi-crate Rust workspace (`linum-core`, `linum-parser`, `linum-highlight`, `linum-jni`) with strict Clippy lints and `cargo-deny` auditing.
- [x] Automated native `.so` cross-compilation via `cargo-ndk` integrated into Gradle.
- [x] *Linum* Design System (*Noble Sage Linen* / *Deep Pine* app chrome + strict white/black document canvas).
- [x] Repository governance, GPL-3.0 licensing, ADRs, and GitHub Actions CI enforcing zero `INTERNET` permission.

## Stage 1 – Document Engine and Local File Layer
- [x] Full `DocumentStore` in `linum-core` backed by `ropey`: lifecycle management, incremental UTF-8/UTF-16 edits, bounded Undo/Redo, and linear-time Unicode search.
- [x] Single-pass, event-driven CommonMark + GFM parser in `linum-parser` (headings, paragraphs, lists, tasklists, blockquotes, tables, fenced code, inline styles, links) with compact `LNMB` v1 binary serialization.
- [x] Incremental Markdown syntax tokenizer in `linum-highlight` (flat UTF-16 span arrays for visible lines).
- [x] `core:storage` layer: frictionless Android SAF file opening without forced vaults, recent files, pinned folders, atomic saves, and local crash-recovery journal (wired into `feature:workspace`).

## Stage 2 – High-Speed Reading Mode
- [x] Virtualized `RecyclerView` block renderer in `feature:reader` powered by `StaticLayout` custom Canvas views (headings, paragraphs, inline styles, safe links, blockquotes, lists/tasklists, code blocks, thematic breaks, and GFM tables).
- [x] Smooth two-finger pinch-to-zoom with hardware gesture preview and `ScrollAnchor`-preserving typographic reflow.
- [x] Table of Contents (TOC) drawer, fast in-document search navigation, interactive task checkboxes, and one-tap code-block copy.

## Stage 3 – Editing Mode and Instant Mode Switching
- [x] Lightweight viewport-only Markdown editor in `feature:editor` with live syntax highlighting from Rust and pinch-to-zoom.
- [x] Instant **Reading <-> Editing** switching preserving exact `ScrollAnchor` with a `130 ms` transition.
- [x] Compact quick-formatting bar above the keyboard (heading, bold, italic, list, checkbox, link, Undo/Redo).

## Stage 4 – Workspace, Polish, and Release
- [x] Minimalist `feature:workspace` start screen (recent files, pinned folders, 1-tap new `.md` document) and clean `feature:settings`.
- [x] Cold-start benchmarks, Rust parser fuzzing against large and adversarial Markdown files, PDF export support, and APK size profiling.
- [x] Final `README.md`, F-Droid / Fastlane store metadata, and reproducible release builds for GitHub Releases / F-Droid / Google Play.
