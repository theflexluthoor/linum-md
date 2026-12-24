# Contributing to Linum MD

Thank you for your interest in contributing to **Linum MD**. We hold the codebase to strict engineering, performance, and security standards.

## Prerequisites

- **Rust** stable toolchain (automatically selected via `rust/rust-toolchain.toml`) + `rustfmt` + `clippy`
- **Android Rust targets**: `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`
- **`cargo-ndk`** (`cargo install cargo-ndk`)
- **JDK 17+** (Temurin 17 or Android Studio JBR)
- **Android SDK** (Platform 35, Build Tools 36.0.0) & **Android NDK**

## Verification Before Opening a PR

Run both Rust and Android quality gates locally:

```bash
# 1. Rust core quality gates (runs on host in seconds, no emulator required)
cd rust
cargo fmt --all --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
cargo deny --locked check
```

```bash
# 2. Android quality gates (automatically compiles native .so via cargo-ndk)
./gradlew spotlessCheck :core:model:test testDebugUnitTest lintDebug assembleDebug
```

For fast local iteration on a single ABI (e.g., an ARM64 device):

```bash
./gradlew assembleDebug -Plinum.rust.targets=arm64-v8a
```

## Architectural Rules

1. **Zero `INTERNET` permission** in `AndroidManifest.xml`.
2. **Zero `WebView`** in any module.
3. **Pure Rust core crates** (`linum-core`, `linum-parser`, `linum-highlight`) enforce `#![forbid(unsafe_code)]`, deny `unwrap()`/`expect()` in production code, and carry unit tests for all non-trivial logic.
4. **JNI boundary** (`linum-jni`) transfers incremental deltas and flat primitive arrays (`IntArray` / `LongArray`) rather than per-token JVM objects, and catches all panics/errors safely without aborting the process.
5. **Unidirectional module dependencies**: `app` -> `feature:*` -> `core:*`. Feature modules must not depend on one another.

## Commit Style

We follow [Conventional Commits](https://www.conventionalcommits.org/) with a **single-word scope** inside parentheses (no comma-separated or multi-word scopes – split unrelated changes into separate commits instead):

- `feat(reader): add smooth pinch-to-zoom typography reflow`
- `fix(core): preserve UTF-16 anchor on multi-byte line delete`
- `perf(jni): reuse flat span buffer across viewport queries`
- `chore(ci): pin cargo-ndk version`
- `docs(adr): document atomic save recovery journal`
