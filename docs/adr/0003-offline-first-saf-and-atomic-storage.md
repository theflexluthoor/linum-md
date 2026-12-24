# ADR-0003: Strictly Offline Privacy, Vault-Free SAF Access, and Atomic Saves

- **Status:** Accepted
- **Date:** 2026-12-25

## Context

Mobile Markdown apps frequently impose clunky folder onboarding, mandatory proprietary vault setups, or excessive broad storage permissions, while risking silent file truncation if a device loses power or the OS terminates the app mid-save.

## Decision

1. **Zero `INTERNET` permission:** the app operates 100% offline; absence of `android.permission.INTERNET` in the merged manifest is enforced automatically in CI.
2. **Direct vault-free SAF access:** open individual `.md` files directly (`ACTION_VIEW`, `ACTION_OPEN_DOCUMENT`) and optionally pin user folders (`ACTION_OPEN_DOCUMENT_TREE` with `takePersistableUriPermission`) without imposing any proprietary vault structure.
3. **Atomic persistence with local crash-recovery journal:** buffer unsaved edits in a private local recovery journal (excluded from cloud backup and device-to-device transfers via `data_extraction_rules.xml`) and verify writes to the target SAF document before clearing the journal.

## Consequences

- **Benefits:** Effortless 1-tap opening of any `.md` file, seamless interoperability with Git / Syncthing / plain folders, minimal Android permissions, and strong protection against data loss.
- **Trade-offs:** Android's SAF directory traversal can be slow on deeply nested trees; pinned folder listings must be queried asynchronously via `DocumentsContract` on background dispatchers with lightweight metadata caching.
