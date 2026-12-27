# Security Policy

## Security-by-Design Guarantees

Linum MD is architected as a strictly offline, memory-safe local document tool:

1. **Zero network permissions:** `android.permission.INTERNET` is intentionally absent from `AndroidManifest.xml` and verified in CI. Linum MD cannot phone home, leak document contents, or silently load remote tracking pixels embedded in Markdown files.
2. **Memory-safe core:** All untrusted Markdown parsing, indexing, search, and highlighting run in Rust (`#![forbid(unsafe_code)]` across pure core crates; minimal, audited FFI strictly isolated inside `linum-jni`).
3. **No WebView / HTML execution:** Markdown is rendered exclusively with native Android Views / `StaticLayout` / `Canvas`, eliminating HTML/JS injection (XSS) attack surfaces.
4. **Scoped file access:** External documents and folders are accessed strictly through Android's Storage Access Framework (SAF) without requesting broad `MANAGE_EXTERNAL_STORAGE` access.
5. **Data integrity:** File persistence uses atomic write semantics with a crash-recovery journal to prevent document truncation or corruption on sudden power loss or OS process kill.

## Supported Versions

| Version | Supported |
|---|---|
| `1.1.x` | Yes |
| `1.0.x` | Security fixes only |

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities (such as parser DoS, memory safety flaws in JNI, or path/SAF traversal issues).

Instead, report vulnerabilities privately via GitHub Security Advisories on this repository. Include:

- Affected component (Rust crate, JNI boundary, or Android module).
- Minimal reproduction input (e.g., a small `.md` payload or steps).
- Expected vs. actual behavior.

We aim to acknowledge reports within 72 hours and publish a fix promptly.
