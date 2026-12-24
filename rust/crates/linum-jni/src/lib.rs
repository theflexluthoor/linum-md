//! Minimal, panic-safe JNI entrypoint for **Linum MD**.
//!
//! All pure business logic lives in `linum-core`, `linum-parser`, and `linum-highlight`
//! under `#![forbid(unsafe_code)]`. This crate contains only the FFI boundary and
//! flat-buffer marshaling.

#![allow(unsafe_code)]

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JIntArray, JString};
use linum_core::{Document, DocumentId};
use linum_highlight::{encode_flat_spans, highlight_line};
use linum_parser::parse_document;

/// Returns the semantic version of the compiled Rust core engine.
pub fn engine_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

/// Computes compact summary statistics for a UTF-8 Markdown payload as a flat 4-element tuple:
/// `[line_count, utf8_bytes, utf16_units, block_count]`.
pub fn summarize_document_flat(markdown: &str) -> [i32; 4] {
    let doc = Document::from_text(DocumentId(0), markdown);
    let metrics = doc.metrics();
    let block_count = parse_document(&doc).len();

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
            let out = env.new_int_array(stats.len())?;
            out.set_region(env, 0, &stats)?;
            Ok(out)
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
            let out = env.new_int_array(flat.len())?;
            if !flat.is_empty() {
                out.set_region(env, 0, &flat)?;
            }
            Ok(out)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn engine_version_is_non_empty() {
        assert_eq!(engine_version(), "0.1.0");
    }

    #[test]
    fn summarize_document_flat_counts_lines_utf16_and_blocks() {
        let stats = summarize_document_flat("# Linum MD\n\nПривет");
        assert_eq!(stats[0], 3); // lines
        assert_eq!(stats[3], 2); // heading + paragraph
    }

    #[test]
    fn highlight_line_flat_returns_span_triples() {
        let spans = highlight_line_flat("# Linum");
        assert_eq!(spans, vec![0, 1, 1, 2, 7, 2]);
    }
}
