## Summary

- What changed and why?

## Related Issues / ADRs

- Closes #

## Quality & Architecture Checklist

- [ ] **Rust gates pass:** `cargo fmt --all --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked`, `cargo deny --locked check`
- [ ] **Android gates pass:** `./gradlew spotlessCheck :core:model:test testDebugUnitTest lintDebug assembleDebug`
- [ ] **Offline guarantee preserved:** `android.permission.INTERNET` is NOT present in merged manifest
- [ ] **Zero WebView:** No WebView or HTML rendering added
- [ ] **Performance impact verified:** No full-document JNI roundtrips or main-thread allocations in scroll/typing hot paths
- [ ] **Tests added/updated** for new behavior or bug fixes
