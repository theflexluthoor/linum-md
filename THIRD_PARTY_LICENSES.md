# Third-Party Licenses

Linum MD is licensed under the **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** (see [LICENSE](LICENSE)).
All direct third-party dependencies use GPL-3.0-compatible permissive licenses (Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, ISC, Unicode-3.0, Zlib) and are automatically audited via `rust/deny.toml` and Gradle dependency review.

## Rust Crates (`rust/`)

| Crate | License | Purpose |
|---|---|---|
| `ropey` | MIT | High-performance Rope text buffer with UTF-8 / UTF-16 indexing |
| `pulldown-cmark` | MIT | Streaming CommonMark + GFM pull parser |
| `jni` | MIT OR Apache-2.0 | Safe Rust bindings for the Java Native Interface |
| `thiserror` | MIT OR Apache-2.0 | Structured zero-boilerplate error types |

## Android & Kotlin Libraries (`gradle/libs.versions.toml`)

| Artifact | License | Purpose |
|---|---|---|
| `org.jetbrains.kotlin:*` | Apache-2.0 | Kotlin standard library |
| `org.jetbrains.kotlinx:kotlinx-coroutines-*` | Apache-2.0 | Structured concurrency for background Rust / SAF operations |
| `androidx.core:core-ktx` | Apache-2.0 | Android core compatibility helpers |
| `androidx.appcompat:appcompat` | Apache-2.0 | Activity & theme compatibility |
| `androidx.activity:activity-ktx` | Apache-2.0 | Edge-to-edge and SAF activity result contracts |
| `androidx.recyclerview:recyclerview` | Apache-2.0 | Virtualized block rendering for Reading mode |
| `androidx.lifecycle:*` | Apache-2.0 | Lifecycle-aware state management |
| `com.google.android.material:material` | Apache-2.0 | Material 3 theming foundation for Linum Design System |
| `junit:junit` | EPL-1.0 | JVM unit testing (test-only dependency, not shipped in APK) |

> This ledger is updated whenever a new production dependency is introduced.
