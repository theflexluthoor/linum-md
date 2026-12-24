package app.linum.core.model

/**
 * Active interaction mode for an open Markdown document.
 *
 * Modes are deliberately separated so casual reading on compact screens
 * never triggers accidental edits, while sharing a single Rust document handle
 * for sub-frame transitions.
 */
enum class DocumentMode {
    READ,
    EDIT
}
