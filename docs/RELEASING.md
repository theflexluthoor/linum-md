# Releasing Linum MD

This document defines the reproducible release build pipeline for **GitHub Releases**, **F-Droid**, and **Google Play**.

---

## 1. Reproducibility Guarantees

Linum MD is configured for clean, verifiable, reproducible builds across matching **Linux x86_64** build environments (such as GitHub Actions `ubuntu-24.04` runners and F-Droid Debian buildservers):

- **Authoritative version source:** `linum.versionName` and `linum.versionCode` live in `gradle.properties` as the single source of truth; `.github/workflows/release.yml` verifies that pushed git tags match `v${linum.versionName}` so GitHub Releases, F-Droid builds, and `fastlane/metadata/android/*/changelogs/<versionCode>.txt` always share identical version metadata.
- **Pinned toolchains:** Exact Rust toolchain `1.100.1` (`rust/rust-toolchain.toml`, `ci.yml`, `release.yml`), locked Cargo dependencies (`rust/Cargo.lock`, enforced via `--locked`), Gradle Wrapper `9.3.1`, Android SDK `35`, Build Tools `36.0.0`, and Android NDK `30.0.16248370` (`gradle/libs.versions.toml`).
- **Normalized native paths:** Release Rust builds append `--remap-path-prefix` for canonical workspace and Cargo paths inside `LinumRustAndroidConventionPlugin` so Linux build hosts at different directory paths produce identical stripped `.so` binaries. (Note: Windows-built `.so` binaries embed backslash path separators and do not match Linux `.so` binaries bit-for-bit.)
- **F-Droid packaging hygiene:** `dependenciesInfo { includeInApk = false; includeInBundle = false }` strips Google's signed dependency metadata block, and `vcsInfo { include = false }` removes git-dependent `META-INF/version-control-info.textproto` so builds from source tarballs match git clones.
- **Deterministic packaging & stack traces:** AGP normalizes APK/AAB entry timestamps, `:app` `AbstractArchiveTask` enforces deterministic ordering/timestamps, and R8 normalizes `SourceFile` attributes while preserving `LineNumberTable`.
- **Zero network permission gate:** Both `ci.yml` and `release.yml` fail closed if `INTERNET`, `ACCESS_NETWORK_STATE`, or `ACCESS_WIFI_STATE` appears in merged manifests.

---

## 2. Local Release Builds

### Universal Release APK (All 3 ABIs – `4.50 MiB`)

```bash
./gradlew assembleRelease --no-daemon
```

### Per-ABI + Universal Release APKs (`2.29–2.77 MiB` per ABI)

```bash
./gradlew assembleRelease -Plinum.splits.abi=true --no-daemon
```

> Note: On Windows PowerShell 5.1, quote Gradle `-P` flags containing dots: `.\gradlew.bat assembleRelease '-Plinum.splits.abi=true' --no-daemon`.

Outputs are written to `app/build/outputs/apk/release/`:
- `app-arm64-v8a-release*.apk` (`2.68 MiB`)
- `app-armeabi-v7a-release*.apk` (`2.29 MiB`)
- `app-x86_64-release*.apk` (`2.77 MiB`)
- `app-universal-release*.apk` (`4.50 MiB`)

### Google Play Android App Bundle (AAB – `4.88 MiB`)

```bash
./gradlew bundleRelease --no-daemon
```

> Note: Keep `-Plinum.splits.abi` disabled (the default) when building `bundleRelease`, as Android App Bundles handle ABI splitting automatically on the Play Store.

---

## 3. Release Signing

Release builds sign automatically using APK Signature Scheme v2 + v3 (`enableV1Signing = false`) when all four credentials are supplied atomically via **either** environment variables **or** a local gitignored `keystore.properties` file in the repository root (partial signing configs fail fast rather than silently emitting unsigned APKs):

| Environment Variable | `keystore.properties` Key | Description |
|---|---|---|
| `LINUM_KEYSTORE_FILE` | `storeFile` | Path to `.jks` / `.keystore` file |
| `LINUM_KEYSTORE_PASSWORD` | `storePassword` | Keystore password |
| `LINUM_KEY_ALIAS` | `keyAlias` | Signing key alias |
| `LINUM_KEY_PASSWORD` | `keyPassword` | Key password |

When no signing variables are configured locally (or during manual `workflow_dispatch` dry-runs), Gradle produces unsigned reproducible release artifacts cleanly.

To encode a keystore as single-line Base64 for the `LINUM_KEYSTORE_BASE64` GitHub Actions secret:

```bash
# Linux / macOS
base64 -w 0 release.keystore

# Windows PowerShell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.keystore"))
```

---

## 4. Publishing a GitHub Release

1. Configure repository signing secrets (`LINUM_KEYSTORE_BASE64`, `LINUM_KEYSTORE_PASSWORD`, `LINUM_KEY_ALIAS`, `LINUM_KEY_PASSWORD`) in GitHub Settings -> Secrets and variables -> Actions (tag pushes refuse to publish unsigned APKs).
2. Bump `linum.versionCode` and `linum.versionName` in `gradle.properties`, update `CHANGELOG.md`, and add `fastlane/metadata/android/{en-US,ru-RU}/changelogs/<versionCode>.txt`.
3. Commit, tag, and push:
   ```bash
   git tag -a v0.1.0 -m "Release Linum MD v0.1.0"
   git push origin main
   git push origin v0.1.0
   ```
4. `.github/workflows/release.yml` validates tag-to-`gradle.properties` parity, runs all Rust and Android verification gates (`fmt`, `clippy`, `test`, `cargo-deny`, `spotlessCheck`, unit tests, `lintDebug`, `lintVitalRelease`), builds signed per-ABI APKs, universal APK, and AAB, verifies zero network permissions, computes `SHA256SUMS.txt`, and publishes the GitHub Release from a dedicated least-privilege job.

---

## 5. F-Droid Metadata & Submission Notes

Store listing metadata follows the standard Fastlane layout under `fastlane/metadata/android/` (`en-US` and `ru-RU`).
Because per-ABI split APKs share a single `versionCode` for GitHub Releases sideloading, F-Droid builds should target the universal APK directly from the tagged commit (matching `gradle.properties` with zero `-P` overrides):

```bash
./gradlew assembleRelease --no-daemon
```

If an F-Droid recipe chooses per-ABI builds instead of the universal APK, invoke separate builds with `-Plinum.rust.targets=<abi>` and distinct monotonic `-Plinum.versionCode=<code_for_abi>` values.
