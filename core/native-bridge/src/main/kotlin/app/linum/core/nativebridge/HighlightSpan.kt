package app.linum.core.nativebridge

/**
 * Token types mirrored 1:1 with `linum_highlight::TokenKind` in Rust.
 */
enum class MarkdownTokenKind(val nativeId: Int) {
    HEADING_MARKER(1),
    HEADING_TEXT(2),
    CODE_FENCE(3),
    INLINE_CODE(4),
    BLOCK_QUOTE_MARKER(5),
    LIST_MARKER(6)
    ;

    companion object {
        fun fromNativeId(id: Int): MarkdownTokenKind? = entries.firstOrNull { it.nativeId == id }
    }
}

/**
 * Highlight span addressed in UTF-16 code units matching Android `CharSequence` coordinates.
 */
data class HighlightSpan(val startUtf16: Int, val endUtf16: Int, val kind: MarkdownTokenKind)

/**
 * Decodes flat `[startUtf16, endUtf16, tokenKind, ...]` triples emitted by `linum-jni`.
 */
object FlatSpanDecoder {
    private const val STRIDE: Int = 3

    fun decode(raw: IntArray): List<HighlightSpan> {
        if (raw.size < STRIDE) return emptyList()
        val count = raw.size / STRIDE
        val result = ArrayList<HighlightSpan>(count)
        var i = 0
        while (i + 2 < raw.size) {
            val start = raw[i]
            val end = raw[i + 1]
            val kind = MarkdownTokenKind.fromNativeId(raw[i + 2])
            if (kind != null && start >= 0 && end > start) {
                result.add(HighlightSpan(startUtf16 = start, endUtf16 = end, kind = kind))
            }
            i += STRIDE
        }
        return result
    }
}
