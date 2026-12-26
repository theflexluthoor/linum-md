# Privacy Policy – Linum MD

**Linum MD** is designed from the ground up to be strictly offline and private.

## 1. Zero Data Collection

Linum MD does **not** collect, store remotely, transmit, share, or sell any personal data, document contents, file metadata, usage analytics, crash diagnostics, or device identifiers.

- No accounts, sign-in, or cloud sync.
- No telemetry, analytics, or advertising SDKs.
- No `WebView` or embedded browser engine.

## 2. Zero Network Permissions

Linum MD requests **no network permissions** of any kind. `android.permission.INTERNET`, `android.permission.ACCESS_NETWORK_STATE`, and `android.permission.ACCESS_WIFI_STATE` are absent from the application manifest (`INTERNET` is explicitly stripped via `tools:node="remove"` in `app/src/main/AndroidManifest.xml` and verified automatically in CI).

## 3. Local-Only File Access and Storage

- **User files and folders:** Accessed strictly through Android's Storage Access Framework (SAF) only for files and directories explicitly chosen by you.
- **App-private local data:** Reading/editing preferences (`LNRP`), recent/pinned folder bookmarks (`LNWI`), and temporary crash-recovery drafts (`LNRJ`) are stored exclusively on your device in app-private storage.
- **No cloud backup:** `android:allowBackup="false"` is enforced in the manifest so app-private drafts and settings are not uploaded to external cloud backup services.
- **PDF export:** PDF files are rendered locally on-device using Android's built-in `PdfDocument` API and saved only to the destination you select.

## 4. External Links

When you explicitly tap an external hyperlink inside a Markdown document or on the optional Support screen, Linum MD hands the URL to Android (`Intent.ACTION_VIEW`) so your chosen external browser or mail app can open it. Linum MD itself never initiates network connections or tracks link clicks. External websites (such as the optional voluntary support page) operate under their own privacy policies.

## 5. Open-Source Verification & Contact

Linum MD is free and open-source software licensed under GNU GPL-3.0-or-later. Anyone can audit the complete source code and build reproducible binaries at:

- Repository: <https://github.com/theflexluthoor/linum-md>
- Security reporting: [SECURITY.md](SECURITY.md)
