# Changelog

All notable changes to **Linum MD** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Minimalist native Settings screen (`:feature:settings`: `SettingsHostView`, `SettingsZoomStepper`, `SettingsThemePalette`) and unified crash-safe preferences persistence (`AppPreferences`, `LNRP` v2 backwards-compatible with `LNRP` v1 in `ReaderPreferencesStore`) supporting flicker-free cold-start theme selection (`System` / `Light` / `Dark` while preserving pure white/black document canvas), discrete 5% text-scale controls synchronized with pinch-to-zoom, Reading font (`Sans` / `Serif` / `Monospace`), Editing font (`Standard` / `Monospace`), editorial column width (`560 dp` / `680 dp` / `860 dp` / `Full`), live typography preview card, and Privacy & About summary.
- Compact Linum chrome quick-formatting bar above the keyboard (`:feature:editor`: `EditorFormatBarView`, `MarkdownQuickFormat`, `EditorTextDiff`) with pinned Rust-backed Undo/Redo (`session.undo()` / `session.redo()` with surrogate-safe minimal diff updates), Heading/Bold/Italic/List/Checkbox/Link/Code/Blockquote actions, IME status-footer space reclamation, and hardware keyboard shortcuts (`Ctrl+Z/Y/B/I/K`), completing Stage 3.
- Instant **Reading <-> Editing** switching (`ModeSwitchPlanner`, `SurfaceCrossFadeController`, overlapping `documentSurfaceContainer`) with revision-cached zero-reparse Reader reuse (`< 1 ms`), deferred zero-flash reveal after dirty off-main parsing, interruptible `130 ms` `FastOutSlowInInterpolator` cross-fade respecting system motion settings, and exact bidirectional `ScrollAnchor` + nearby-caret preservation.
- Lightweight viewport-only Markdown editor (`:feature:editor`: `EditorHostView`, `EditorLineIndex`, `EditorViewportPlanner`, `EditorScrollMath`, `EditorTokenSpan`, `EditorTypography`) with off-main incremental Rust syntax highlighting strictly for visible lines, non-metric appearance spans, plain-text paste hygiene, smooth two-finger pinch-to-zoom (`PinchZoomStateMachine` shared in `:core:model`), and WCAG AA+ botanical syntax tokens (`:core:designsystem`), wired into `MainActivity`.
- Table of Contents (`ReaderTocSheet`) with active-section highlighting, Rust-backed in-document search bar (`ReaderSearchBarView`, `ReaderSearchNavigator`) with visible-block highlights, interactive GFM task checkboxes (`MarkdownTaskToggle`) applying 1-char incremental Rust edits, and one-tap code-block copy with checkmark feedback in `:feature:reader` and `app`.
- Smooth two-finger pinch-to-zoom in `:feature:reader` (`PinchZoomStateMachine`, hardware `scaleX`/`scaleY` gesture preview, focal `ScrollAnchor`-preserving `OnPreDrawListener` typographic reflow, floating `115%` badge with 1-tap `100%` reset and `900 ms` auto-hide) plus crash-safe atomic zoom persistence (`ReaderPreferencesStore`, `LNRP` v1) in `:core:storage`.
- Virtualized `RecyclerView` Markdown reader (`:feature:reader`) powered by custom `StaticLayout` Canvas views (`StaticTextBlockView`, `CodeBlockView`, `TableBlockView`, `ThematicBreakView`), `SafeLinkPolicy` scheme allowlisting, editorial `680 dp` typography, and `ScrollAnchor` capture/restore wired into `MainActivity`.
- Local SAF storage layer (`:core:storage`) and friendly Workspace UI (`:feature:workspace`, `app`) with zero forced vaults: folder browser with subfolder navigation, folder history & pinning, recent documents, new `.md` document dialog, atomic SAF saves backed by `LNRJ` crash-recovery journal (`filesDir/recovery/`), and `LNWI` workspace index persistence.
- Incremental Markdown + GFM syntax tokenizer (`linum-highlight`) with multi-line fenced code block and HTML comment state tracking, `O(1)` convergence updates, batched viewport JNI highlighting (`nativeHighlightViewport`), and Kotlin `MarkdownTokenKind` / `FlatSpanDecoder`.
- Single-pass, event-driven CommonMark + GFM parser (`linum-parser`) with inline UTF-16 styles, nested lists/tasklists, blockquotes, fenced code languages, structured tables, TOC extraction, and `LNMB` v1 flat binary JNI wire codec + Kotlin decoder.
- Thread-safe `DocumentStore`, bounded Undo/Redo history with word coalescing, linear-time Unicode KMP search (`O(n + m)`), and `NativeDocumentSession` JNI bridge (`linum-core`, `linum-jni`, `:core:model`, `:core:native-bridge`).
- Enterprise multi-module Android workspace (`app`, `core:*`, `feature:*`, `build-logic`) targeting Gradle 9.3.1 & AGP 9.1.1.
- Rust multi-crate Cargo workspace (`linum-core`, `linum-parser`, `linum-highlight`, `linum-jni`) with strict Clippy lints, `cargo-deny` policy, and `cargo-ndk` Gradle integration.
- Linum Design System tokens (Day *Noble Sage Linen* and Night *Deep Pine* chrome + strict standard white/black document canvas).
- Architecture Decision Records (ADRs), design system specification, engineering roadmap, repository governance, and GitHub Actions CI pipeline.
