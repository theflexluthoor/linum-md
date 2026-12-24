package app.linum.core.nativebridge

import app.linum.core.model.DocumentStatus
import app.linum.core.model.EditOutcome
import app.linum.core.model.SearchMatch

/**
 * Pure Kotlin decoders for flat primitive arrays crossing the JNI boundary from `linum-jni`.
 */
object FlatPayloadDecoders {
    private const val STATUS_FIELD_COUNT: Int = 7
    private const val EDIT_OUTCOME_FIELD_COUNT: Int = 4
    private const val UNDO_REDO_FIELD_COUNT: Int = 5
    private const val SEARCH_MATCH_STRIDE: Int = 3

    fun decodeDocumentStatus(raw: LongArray): DocumentStatus {
        require(raw.size == STATUS_FIELD_COUNT) {
            "Unexpected native status payload length: ${raw.size}"
        }
        require(raw[1] >= 0L) { "utf8Bytes must be non-negative: ${raw[1]}" }
        require(raw[4] >= 0L) { "revision must be non-negative: ${raw[4]}" }
        return DocumentStatus(
            lineCount = toNonNegativeInt("lineCount", raw[0]),
            utf8Bytes = raw[1],
            utf16Units = toNonNegativeInt("utf16Units", raw[2]),
            charCount = toNonNegativeInt("charCount", raw[3]),
            revision = raw[4],
            canUndo = raw[5] != 0L,
            canRedo = raw[6] != 0L
        )
    }

    fun decodeEditOutcome(raw: LongArray): EditOutcome {
        require(raw.size == EDIT_OUTCOME_FIELD_COUNT) {
            "Unexpected native edit outcome payload length: ${raw.size}"
        }
        require(raw[0] >= 0L) { "revision must be non-negative: ${raw[0]}" }
        return EditOutcome(
            revision = raw[0],
            cursorUtf16 = toNonNegativeInt("cursorUtf16", raw[1]),
            canUndo = raw[2] != 0L,
            canRedo = raw[3] != 0L
        )
    }

    fun decodeUndoRedoOutcome(raw: LongArray): EditOutcome? {
        require(raw.size == UNDO_REDO_FIELD_COUNT) {
            "Unexpected native undo/redo payload length: ${raw.size}"
        }
        if (raw[0] == 0L) return null
        require(raw[1] >= 0L) { "revision must be non-negative: ${raw[1]}" }
        return EditOutcome(
            revision = raw[1],
            cursorUtf16 = toNonNegativeInt("cursorUtf16", raw[2]),
            canUndo = raw[3] != 0L,
            canRedo = raw[4] != 0L
        )
    }

    fun decodeSearchMatches(raw: IntArray): List<SearchMatch> {
        require(raw.size % SEARCH_MATCH_STRIDE == 0) {
            "Unexpected search matches payload length: ${raw.size}"
        }
        if (raw.isEmpty()) return emptyList()
        val count = raw.size / SEARCH_MATCH_STRIDE
        val matches = ArrayList<SearchMatch>(count)
        var i = 0
        while (i < raw.size) {
            val lineIndex = raw[i]
            val startUtf16 = raw[i + 1]
            val endUtf16 = raw[i + 2]
            if (lineIndex >= 0 && startUtf16 >= 0 && endUtf16 > startUtf16) {
                matches.add(
                    SearchMatch(
                        lineIndex = lineIndex,
                        startUtf16 = startUtf16,
                        endUtf16 = endUtf16
                    )
                )
            }
            i += SEARCH_MATCH_STRIDE
        }
        return matches
    }

    private fun toNonNegativeInt(name: String, value: Long): Int {
        require(value >= 0L) { "$name must be non-negative: $value" }
        return value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
