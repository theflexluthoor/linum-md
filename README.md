# Linum MD

[![CI](https://github.com/theflexluthoor/linum-md/actions/workflows/ci.yml/badge.svg)](https://github.com/theflexluthoor/linum-md/actions/workflows/ci.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/License-GPL--3.0--or--later-475D43.svg)](LICENSE)
[![Android API 26+](https://img.shields.io/badge/Android-API%2026%2B-475D43.svg)](gradle/libs.versions.toml)
[![Offline First](https://img.shields.io/badge/Network-Zero%20INTERNET%20Permission-475D43.svg)](app/src/main/AndroidManifest.xml)

**Linum MD** is a fast, calm, strictly offline local Markdown reader and editor for Android, built on a memory-safe **Rust** document engine and **100% native Android Views** (`RecyclerView`, `StaticLayout`, `Canvas`, and `PdfDocument`) – with zero `WebView`, zero telemetry, and zero `INTERNET` permission.

Named after *linum* (flax / linen), the application pairs serene botanical chrome (*Noble Sage Linen* in Light mode and *Deep Pine* in Dark mode) with a strict high-contrast document canvas (`#FFFFFF` / `#000000` in daylight and true `#000000` / `#FFFFFF` at night) for distraction-free reading and exact PDF fidelity.

---

## Key Features

- **Separated Reading & Editing Modes (Instant `130 ms` Switch):** Read documents safely without accidental edits on touchscreens, then tap the mode pill to cross-fade directly to the exact same source line (`ScrollAnchor`) without re-reading storage or re-parsing unchanged documents.
- **Smooth Two-Finger Pinch-to-Zoom (`70%–220%`):** Hardware-scaled gesture preview at up to 120 fps followed by crisp typographic reflow anchored to the focal line, a floating percentage badge with 1-tap `100%` reset, and persistent zoom that never alters saved files or PDF exports.
- **Frictionless Local Files & Folders (Zero Forced Vaults):** Open any `.md` / `.markdown` file from a file manager or messenger, browse and pin any local folder via Android SAF, create new documents in one tap, and rely on atomic saves backed by a local `LNRJ` crash-recovery journal.
- **High-Speed Native Reading Mode:** Virtualized `RecyclerView` renderer for CommonMark + GFM (headings `H1–H6`, paragraphs, inline styles, safe scheme-allowlisted links, blockquotes, nested lists, interactive task checkboxes, fenced code blocks with 1-tap copy, thematic breaks, and GFM tables), plus a Table of Contents sheet and fast Rust Unicode search.
- **Native Offline LaTeX Math (`$...$`, `$$...$$`, `\(...\)` & `\[...\]`):** Pure-Rust, zero-dependency LaTeX parser (`linum-math`) and native Skia vector renderer supporting fractions, roots, scripts, vector derivative primes, large operators (`\sum`, `\int`, `\lim`, `\operatorname*`), matrices/cases/aligned/equation environments, `\tag` numbering, `\cancel`, Greek letters, accents (including `\dddot`), and math fonts – plus long-press copy of raw LaTeX, rendered crisply on both screen and exported A4 PDFs with zero `WebView`.
- **Viewport-Only Markdown Editor:** Live incremental syntax highlighting computed strictly for visible lines in Rust (`linum-highlight`, including inline and multi-line `$$...$$` math), a compact quick-formatting bar above the keyboard (Heading, Bold, Italic, List, Checkbox, Link, Code, Quote, and Rust-backed Undo/Redo), plain-text paste hygiene, and hardware keyboard shortcuts (`Ctrl+Z/Y/B/I/K`).
- **Strictly Offline Native A4 PDF Export:** Renders vector PDF pages directly from Rust `RenderBlock`s via Android's built-in `PdfDocument` on pure `#FFFFFF` / `#000000` paper at invariant `100%` print typography – with vector LaTeX equations, orphan-heading protection, line-safe pagination, wrapped code blocks, and repeating GFM table headers.
- **Minimalist Settings & Flicker-Free Cold-Start Theme:** System / Light / Dark chrome theme applied synchronously from a `28 B` atomic `LNRP` v2 preferences store before the first frame, discrete `5%` zoom controls, Reading font (`Sans` / `Serif` / `Monospace`), Editing font (`Standard` / `Monospace`), and editorial column width (`560 dp` / `680 dp` / `860 dp` / `Full`).

---

## Performance & Footprint

Measured directly from clean release builds (`docs/PERFORMANCE.md`):

| Metric | Measured Result |
|---|---|
| Release APK (universal, 3 ABIs) | **4.68 MiB** (`4,905,111 B`) |
| Release APK (single ABI – `arm64-v8a`) | **2.76 MiB** (`armeabi-v7a`: **2.35 MiB**, `x86_64`: **2.85 MiB**) |
| Release AAB (Google Play Bundle) | **5.10 MiB** (`5,350,269 B`) |
| 1 MiB Markdown open into Rust `Rope` | **5.56 ms** (~188.6 MiB/s) |
| 1 MiB full CommonMark + GFM parse (21,406 blocks) | **96.22 ms** (`LNMB` binary encode: **8.96 ms**) |
| 60-line viewport highlight (10,000-line doc) | **0.114 ms** (`0.216 ms` with live mid-file edit) |
| Network permissions & `WebView` usage | **Zero** (verified fail-closed in CI) |

---

## Architecture

Linum MD uses a strictly layered multi-module Android workspace paired with a multi-crate Rust workspace:

- **Rust Core (`rust/crates/`):**
  - `linum-core` – `Rope` text buffer (`ropey`), UTF-8/UTF-16 indexing, bounded Undo/Redo with word coalescing, and linear-time Unicode KMP search (`#![forbid(unsafe_code)]`).
  - `linum-math` – zero-dependency LaTeX math parser, symbol tables, and bounded binary AST codec (`#![forbid(unsafe_code)]`).
  - `linum-parser` – single-pass CommonMark + GFM + LaTeX math parser (`pulldown-cmark`) and validated `LNMB` v2 binary wire codec (`#![forbid(unsafe_code)]`).
  - `linum-highlight` – incremental block-state and inline Markdown/LaTeX tokenizer emitting flat UTF-16 span arrays (`#![forbid(unsafe_code)]`).
  - `linum-jni` – thin, panic-isolated `jni 0.22` bridge exporting `liblinum_jni.so`.
- **Android Modules:**
  - `core:model`, `core:designsystem`, `core:native-bridge`, `core:storage`
  - `feature:workspace`, `feature:reader`, `feature:editor`, `feature:settings`
  - `app` (root shell wiring) and `build-logic` (Gradle convention plugins & `cargo-ndk` integration)

### Documentation & ADRs

- [Architecture Overview](docs/ARCHITECTURE.md)
- [Linum Design System](docs/DESIGN_SYSTEM.md)
- [Performance, Benchmarks & APK Profile](docs/PERFORMANCE.md)
- [Engineering Roadmap](docs/ROADMAP.md)
- [Reproducible Release Guide](docs/RELEASING.md)
- Architecture Decision Records:
  - [ADR-0001: Rust Core and Native Views](docs/adr/0001-rust-core-and-native-views.md)
  - [ADR-0002: Separated Read/Edit Modes and Pinch-to-Zoom](docs/adr/0002-separated-read-edit-modes-and-pinch-zoom.md)
  - [ADR-0003: Offline-First SAF and Atomic Storage](docs/adr/0003-offline-first-saf-and-atomic-storage.md)

---

## Building from Source

### Prerequisites

- **Rust** stable toolchain (`rust/rust-toolchain.toml`) with targets `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`
- **`cargo-ndk`** (`cargo install cargo-ndk`) and optionally **`cargo-deny`** (`cargo install cargo-deny`)
- **JDK 17+** (Temurin 17 or Android Studio JBR)
- **Android SDK** (`compileSdk 35`, `buildTools 36.0.0`) and **Android NDK `30.0.16248370`**

### Rust Core Quality Gates

```bash
cd rust
cargo fmt --all --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
cargo deny --locked check
```

### Android Build & Verification

```bash
# Full formatting, unit tests, Android Lint, and Debug APK
./gradlew spotlessCheck :core:model:test testDebugUnitTest lintDebug assembleDebug

# Fast local single-ABI build for an ARM64 device
./gradlew assembleDebug -Plinum.rust.targets=arm64-v8a

# Reproducible universal Release APK (~4.68 MiB)
./gradlew assembleRelease

# Reproducible per-ABI + universal Release APKs (2.35–2.85 MiB per ABI)
./gradlew assembleRelease -Plinum.splits.abi=true

# Google Play Android App Bundle (AAB)
./gradlew bundleRelease
```

See [docs/RELEASING.md](docs/RELEASING.md) for signing environment variables, GitHub Releases automation, and F-Droid build metadata (`fastlane/metadata/android/`).

---

## Security, Privacy & Contributing

- **Strictly offline:** `android.permission.INTERNET` is explicitly removed in `app/src/main/AndroidManifest.xml` (`tools:node="remove"`), `allowBackup="false"` is enforced, and CI fails closed if any dependency attempts to add network access.
- **Privacy policy:** See [PRIVACY.md](PRIVACY.md).
- **Security policy:** See [SECURITY.md](SECURITY.md) for vulnerability reporting and security guarantees.
- **Contributing:** See [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
- **Changelog & Licenses:** See [CHANGELOG.md](CHANGELOG.md) and [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

## Support the Author

Linum MD is completely free and open-source – with no ads, subscriptions, or paywalls. If you enjoy using the app and would like to support its author, you can leave a voluntary contribution here:

- **YooMoney (Russia only – Russian domestic banks and SBP):** <https://yoomoney.ru/to/4100119720318562>

> Support is strictly voluntary and available **from Russia only** via Russian domestic banks and SBP.

## License

Copyright (c) Linum MD Contributors.
Licensed under the **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** – see [LICENSE](LICENSE) for full terms.
