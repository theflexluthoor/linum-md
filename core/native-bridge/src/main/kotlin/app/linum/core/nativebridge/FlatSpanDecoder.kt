package app.linum.core.nativebridge

import app.linum.core.model.HighlightSpan
import app.linum.core.model.MarkdownTokenKind

/**
 * Strict, bounds-checked decoder for flat `[startUtf16, endUtf16, tokenKind, ...]` triples
 * and batched viewport arrays `[lineCount, spanCount_0, start, end, kind, ..., spanCount_1, ...]`
 * emitted by `linum-jni`.
 */
object FlatSpanDecoder {
    private const val STRIDE: Int = 3
    private const val MAX_VIEWPORT_LINES: Int = 2_048
    private const val MAX_SPANS_PER_LINE: Int = 16_384

    /**
     * Strictly decodes highlight spans for a single line.
     *
     * Enforces `% 3 == 0` framing, safety span limits, and strictly ascending non-overlapping
     * UTF-16 ranges; unknown token kinds are skipped cleanly for forward compatibility.
     */
    fun decode(raw: IntArray): List<HighlightSpan> {
        require(raw.size % STRIDE == 0) {
            "Highlight span array length (${raw.size}) must be a multiple of $STRIDE"
        }
        val count = raw.size / STRIDE
        require(count <= MAX_SPANS_PER_LINE) {
            "Highlight span count ($count) exceeds safety limit ($MAX_SPANS_PER_LINE)"
        }
        if (count == 0) return emptyList()
        val result = ArrayList<HighlightSpan>(count)
        var prevEnd = 0
        var i = 0
        while (i < raw.size) {
            val start = raw[i]
            val end = raw[i + 1]
            val rawKind = raw[i + 2]
            require(start >= 0 && end > start) {
                "Invalid HighlightSpan range [$start, $end)"
            }
            require(start >= prevEnd) {
                "Overlapping or unsorted HighlightSpan [$start, $end) after previous end $prevEnd"
            }
            prevEnd = end
            val kind = MarkdownTokenKind.fromNativeId(rawKind)
            if (kind != null) {
                result.add(HighlightSpan(startUtf16 = start, endUtf16 = end, kind = kind))
            }
            i += STRIDE
        }
        return result
    }

    /**
     * Strictly decodes a batched viewport highlight payload returned by `nativeHighlightViewport`.
     *
     * Wire layout: `[lineCount, spanCount_0, start, end, kind, ..., spanCount_1, ...]`.
     * Enforces exact framing, safety caps, and ascending non-overlapping ranges per line;
     * unknown token kinds are skipped safely for forward compatibility.
     */
    fun decodeViewport(raw: IntArray): List<List<HighlightSpan>> {
        require(raw.isNotEmpty()) { "Viewport highlight payload must not be empty" }
        val lineCount = raw[0]
        require(lineCount in 0..MAX_VIEWPORT_LINES) {
            "Viewport lineCount ($lineCount) out of allowed bounds [0, $MAX_VIEWPORT_LINES]"
        }
        if (lineCount == 0) {
            require(raw.size == 1) { "Trailing ${raw.size - 1} ints after empty viewport payload" }
            return emptyList()
        }

        val lines = ArrayList<List<HighlightSpan>>(lineCount)
        var cursor = 1
        repeat(lineCount) { lineOffset ->
            require(cursor < raw.size) {
                "Truncated viewport highlight payload at line $lineOffset"
            }
            val spanCount = raw[cursor++]
            require(spanCount in 0..MAX_SPANS_PER_LINE) {
                "Line $lineOffset spanCount ($spanCount) out of allowed bounds [0, $MAX_SPANS_PER_LINE]"
            }
            val neededInts = spanCount.toLong() * STRIDE.toLong()
            require(cursor.toLong() + neededInts <= raw.size.toLong()) {
                "Truncated viewport span triples at line $lineOffset"
            }
            if (spanCount == 0) {
                lines.add(emptyList())
            } else {
                val spans = ArrayList<HighlightSpan>(spanCount)
                var prevEnd = 0
                repeat(spanCount) {
                    val start = raw[cursor]
                    val end = raw[cursor + 1]
                    val rawKind = raw[cursor + 2]
                    cursor += STRIDE
                    require(start >= 0 && end > start) {
                        "Invalid HighlightSpan range [$start, $end) at line $lineOffset"
                    }
                    require(start >= prevEnd) {
                        "Overlapping or unsorted HighlightSpan [$start, $end) at line $lineOffset"
                    }
                    prevEnd = end
                    val kind = MarkdownTokenKind.fromNativeId(rawKind)
                    if (kind != null) {
                        spans.add(HighlightSpan(startUtf16 = start, endUtf16 = end, kind = kind))
                    }
                }
                lines.add(spans)
            }
        }
        require(cursor == raw.size) {
            "Trailing ${raw.size - cursor} unread ints in viewport highlight payload"
        }
        return lines
    }
}
