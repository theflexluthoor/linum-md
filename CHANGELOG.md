# Changelog

All notable changes to **Linum MD** will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.1.0] – 2026-12-27

### Added

- Support for `\(...\)` inline and `\[...\]` display LaTeX math delimiters in `linum-parser` (linear-time, code/comment/link-safe pre-pass preserving exact line anchors) and `linum-highlight` (including multi-line `LineState::InBracketMathBlock`).
- Additional LaTeX math syntax across `linum-math`, `BinaryRenderBlockDecoder`, Skia Canvas, and vector A4 PDF export: `\dddot` triple derivative dots, `\cancel` diagonal cancellation slashes, `equation` / `equation*` environments, `\label` handling, and `\tag` / `\tag*` flush-right equation numbering.
- Long-press copy of raw LaTeX source on display math blocks (`MathBlockView`) with haptic feedback and TalkBack long-click action support.

### Fixed

- Rendered mathematical primes (`'`, `''`, `'''`, `\prime`, `y^{\prime\prime}`, `y'^2`, `\mathbf{y'}`) as crisp, full-scale TeX-style vector wedges (`MathBox.PrimeBox`) independent of system font glyph metrics, leaving plain-text quotes and `\text{'...'}` completely untouched.
- Fixed inline code background tint stretching across `StaticLayout`'s `1.55x` inter-line leading by drawing tight rounded pills aligned to font glyph metrics (`InlineCodeBackgroundPainter`) across Reader blocks, table cells, and vector A4 PDF exports.
- Fixed tall stretched parentheses (`\left(\frac{...}{...}\right)`) colliding with preceding italic letters such as `f(` by keeping quadratic Bezier arcs strictly inside delimiter bounds, adding TeX-style italic overhang clearance before delimiters, and adding compact operator spacing inside fractions.

## [1.0.0] – 2026-12-26

### Added

- Native offline LaTeX math rendering (`$...$` inline and `$$...$$` display equations) across the full stack: pure-Rust zero-dependency `linum-math` parser/AST binary codec (`#![forbid(unsafe_code)]`), `linum-parser` `LNMB` v2 math block & inline support, `linum-highlight` incremental multiline/inline LaTeX tokenization, `:core:native-bridge` v2 decoder, `:feature:editor` botanical math syntax styling, and `:feature:reader` native Skia vector Canvas + `InlineMathSpan` + A4 vector PDF math layout (`MathLayoutEngine`, `MathCanvasPainter`, `MathBlockView`).
- Minimalist voluntary Support screen (`:feature:settings`: `SupportHostView`, `SupportUrlFormatter`; `:core:designsystem`: `ic_linum_info`; `app`: `BuildConfig.SUPPORT_URL` configured via `linum.supportUrl` in `gradle.properties`) reachable from the circle-`i` toolbar button beside Settings with equal-width Open (`Intent.ACTION_VIEW`, zero `INTERNET` permission) and Copy actions.
- Dedicated offline Privacy Policy ([PRIVACY.md](PRIVACY.md)) and voluntary author support section in [README.md](README.md).

### Changed

- Replaced middle-dot (`·`) text separators in Settings column-width labels and About metadata with crisp vertical pipes (`|`).

## [0.1.0] – 2026-12-25

### Added

- Reproducible release pipeline (`gradle.properties` single-source release versioning, `app/build.gradle.kts` with `dependenciesInfo` and `vcsInfo` disabled for F-Droid, opt-in per-ABI APK splitting via `-Plinum.splits.abi=true`, fail-closed atomic env/`keystore.properties` v2/v3 signing, deterministic archive metadata; pinned Rust `1.100.1` toolchain with canonical `--remap-path-prefix` normalization in `LinumRustAndroidConventionPlugin`; `:core:native-bridge` consumer ProGuard rules; hardened `.github/workflows/release.yml` with least-privilege publishing and `SHA256SUMS.txt`; EN/RU F-Droid Fastlane metadata; `docs/RELEASING.md`) and final enterprise `README.md`, completing Stage 4.
- Strictly offline native A4 PDF export (`:feature:reader`: `MarkdownPdfExporter`, `MarkdownPdfLayoutMath`, `MarkdownPdfLayoutMathTest`; `:core:designsystem`: `ic_linum_pdf`, `ic_linum_more`; `:core:storage`: streaming `SafDocumentStorage.writeSafFile`; `app` document overflow menu + SAF `CreateDocument("application/pdf")`) rendering vector PDF pages directly from Rust `RenderBlock`s on strict `#FFFFFF`/`#000000` paper at invariant `100%` print typography with orphan-heading protection, line-safe pagination, and repeating GFM table headers.
- Deterministic adversarial, fuzz, binary-codec, and multi-megabyte stress suites (`rust/crates/linum-parser/tests/adversarial_stress.rs`, `rust/crates/linum-highlight/tests/adversarial_stress.rs`) plus static cold-start main-thread audit, Rust release throughput benchmarks, and Debug/Release APK size profile (`4.50 MiB` universal / `2.68 MiB` single-ABI `arm64-v8a`) documented in `docs/PERFORMANCE.md`.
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
