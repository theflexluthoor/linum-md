package app.linum.core.model

import java.io.Closeable

/**
 * Live metrics and Undo/Redo state snapshot for an open document in `DocumentStore`.
 */
data class DocumentStatus(
    val lineCount: Int,
    val utf8Bytes: Long,
    val utf16Units: Int,
    val charCount: Int,
    val revision: Long,
    val canUndo: Boolean,
    val canRedo: Boolean
)

/**
 * Result of applying an incremental UTF-16 edit, Undo, or Redo operation.
 */
data class EditOutcome(val revision: Long, val cursorUtf16: Int, val canUndo: Boolean, val canRedo: Boolean)

/**
 * Options for linear-time in-document Unicode literal search.
 */
data class SearchOptions(
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
    val maxMatches: Int = DEFAULT_MAX_MATCHES
) {
    init {
        require(maxMatches >= 0) { "maxMatches must be non-negative" }
    }

    companion object {
        const val DEFAULT_MAX_MATCHES: Int = 5_000
    }
}

/**
 * Single literal search match addressed in Android UTF-16 code units.
 */
data class SearchMatch(val lineIndex: Int, val startUtf16: Int, val endUtf16: Int)

/**
 * High-level handle to a live Rust-backed Markdown document shared between Reader and Editor.
 */
interface DocumentSession : Closeable {
    val id: DocumentId

    fun status(): DocumentStatus

    /**
     * Reads up to [count] lines starting at zero-based [startLine] (clamped to 2,048 lines per
     * native call as a JNI OOM guard).
     */
    fun readLines(startLine: Int, count: Int): List<String>

    fun readFullText(): String

    fun editUtf16(startUtf16: Int, endUtf16: Int, replacement: String, allowCoalesce: Boolean = true): EditOutcome

    fun breakUndoCoalescing()

    fun undo(): EditOutcome?

    fun redo(): EditOutcome?

    fun search(query: String, options: SearchOptions = SearchOptions()): List<SearchMatch>

    fun parseRenderBlocks(): List<RenderBlock>

    fun highlightLine(lineIndex: Int): List<HighlightSpan>

    /**
     * Highlights up to [count] visible lines starting at zero-based [startLine] using cached
     * incremental multi-line lexical state (clamped to 2,048 lines per native call).
     */
    fun highlightViewport(startLine: Int, count: Int): List<List<HighlightSpan>>
}
