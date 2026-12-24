# ADR-0001: Rust Document Core and Native Android Views (Zero WebView)

- **Status:** Accepted
- **Date:** 2026-12-25

## Context

Many Android Markdown applications suffer from slow cold starts, heavy memory overhead, typing/scroll jank on large files, and unsafe HTML rendering inside WebView. Linum MD aims for instant launch, minimal binary footprint, memory safety on untrusted `.md` files, and long-term maintainability.

## Decision

1. Place all compute-intensive document logic (`Rope` text storage, CommonMark + GFM parsing, syntax highlighting, linear-time search, Undo/Redo history) in a multi-crate Rust workspace (`rust/`).
2. Build the Android presentation layer in Kotlin using native **Android Views** (`RecyclerView`, `StaticLayout`, custom `Canvas` + `InputConnection`) – with **zero WebView** and zero heavy UI frameworks.
3. Connect Kotlin and Rust through a thin, panic-safe JNI boundary (`linum-jni` using `jni 0.22`) that exchanges incremental edit deltas and flat primitive arrays (`IntArray` / `LongArray`) in UTF-16 coordinates strictly for the visible viewport.

## Consequences

- **Benefits:** ~50–100 ms cold start, small per-ABI APK, no GC pauses on multi-megabyte files, zero XSS/HTML injection surface, and fast host-side `cargo test` + fuzzing of the entire document engine without an emulator.
- **Trade-offs:** Requires maintaining `cargo-ndk` integration in Gradle (automated via `build-logic` convention plugins) and implementing native layout rendering for structured Markdown blocks such as tables and fenced code blocks.
