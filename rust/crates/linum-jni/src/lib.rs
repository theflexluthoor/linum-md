//! Minimal, panic-safe JNI entrypoint for **Linum MD**.
//!
//! All pure business logic lives in `linum-core`, `linum-parser`, and `linum-highlight`
//! under `#![forbid(unsafe_code)]`. This crate contains only the FFI boundary,
//! global `DocumentStore` registry, and flat-buffer marshaling.

#![allow(unsafe_code)]

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock, RwLock};

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteArray, JClass, JIntArray, JLongArray, JObjectArray, JString};
use jni::strings::JNIString;
use jni::sys::{jboolean, jint, jlong};
use jni::{Env, EnvUnowned, jni_str};
use linum_core::{
    Document, DocumentError, DocumentId, DocumentMetrics, DocumentStore, EditOutcome,
    SearchOptions, encode_flat_matches,
};
use linum_highlight::{DocumentHighlighter, LineEditDelta, encode_flat_spans, highlight_line};
use linum_parser::{CodecError, encode_blocks, parse_blocks};

/// Upper bound on lines returned per single viewport JNI call (OOM guard).
const MAX_JNI_VIEWPORT_LINES: usize = 2_048;

/// Upper bound on ints returned per single viewport highlight JNI call (~4 MB OOM guard).
const MAX_JNI_VIEWPORT_HIGHLIGHT_INTS: usize = 1_000_000;

/// Upper bound on matches returned per single search JNI call (OOM guard).
const MAX_JNI_SEARCH_MATCHES: usize = 50_000;

/// Upper bound on serialized `LNMB` binary block payload bytes returned over JNI (64 MiB OOM guard).
const MAX_JNI_BLOCK_PAYLOAD_BYTES: usize = 64 * 1024 * 1024;

/// Number of `JString` entries populated per JNI local frame batch in `nativeReadLines`.
const LINES_LOCAL_FRAME_BATCH: usize = 64;

/// Process-wide thread-safe registry of live open documents shared by Reader and Editor views.
static DOCUMENT_STORE: OnceLock<DocumentStore> = OnceLock::new();

/// Process-wide per-document incremental syntax highlighter registry.
///
/// Lock hierarchy invariant (deadlock-free by construction):
/// 1. Registry map locks (`documents`, `highlighters`) are leaf locks and are never nested.
/// 2. Highlight queries acquire `per-doc highlighter Mutex` -> `per-doc Document RwLock::read`.
/// 3. Document mutations (`edit`, `undo`, `redo`) release `Document RwLock::write` BEFORE
///    acquiring `per-doc highlighter Mutex` to call `mark_dirty`.
static HIGHLIGHT_REGISTRY: OnceLock<HighlightRegistry> = OnceLock::new();

#[derive(Default)]
struct HighlightRegistry {
    caches: RwLock<HashMap<DocumentId, Arc<Mutex<DocumentHighlighter>>>>,
}

impl HighlightRegistry {
    fn register(&self, id: DocumentId) -> Result<(), DocumentError> {
        let mut guard = self
            .caches
            .write()
            .map_err(|_| DocumentError::StorePoisoned)?;
        guard.insert(id, Arc::new(Mutex::new(DocumentHighlighter::new())));
        Ok(())
    }

    fn remove(&self, id: DocumentId) {
        let removed = self
            .caches
            .write()
            .ok()
            .and_then(|mut guard| guard.remove(&id));
        drop(removed);
    }

    fn get(&self, id: DocumentId) -> Result<Arc<Mutex<DocumentHighlighter>>, DocumentError> {
        self.caches
            .read()
            .map_err(|_| DocumentError::StorePoisoned)?
            .get(&id)
            .cloned()
            .ok_or(DocumentError::DocumentNotFound { id })
    }

    fn mark_dirty(&self, id: DocumentId, delta: LineEditDelta) {
        let handle = self
            .caches
            .read()
            .ok()
            .and_then(|guard| guard.get(&id).cloned());
        if let Some(cache) = handle
            && let Ok(mut guard) = cache.lock()
        {
            guard.mark_dirty(delta);
        }
    }
}

fn global_store() -> &'static DocumentStore {
    DOCUMENT_STORE.get_or_init(DocumentStore::new)
}

fn global_highlighters() -> &'static HighlightRegistry {
    HIGHLIGHT_REGISTRY.get_or_init(HighlightRegistry::default)
}

/// Returns the semantic version of the compiled Rust core engine.
pub fn engine_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

/// Computes compact summary statistics for a UTF-8 Markdown payload as a flat 4-element tuple:
/// `[line_count, utf8_bytes, utf16_units, block_count]`.
pub fn summarize_document_flat(markdown: &str) -> [i32; 4] {
    let doc = Document::from_text(DocumentId(0), markdown);
    let metrics = doc.metrics();
    let block_count = parse_blocks(markdown).len();

    [
        i32::try_from(metrics.line_count).unwrap_or(i32::MAX),
        i32::try_from(metrics.utf8_bytes).unwrap_or(i32::MAX),
        i32::try_from(metrics.utf16_units).unwrap_or(i32::MAX),
        i32::try_from(block_count).unwrap_or(i32::MAX),
    ]
}

/// Tokenizes a single Markdown line into flat `[start_utf16, end_utf16, token_kind, ...]` triples.
pub fn highlight_line_flat(line: &str) -> Vec<i32> {
    encode_flat_spans(&highlight_line(line))
}

/// Parses a Markdown string and encodes its virtualized render blocks into the `LNMB` binary format.
///
/// # Errors
/// Returns [`CodecError`] if the encoded block graph exceeds wire safety limits.
pub fn parse_markdown_binary(markdown: &str) -> Result<Vec<u8>, CodecError> {
    encode_blocks(&parse_blocks(markdown))
}

/// Encodes document status into a 7-element flat `i64` payload:
/// `[line_count, utf8_bytes, utf16_units, char_count, revision, can_undo, can_redo]`.
pub fn encode_status_flat(
    metrics: DocumentMetrics,
    revision: u64,
    can_undo: bool,
    can_redo: bool,
) -> [i64; 7] {
    [
        usize_to_i64(metrics.line_count),
        usize_to_i64(metrics.utf8_bytes),
        usize_to_i64(metrics.utf16_units),
        usize_to_i64(metrics.char_count),
        u64_to_i64(revision),
        i64::from(can_undo),
        i64::from(can_redo),
    ]
}

/// Encodes an [`EditOutcome`] into a 4-element flat `i64` payload:
/// `[revision, cursor_utf16, can_undo, can_redo]`.
pub fn encode_edit_outcome_flat(outcome: EditOutcome) -> [i64; 4] {
    [
        u64_to_i64(outcome.revision),
        usize_to_i64(outcome.cursor_utf16),
        i64::from(outcome.can_undo),
        i64::from(outcome.can_redo),
    ]
}

/// Encodes an optional Undo/Redo [`EditOutcome`] into a 5-element flat `i64` payload:
/// `[applied (0|1), revision, cursor_utf16, can_undo, can_redo]`.
pub fn encode_undo_redo_flat(outcome: Option<EditOutcome>) -> [i64; 5] {
    match outcome {
        Some(value) => [
            1,
            u64_to_i64(value.revision),
            usize_to_i64(value.cursor_utf16),
            i64::from(value.can_undo),
            i64::from(value.can_redo),
        ],
        None => [0, 0, 0, 0, 0],
    }
}

fn usize_to_i64(value: usize) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}

fn u64_to_i64(value: u64) -> i64 {
    i64::try_from(value).unwrap_or(i64::MAX)
}

fn parse_doc_id(env: &mut Env<'_>, raw_id: jlong) -> jni::errors::Result<DocumentId> {
    if raw_id <= 0 {
        let _ = env.throw_new(
            jni_str!("java/lang/IllegalArgumentException"),
            JNIString::new(format!("invalid document handle: {raw_id}")),
        );
        return Err(jni::errors::Error::JavaException);
    }
    Ok(DocumentId(u64::try_from(raw_id).unwrap_or(0)))
}

fn parse_non_negative_usize(
    env: &mut Env<'_>,
    name: &str,
    value: jint,
) -> jni::errors::Result<usize> {
    usize::try_from(value).map_err(|_| {
        let _ = env.throw_new(
            jni_str!("java/lang/IllegalArgumentException"),
            JNIString::new(format!("{name} must be non-negative, got {value}")),
        );
        jni::errors::Error::JavaException
    })
}

fn fail_with_doc_error(env: &mut Env<'_>, err: &DocumentError) -> jni::errors::Error {
    let class = match err {
        DocumentError::StorePoisoned | DocumentError::DocumentNotFound { .. } => {
            jni_str!("java/lang/IllegalStateException")
        }
        DocumentError::InvalidUtf16Range { .. }
        | DocumentError::InvalidUtf16Boundary { .. }
        | DocumentError::LineOutOfBounds { .. } => jni_str!("java/lang/IllegalArgumentException"),
    };
    let _ = env.throw_new(class, JNIString::new(err.to_string()));
    jni::errors::Error::JavaException
}

fn fail_with_codec_error(env: &mut Env<'_>, err: &CodecError) -> jni::errors::Error {
    let _ = env.throw_new(
        jni_str!("java/lang/IllegalStateException"),
        JNIString::new(err.to_string()),
    );
    jni::errors::Error::JavaException
}

fn encode_markdown_blocks_for_jni(env: &mut Env<'_>, source: &str) -> jni::errors::Result<Vec<u8>> {
    let payload = parse_markdown_binary(source).map_err(|err| fail_with_codec_error(env, &err))?;
    if payload.len() > MAX_JNI_BLOCK_PAYLOAD_BYTES {
        let _ = env.throw_new(
            jni_str!("java/lang/IllegalStateException"),
            JNIString::new(format!(
                "serialized block payload ({} bytes) exceeds JNI safety cap ({MAX_JNI_BLOCK_PAYLOAD_BYTES} bytes)",
                payload.len()
            )),
        );
        return Err(jni::errors::Error::JavaException);
    }
    Ok(payload)
}

fn to_jlong_array<'local>(
    env: &mut Env<'local>,
    values: &[i64],
) -> jni::errors::Result<JLongArray<'local>> {
    let out = env.new_long_array(values.len())?;
    if !values.is_empty() {
        out.set_region(env, 0, values)?;
    }
    Ok(out)
}

fn to_jint_array<'local>(
    env: &mut Env<'local>,
    values: &[i32],
) -> jni::errors::Result<JIntArray<'local>> {
    let out = env.new_int_array(values.len())?;
    if !values.is_empty() {
        out.set_region(env, 0, values)?;
    }
    Ok(out)
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeEngineVersion()`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeEngineVersion<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| env.new_string(engine_version()))
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeSummarizeDocument(String)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeSummarizeDocument<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    markdown: JString<'local>,
) -> JIntArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JIntArray<'local>> {
            let text = markdown.try_to_string(env)?;
            let stats = summarize_document_flat(&text);
            to_jint_array(env, &stats)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeHighlightLine(String)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeHighlightLine<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    line: JString<'local>,
) -> JIntArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JIntArray<'local>> {
            let text = line.try_to_string(env)?;
            let flat = highlight_line_flat(&text);
            to_jint_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeOpenDocument(String)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeOpenDocument<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    markdown: JString<'local>,
) -> jlong {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jlong> {
            let text = markdown.try_to_string(env)?;
            let id = global_store()
                .open(&text)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            if let Err(err) = global_highlighters().register(id) {
                let _ = global_store().close(id);
                return Err(fail_with_doc_error(env, &err));
            }
            Ok(u64_to_i64(id.0))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeCloseDocument(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeCloseDocument<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> jboolean {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jboolean> {
            let id = parse_doc_id(env, doc_id)?;
            let closed = global_store()
                .close(id)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            global_highlighters().remove(id);
            Ok(closed)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeDocumentStatus(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeDocumentStatus<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> JLongArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JLongArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let (metrics, revision, can_undo, can_redo) = global_store()
                .snapshot_status(id)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let flat = encode_status_flat(metrics, revision, can_undo, can_redo);
            to_jlong_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeReadLines(long, int, int)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeReadLines<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    start_line: jint,
    count: jint,
) -> JObjectArray<'local, JString<'local>> {
    unowned_env
        .with_env(
            |env| -> jni::errors::Result<JObjectArray<'local, JString<'local>>> {
                let id = parse_doc_id(env, doc_id)?;
                let start = parse_non_negative_usize(env, "startLine", start_line)?;
                let limit =
                    parse_non_negative_usize(env, "count", count)?.min(MAX_JNI_VIEWPORT_LINES);
                let lines = global_store()
                    .read_lines_range(id, start, limit)
                    .map_err(|err| fail_with_doc_error(env, &err))?;

                let empty = JString::from_str(env, "")?;
                let array = JObjectArray::<JString<'local>>::new(env, lines.len(), &empty)?;
                for (batch_idx, chunk) in lines.chunks(LINES_LOCAL_FRAME_BATCH).enumerate() {
                    let base = batch_idx * LINES_LOCAL_FRAME_BATCH;
                    env.with_local_frame(
                        LINES_LOCAL_FRAME_BATCH + 16,
                        |frame_env| -> jni::errors::Result<()> {
                            for (offset, line) in chunk.iter().enumerate() {
                                let jline = JString::from_str(frame_env, line)?;
                                array.set_element(frame_env, base + offset, &jline)?;
                            }
                            Ok(())
                        },
                    )?;
                }
                Ok(array)
            },
        )
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeReadFullText(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeReadFullText<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let text = global_store()
                .read_full_text(id)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            JString::from_str(env, text)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeApplyEditUtf16(long, int, int, String, boolean)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeApplyEditUtf16<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    start_utf16: jint,
    end_utf16: jint,
    replacement: JString<'local>,
    allow_coalesce: jboolean,
) -> JLongArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JLongArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let start = parse_non_negative_usize(env, "startUtf16", start_utf16)?;
            let end = parse_non_negative_usize(env, "endUtf16", end_utf16)?;
            let text = replacement.try_to_string(env)?;
            let (outcome, delta) = global_store()
                .with_document_mut(id, |doc| {
                    let prev_rev = doc.revision();
                    let old_lines = doc.metrics().line_count;
                    let dirty_start = doc.line_index_for_utf16(start);
                    let outcome = doc.edit_utf16(start, end, &text, allow_coalesce)?;
                    let delta = (outcome.revision != prev_rev).then(|| LineEditDelta {
                        prev_revision: prev_rev,
                        new_revision: outcome.revision,
                        start_line: dirty_start,
                        affected_end_line: doc.line_index_for_utf16(outcome.cursor_utf16),
                        old_line_count: old_lines,
                        new_line_count: doc.metrics().line_count,
                    });
                    Ok((outcome, delta))
                })
                .map_err(|err| fail_with_doc_error(env, &err))?;
            // Notify incremental highlighter strictly AFTER releasing the document write lock.
            if let Some(delta) = delta {
                global_highlighters().mark_dirty(id, delta);
            }
            let flat = encode_edit_outcome_flat(outcome);
            to_jlong_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeBreakUndoCoalescing(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeBreakUndoCoalescing<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) {
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            let id = parse_doc_id(env, doc_id)?;
            global_store()
                .break_undo_coalescing(id)
                .map_err(|err| fail_with_doc_error(env, &err))
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeUndo(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeUndo<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> JLongArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JLongArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let (outcome, delta) = global_store()
                .with_document_mut(id, |doc| {
                    let prev_rev = doc.revision();
                    let old_lines = doc.metrics().line_count;
                    let dirty_start = doc.next_undo_line().unwrap_or(0);
                    let outcome = doc.undo()?;
                    let delta = outcome.map(|out| LineEditDelta {
                        prev_revision: prev_rev,
                        new_revision: out.revision,
                        start_line: dirty_start,
                        affected_end_line: doc.line_index_for_utf16(out.cursor_utf16),
                        old_line_count: old_lines,
                        new_line_count: doc.metrics().line_count,
                    });
                    Ok((outcome, delta))
                })
                .map_err(|err| fail_with_doc_error(env, &err))?;
            if let Some(delta) = delta {
                global_highlighters().mark_dirty(id, delta);
            }
            let flat = encode_undo_redo_flat(outcome);
            to_jlong_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for `app.linum.core.nativebridge.LinumNativeBridge.nativeRedo(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeRedo<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> JLongArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JLongArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let (outcome, delta) = global_store()
                .with_document_mut(id, |doc| {
                    let prev_rev = doc.revision();
                    let old_lines = doc.metrics().line_count;
                    let dirty_start = doc.next_redo_line().unwrap_or(0);
                    let outcome = doc.redo()?;
                    let delta = outcome.map(|out| LineEditDelta {
                        prev_revision: prev_rev,
                        new_revision: out.revision,
                        start_line: dirty_start,
                        affected_end_line: doc.line_index_for_utf16(out.cursor_utf16),
                        old_line_count: old_lines,
                        new_line_count: doc.metrics().line_count,
                    });
                    Ok((outcome, delta))
                })
                .map_err(|err| fail_with_doc_error(env, &err))?;
            if let Some(delta) = delta {
                global_highlighters().mark_dirty(id, delta);
            }
            let flat = encode_undo_redo_flat(outcome);
            to_jlong_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeSearch(long, String, boolean, boolean, int)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeSearch<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    query: JString<'local>,
    case_sensitive: jboolean,
    whole_word: jboolean,
    max_matches: jint,
) -> JIntArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JIntArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let query_str = query.try_to_string(env)?;
            let limit = parse_non_negative_usize(env, "maxMatches", max_matches)?
                .min(MAX_JNI_SEARCH_MATCHES);
            let options = SearchOptions {
                case_sensitive,
                whole_word,
                max_matches: limit,
            };
            let matches = global_store()
                .search(id, &query_str, options)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let flat = encode_flat_matches(&matches);
            to_jint_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeHighlightDocumentLine(long, int)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeHighlightDocumentLine<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    line_index: jint,
) -> JIntArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JIntArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let index = parse_non_negative_usize(env, "lineIndex", line_index)?;
            let cache = global_highlighters()
                .get(id)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let mut hl = cache
                .lock()
                .map_err(|_| fail_with_doc_error(env, &DocumentError::StorePoisoned))?;
            let spans = global_store()
                .with_document(id, |doc| hl.highlight_line_at(doc, index))
                .map_err(|err| fail_with_doc_error(env, &err))?
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let flat = encode_flat_spans(&spans);
            to_jint_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeHighlightViewport(long, int, int)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeHighlightViewport<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
    start_line: jint,
    count: jint,
) -> JIntArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JIntArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            let start = parse_non_negative_usize(env, "startLine", start_line)?;
            let limit = parse_non_negative_usize(env, "count", count)?.min(MAX_JNI_VIEWPORT_LINES);
            let cache = global_highlighters()
                .get(id)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let mut hl = cache
                .lock()
                .map_err(|_| fail_with_doc_error(env, &DocumentError::StorePoisoned))?;
            let flat = global_store()
                .with_document(id, |doc| {
                    hl.highlight_viewport_flat_bounded(
                        doc,
                        start,
                        limit,
                        MAX_JNI_VIEWPORT_HIGHLIGHT_INTS,
                    )
                })
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let Some(flat) = flat else {
                let _ = env.throw_new(
                    jni_str!("java/lang/IllegalStateException"),
                    JNIString::new(format!(
                        "viewport highlight payload exceeds JNI safety cap ({MAX_JNI_VIEWPORT_HIGHLIGHT_INTS} ints)"
                    )),
                );
                return Err(jni::errors::Error::JavaException);
            };
            to_jint_array(env, &flat)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeParseDocumentBlocks(long)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeParseDocumentBlocks<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    doc_id: jlong,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let id = parse_doc_id(env, doc_id)?;
            // Release the document RwLock immediately after snapshotting text so parsing
            // and binary encoding never block concurrent interactive editor writes.
            let source = global_store()
                .read_full_text(id)
                .map_err(|err| fail_with_doc_error(env, &err))?;
            let payload = encode_markdown_blocks_for_jni(env, &source)?;
            env.byte_array_from_slice(&payload)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// JNI binding for
/// `app.linum.core.nativebridge.LinumNativeBridge.nativeParseMarkdownBlocks(String)`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_linum_core_nativebridge_LinumNativeBridge_nativeParseMarkdownBlocks<
    'local,
>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    markdown: JString<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JByteArray<'local>> {
            let text = markdown.try_to_string(env)?;
            let payload = encode_markdown_blocks_for_jni(env, &text)?;
            env.byte_array_from_slice(&payload)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use linum_parser::{BlockKind, decode_blocks};

    use super::*;

    #[test]
    fn engine_version_is_non_empty() {
        assert_eq!(engine_version(), "1.0.0");
    }

    #[test]
    fn summarize_document_flat_counts_lines_utf16_and_blocks() {
        let stats = summarize_document_flat("# Linum MD\n\nПривет");
        assert_eq!(stats[0], 3);
        assert_eq!(stats[3], 2);
    }

    #[test]
    fn highlight_line_flat_returns_span_triples() {
        let spans = highlight_line_flat("# Linum");
        assert_eq!(spans, vec![0, 1, 1, 2, 7, 2]);
    }

    #[test]
    fn parse_markdown_binary_roundtrips_blocks_and_empty_input() {
        let empty = parse_markdown_binary("");
        assert!(empty.is_ok());
        if let Ok(bytes) = empty {
            assert_eq!(decode_blocks(&bytes), Ok(Vec::new()));
        }

        let payload = parse_markdown_binary("# Title\n\nBody");
        assert!(payload.is_ok());
        if let Ok(bytes) = payload {
            let decoded = decode_blocks(&bytes);
            assert!(decoded.is_ok());
            if let Ok(blocks) = decoded {
                assert_eq!(blocks.len(), 2);
                assert_eq!(blocks[0].kind, BlockKind::Heading { level: 1 });
                assert_eq!(blocks[0].text, "Title");
            }
        }
    }

    #[test]
    fn highlight_registry_tracks_incremental_edits_and_rejects_unknown_ids_without_leaking() {
        let store = DocumentStore::new();
        let registry = HighlightRegistry::default();
        assert_eq!(
            registry.get(DocumentId(999)).err(),
            Some(DocumentError::DocumentNotFound {
                id: DocumentId(999)
            })
        );

        let Some(id) = store.open("```rust\n# inside code\n```\n# outside").ok() else {
            return;
        };
        assert_eq!(registry.register(id), Ok(()));

        let cache = registry.get(id).ok();
        assert!(cache.is_some());
        if let Some(cache) = cache
            && let Ok(mut hl) = cache.lock()
        {
            let flat = store
                .with_document(id, |doc| hl.highlight_viewport_flat(doc, 0, 4))
                .ok();
            assert!(flat.is_some());
            if let Some(buf) = flat {
                assert_eq!(buf[0], 4);
                assert_eq!(buf[8], 1);
                assert_eq!(buf[11], 8); // CodeBlockContent
            }
        }

        // Remove opening fence on line 0 and notify mark_dirty; line 1 becomes a Heading!
        let edited = store
            .with_document_mut(id, |doc| {
                let prev_rev = doc.revision();
                let old_lines = doc.metrics().line_count;
                let out = doc.edit_utf16(0, 7, "plain", false)?;
                Ok(LineEditDelta {
                    prev_revision: prev_rev,
                    new_revision: out.revision,
                    start_line: 0,
                    affected_end_line: doc.line_index_for_utf16(out.cursor_utf16),
                    old_line_count: old_lines,
                    new_line_count: doc.metrics().line_count,
                })
            })
            .ok();
        assert!(edited.is_some());
        if let Some(delta) = edited {
            registry.mark_dirty(id, delta);
        }
        if let Ok(cache) = registry.get(id)
            && let Ok(mut hl) = cache.lock()
        {
            let line1 = store
                .with_document(id, |doc| hl.highlight_line_at(doc, 1))
                .ok()
                .and_then(Result::ok);
            assert!(line1.is_some());
            if let Some(spans) = line1 {
                assert_eq!(spans[0].kind as u32, 1); // HeadingMarker
            }
        }

        registry.remove(id);
        let _ = store.close(id);
        assert_eq!(
            registry.get(id).err(),
            Some(DocumentError::DocumentNotFound { id })
        );
    }

    #[test]
    fn flat_encoders_preserve_status_and_undo_redo_layout() {
        let metrics = DocumentMetrics {
            line_count: 10,
            utf8_bytes: 120,
            utf16_units: 110,
            char_count: 108,
        };
        assert_eq!(
            encode_status_flat(metrics, 3, true, false),
            [10, 120, 110, 108, 3, 1, 0]
        );

        let outcome = EditOutcome {
            revision: 4,
            cursor_utf16: 42,
            can_undo: true,
            can_redo: true,
        };
        assert_eq!(encode_edit_outcome_flat(outcome), [4, 42, 1, 1]);
        assert_eq!(encode_undo_redo_flat(Some(outcome)), [1, 4, 42, 1, 1]);
        assert_eq!(encode_undo_redo_flat(None), [0, 0, 0, 0, 0]);
    }
}
