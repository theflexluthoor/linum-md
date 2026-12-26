package app.linum.core.model

/**
 * Markdown + GFM syntax token kinds mirrored 1:1 with `linum_highlight::TokenKind` in Rust.
 */
enum class MarkdownTokenKind(val nativeId: Int) {
    HEADING_MARKER(1),
    HEADING_TEXT(2),
    CODE_FENCE(3),
    INLINE_CODE(4),
    BLOCK_QUOTE_MARKER(5),
    LIST_MARKER(6),
    CODE_FENCE_LANGUAGE(7),
    CODE_BLOCK_CONTENT(8),
    TASK_MARKER(9),
    STRONG(10),
    EMPHASIS(11),
    STRIKETHROUGH(12),
    LINK_TEXT(13),
    LINK_URL(14),
    THEMATIC_BREAK(15),
    TABLE_DELIMITER(16),
    MARKUP_PUNCTUATION(17),
    HTML_TAG(18),
    MATH_DELIMITER(19),
    MATH_CONTENT(20)
    ;

    companion object {
        private val BY_NATIVE_ID: Array<MarkdownTokenKind?> = run {
            val maxId = entries.maxOf { it.nativeId }
            Array<MarkdownTokenKind?>(maxId + 1) { null }.apply {
                for (entry in entries) {
                    this[entry.nativeId] = entry
                }
            }
        }

        fun fromNativeId(id: Int): MarkdownTokenKind? = if (id in BY_NATIVE_ID.indices) BY_NATIVE_ID[id] else null
    }
}

/**
 * Single syntax-highlighted span addressed in UTF-16 code units matching Android `CharSequence`
 * coordinates. Spans returned for a line are strictly non-overlapping and sorted ascending.
 */
data class HighlightSpan(val startUtf16: Int, val endUtf16: Int, val kind: MarkdownTokenKind) {
    init {
        require(startUtf16 >= 0) { "startUtf16 must be non-negative, got $startUtf16" }
        require(endUtf16 > startUtf16) { "endUtf16 ($endUtf16) must be > startUtf16 ($startUtf16)" }
    }
}
