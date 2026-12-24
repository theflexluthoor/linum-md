# Linum MD Architecture

## 1. Philosophy and Performance Targets

**Linum MD** is a fast, lightweight, memory-safe, offline-first local Markdown reader and editor for Android, designed around instant startup, zero visual clutter, and tactile simplicity.

| Metric | Target |
|---|---|
| Cold start to first frame | 50–100 ms |
| Read <-> Edit mode switch | < 16 ms preparation + 120–150 ms cross-fade |
| Release APK size (per ABI) | 3–6 MB |
| Frame rate during scrolling and pinch-to-zoom | 120 fps without GC pauses |
| Network permissions | **Zero** (no `INTERNET` in manifest) |
| HTML / JavaScript attack surface | **Zero** (no WebView) |

---

## 2. Layered Architecture

```text
+-------------------------------------------------------------------+
|                        app (Android Shell)                        |
|      LinumApplication, MainActivity, DI-wiring, Intent Router     |
+---------------------------------+---------------------------------+
                                  |
       +--------------------------+--------------------------+
       |                          |                          |
+------v--------+        +--------v--------+        +--------v------+
|feature:reader |        | feature:editor  |        |feature:worksp.|
| RecyclerView  |        | Canvas + Input  |        | Quick Open /  |
| StaticLayout  |        | Connection View |        | Pinned Folders|
| Pinch-to-Zoom |        | Pinch-to-Zoom   |        | Zero Vaults   |
+------+--------+        +--------+--------+        +--------+------+
       |                          |                          |
       +------------+-------------+             +------------+
                    |                           |
          +---------v-----------+     +---------v-----------+
          | core:native-bridge  |     |    core:storage     |
          | Thin JNI + Flat Buf |     | SAF + Atomic Write  |
          +---------+-----------+     | + Recovery Journal  |
                    |                 +---------+-----------+
                    | (JNI: delta + IntArray / LongArray)
+===================v===============================================+
|                       Rust Core (liblinum_jni.so)                 |
|  +--------------+  +--------------+  +--------------+             |
|  |  linum-core  |  | linum-parser |  |linum-highlgt |             |
|  | Rope buffer  |  | CommonMark + |  | Incremental  |             |
|  | UTF-8/UTF-16 |  | GFM -> flat  |  | UTF-16 spans |             |
|  | Undo / Search|  | RenderBlocks |  | for viewport |             |
|  +--------------+  +--------------+  +--------------+             |
+===================================================================+
```

Shared foundation modules across all layers:
- **`core:model`** – pure Kotlin/JVM module containing domain models (`DocumentId`, `DocumentMode`, `DocumentStatus`, `DocumentSession`, `ZoomState`, `ScrollAnchor`, `RecentDocument`, `PinnedFolder`) with zero Android SDK dependencies.
- **`core:designsystem`** – the *Linum* theme system (*Noble Sage Linen* day chrome and *Deep Pine* night chrome paired with a strict standard white/black document canvas), typography, spacing, and Material 3 theme tokens.
- **`feature:settings`** – minimalist reading and editing preferences (theme, typeface, default zoom, column width).

---

## 3. Key Architectural Decisions

### 3.1. Single Live Document in Rust and Instant Read <-> Edit Switching

Each open document is stored **once** inside `linum-core` (a `Rope` backed by `ropey`, delivering `O(log n)` incremental edits and line / UTF-16 indexing).

- In **Reading** mode (`feature:reader`), the UI renders a virtualized `RecyclerView` of flat blocks (headings, paragraphs, lists, quotes, code, tables) emitted by `linum-parser`. Every block carries its exact zero-based source line range.
- In **Editing** mode (`feature:editor`), the UI reads and renders only visible lines directly from the same `Rope` together with flat syntax-highlight span arrays from `linum-highlight`.
- When switching modes, **the file is never re-read from storage or reparsed from scratch**:
  1. Both views share the same live `DocumentId` handle in Rust.
  2. A `ScrollAnchor` (source line index and intra-line fraction) is captured before transitioning.
  3. Only modified blocks are updated incrementally if edits occurred.
  4. The target view opens immediately on the same line with a subtle 120–150 ms cross-fade.

### 3.2. Smooth Two-Finger Pinch-to-Zoom

To keep pinch-to-zoom responsive at 120 fps without triggering full `StaticLayout` text reflow on every gesture frame:

1. **During the active gesture (`ScaleGestureDetector`):** apply a lightweight hardware-accelerated visual scale preview alongside a transient zoom percentage badge.
2. **On gesture end (or debounced discrete steps):** execute a crisp typographic reflow at the target `sp` text size while preserving `ScrollAnchor` so the line under the reader's eye stays anchored.
3. Scale is clamped to a readable range (`0.70x–2.20x`, approximately 11–35 sp), persisted cleanly, and resettable to `100%` in one tap.

### 3.3. Frictionless Local File Handling (Zero Forced Vaults)

- **No mandatory workspaces, vaults, or multi-step setup wizards.**
- Three immediate entry flows:
  1. Open any `.md` / `.markdown` file directly from a file manager or messenger (`ACTION_VIEW`).
  2. Start screen showing recent documents and user-pinned folders (1-tap SAF `ACTION_OPEN_DOCUMENT_TREE` with `takePersistableUriPermission`).
  3. Create a new document in a pinned folder or use "Save As" in a single step.
- **Atomic writes and crash-recovery journal:** unsaved edits are buffered into a private local write-ahead journal under `filesDir/recovery/`, protecting target SAF documents from truncation on battery loss or OS process termination.

### 3.4. Security and JNI Boundary Contract

- Pure Rust core crates (`linum-core`, `linum-parser`, `linum-highlight`) enforce `#![forbid(unsafe_code)]` and deny `unwrap()`, `expect()`, and `panic!()` in production code.
- All FFI code is isolated inside `linum-jni` using `jni 0.22` (`EnvUnowned` + `panic = "unwind"` release isolation converting Rust failures cleanly into typed Java exceptions without aborting the process).
- Rendering and highlight offsets cross JNI in **UTF-16 code units** packed into primitive arrays so the Kotlin UI layer never re-computes UTF-8 byte indices or surrogate pairs.
