# Linum MD Performance, Benchmarks, and APK Size Profile

This document records verified measurements, a static cold-start main-thread audit, adversarial fuzz coverage, and APK size profiles for **Linum MD**. All Rust throughput and APK size figures in Sections 2 and 4 were captured directly from clean local builds rather than estimates.

---

## 1. Cold-Start Architecture Audit (Static Main-Thread Verification)

Target: **50–100 ms** cold start to first rendered frame on mid-range Android devices (on-device `am start -W` / Macrobenchmark capture is tracked for release validation on physical hardware; the table below verifies all main-thread startup invariants statically against source and merged release manifests).

Verified main-thread work during cold start (`LinumApplication.onCreate()` -> `MainActivity.onCreate()`):

| Startup Stage | Main-Thread Work | Verification Status |
|---|---|---|
| `Application.onCreate()` | Single bounded `<= 28 B` binary read (`LNRP` v2 `reader_prefs.bin`) + `AppCompatDelegate.setDefaultNightMode` | Verified – zero day/night flicker, cached in `LinumApplication.initialThemePreference` so `MainActivity` never re-reads disk |
| Native Rust JNI (`liblinum_jni.so`) | **Not loaded** on Workspace launch; loaded lazily on `Dispatchers.Default` only when opening a document or viewing Privacy & About | Verified – zero `dlopen` latency on start screen |
| `PackageManager.getPackageInfo` | Deferred off-main (`Dispatchers.Default`) until Settings opens | Verified – zero Binder IPC on cold launch |
| ContentProviders / Startup SDKs | Zero third-party analytics, Firebase, Crashlytics, WorkManager, or Room/SQLite initializers (only standard AndroidX `InitializationProvider` for `EmojiCompat` / `ProcessLifecycle` / `ProfileInstaller`) | Verified in merged release manifest |
| `WebView` / Chromium Engine | **Absent** (100% native `RecyclerView` + `StaticLayout` + `Canvas` + Android `PdfDocument`) | Verified – zero `WebView` imports anywhere |
| Workspace index & recovery scan | Executed off-main via `Dispatchers.IO` (`WorkspaceController.refresh()`) | Verified – first frame paints immediately |
| Direct `ACTION_VIEW` open | Joins `prefsLoadJob` (`28 B` read) before first `submitBlocks` so persisted zoom, font, and column width apply without a second layout pass | Verified – zero style flash |

---

## 2. Rust Engine Release Throughput Benchmarks

Measured under the workspace release profile (`opt-level = "s"`, `lto = "fat"`, `codegen-units = 1`, `panic = "unwind"`, Rust `1.100.1`, x86_64 host).

Reproduce locally:

```bash
cd rust
cargo test --workspace --release --locked -- --ignored --nocapture
```

### 2.1. 1 MiB Realistic Markdown Document (`linum-core` + `linum-parser`)

Workload: **1,048,894 bytes** (`1.00 MiB`), **51,987 lines**, **21,406 parsed `RenderBlock`s** (headings, Cyrillic/emoji prose, inline spans, blockquotes, tasklists, fenced Rust code blocks, and GFM tables).

| Operation | Measured Time | Throughput / Output |
|---|---|---|
| `Document::from_text` (`Rope` open) | **5.56 ms** | ~188.6 MiB/s |
| `parse_blocks` (CommonMark + GFM full parse) | **96.22 ms** | ~10.9 MiB/s (21,406 blocks) |
| `encode_blocks` (`LNMB` v1 binary serialization) | **8.96 ms** | 1,501,490 wire bytes (~167.6 MiB/s) |
| `decode_blocks` (`LNMB` v1 validated decode) | **21.90 ms** | 21,406 blocks lossless round-trip |
| `search_document` (case-insensitive Unicode KMP) | **86.22 ms** | 3,058 matches (`O(n + m)`, ReDoS-immune) |

### 2.2. 10,000-Line Incremental Syntax Highlighter (`linum-highlight`)

Workload: **10,000 lines** mixed headings, bold/code inline spans, emoji, tasklists, and links; viewport batch size = **60 visible lines** (`1,330` flat `IntArray` elements).

| Operation | Measured Time | 120 fps Frame Budget (`8.33 ms`) |
|---|---|---|
| Initial full state sync (10,000 lines) | **2.30 ms** | 27.6% of 1 frame (runs off-main) |
| Viewport highlight (60 visible lines) | **0.114 ms** (`114 us`) | **1.4%** of 1 frame |
| Mid-document edit + dirty re-sync + 60-line viewport highlight | **0.216 ms** (`216 us`) | **2.6%** of 1 frame |

---

## 3. Adversarial, Fuzz, and Stress Verification

Run automatically on every CI and local verification pass (`cargo test --workspace --locked`):

- **`linum-parser/tests/adversarial_stress.rs`**
  - Deterministic PRNG fuzzing across **2,000 generated Markdown documents** combining CommonMark + GFM syntax, Cyrillic, CJK, combining marks, surrogate-pair emoji (`🌿`, `👨‍👩‍👧‍👦`), CRLF, `\u{2028}`, and control bytes – asserting monotonic line anchors, valid UTF-16 char boundaries (never splitting surrogate pairs), table cell limits, and lossless `LNMB` v1 encode/decode round-trips.
  - Binary decoder fuzzing across **2,500+ truncated, bit-flipped, random, and OOM-length-prefix payloads** – guaranteeing panic-freedom and bounded allocation.
  - Pathological inputs: 500-deep nested blockquotes (`u8::MAX` saturation), 200-deep nested lists, 25,000 repeated unmatched emphasis tokens (`*a `), 40,000 bracket tokens (`[` / `](`), 10,000 consecutive backticks, an oversized `200 x 600` (120,000-cell) GFM table capped safely at `MAX_DECODE_TABLE_CELLS`, and a **2 MiB** realistic document full-equality round-trip.
- **`linum-highlight/tests/adversarial_stress.rs`**
  - Deterministic fuzzing across **1,500 random lines x 4 block states** proving exact equivalence between `scan_line_state` and `highlight_line_with_state` and valid UTF-16 span boundaries.
  - **120 multi-edit randomized trials** (12 edits each with batched dirty deltas) proving byte-for-byte viewport equivalence between incremental `DocumentHighlighter` and a clean full re-sync.
  - 50,000-character pathological single-line highlight and 10,000-line mid-file fence insertion stress tests.

---

## 4. APK Size Profile (Debug vs Release R8)

Measured directly from Gradle outputs (`./gradlew assembleDebug bundleRelease --no-daemon` and `./gradlew assembleRelease -Plinum.splits.abi=true --no-daemon`, AGP `9.1.1`, R8 `isMinifyEnabled = true`, `isShrinkResources = true`, Rust `1.100.1` `opt-level = "s"` + `lto = "fat"` + stripped symbols).

### 4.1. Total APK & AAB Footprint

| Artifact | Total Size | Target (`3–6 MB` per ABI) | `INTERNET` Permission |
|---|---|---|---|
| `app-debug.apk` (universal, 3 ABIs) | **13,585,702 B** (`12.96 MiB`) | Dev build (unminified) | **Absent (`False`)** |
| `app-universal-release-unsigned.apk` (all 3 ABIs) | **4,718,520 B** (`4.50 MiB`) | **Met even universally** | **Absent (`False`)** |
| `app-arm64-v8a-release-unsigned.apk` (`-Plinum.splits.abi=true`) | **2,808,995 B** (`2.68 MiB`) | **Below 3 MiB** | **Absent (`False`)** |
| `app-armeabi-v7a-release-unsigned.apk` (`-Plinum.splits.abi=true`) | **2,399,245 B** (`2.29 MiB`) | **Below 3 MiB** | **Absent (`False`)** |
| `app-x86_64-release-unsigned.apk` (`-Plinum.splits.abi=true`) | **2,899,744 B** (`2.77 MiB`) | **Below 3 MiB** | **Absent (`False`)** |
| `app-release.aab` (Google Play App Bundle, all 3 ABIs) | **5,122,281 B** (`4.88 MiB`) | **Play Store dynamic ABI delivery** | **Absent (`False`)** |

### 4.2. Component Breakdown (Release Universal APK – `4.50 MiB`)

| APK Component | Uncompressed | Compressed in APK | Share of Release APK |
|---|---:|---:|---:|
| `classes.dex` (R8 minified) | 1,342,924 B (`1.28 MiB`) | 671,596 B (`656 KiB`) | 14.2% |
| `resources.arsc` (shrunk) | 662,724 B (`647 KiB`) | 662,724 B (`647 KiB`) | 14.0% |
| `res/` (vector drawables, layouts) | 480,186 B (`469 KiB`) | 242,022 B (`236 KiB`) | 5.1% |
| `lib/arm64-v8a/liblinum_jni.so` | 1,105,416 B (`1.05 MiB`) | 1,105,416 B (`1.05 MiB`) | 23.4% |
| `lib/armeabi-v7a/liblinum_jni.so` | 695,664 B (`679 KiB`) | 695,664 B (`679 KiB`) | 14.7% |
| `lib/x86_64/liblinum_jni.so` | 1,196,168 B (`1.14 MiB`) | 1,196,168 B (`1.14 MiB`) | 25.4% |
| Manifest, metadata, ZIP directory | 84,600 B (`83 KiB`) | 25,005 B (`24 KiB`) + ZIP overhead | 3.2% |

Note: Native `.so` libraries are packaged uncompressed and page-aligned inside the APK (`extractNativeLibs = false` behavior on Android 6+) so Android maps `liblinum_jni.so` directly from the APK via `mmap` without copying files to internal storage on install.

---

## 5. Native PDF Export Overhead

Native PDF export (`MarkdownPdfExporter` in `:feature:reader`) uses Android's built-in `android.graphics.pdf.PdfDocument` (Skia vector PDF backend) directly over Rust `RenderBlock`s:

- **Additional APK dependency weight:** **0 B** (zero third-party PDF or WebView libraries).
- **Canvas & scale guarantees:** Always renders pure `#FFFFFF` paper with `#000000` ink on ISO A4 (`595 x 842 pt`) at invariant `100%` print typography regardless of Dark mode or on-screen pinch-to-zoom.
- **Memory discipline:** Renders off-main (`Dispatchers.Default`) into a private cache file and streams into the SAF target descriptor in `64 KiB` chunks (`SafDocumentStorage.writeSafFile`) so large exports never allocate duplicate whole-file byte arrays on the JVM heap.
