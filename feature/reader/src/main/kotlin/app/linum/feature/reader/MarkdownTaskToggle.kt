package app.linum.feature.reader

/**
 * Exact 1-character UTF-16 incremental edit toggling a GFM task checkbox (`[ ]` <-> `[x]`).
 */
data class TaskToggleEdit(val startUtf16: Int, val endUtf16: Int, val replacement: String, val updatedContent: String)

/**
 * Pure, JVM-testable GFM task-checkbox source editor matching `linum-parser`'s exact `'\n'`
 * zero-based line indexing.
 *
 * Supports unordered (`-`, `*`, `+`), ordered (`1.`, `1)`), indented nested task items,
 * same-line nested list items (`- - [ ]`, `1. - [ ]`, `- > - [ ]`), and task items inside
 * nested blockquotes (`> - [ ]`), while safely returning `null` if the target line is not a
 * valid GFM task marker so user text is never corrupted.
 */
object MarkdownTaskToggle {
    private const val MAX_ORDERED_MARKER_DIGITS: Int = 9
    private const val MAX_POST_MARKER_SPACES: Int = 4

    fun computeToggle(content: String, lineIndex: Int, newChecked: Boolean): TaskToggleEdit? {
        if (lineIndex < 0) return null
        val (lineStart, lineEndExclusive) = findLineBounds(content, lineIndex) ?: return null
        val logicalEnd = if (lineEndExclusive > lineStart && content[lineEndExclusive - 1] == '\r') {
            lineEndExclusive - 1
        } else {
            lineEndExclusive
        }

        var pos = lineStart
        var sawListMarkerAfterLastQuote = false
        while (pos < logicalEnd) {
            val wsStart = pos
            var spaceCount = 0
            while (pos < logicalEnd && (content[pos] == ' ' || content[pos] == '\t')) {
                spaceCount += if (content[pos] == '\t') 4 else 1
                pos += 1
            }
            if (pos >= logicalEnd) return null

            if (sawListMarkerAfterLastQuote &&
                pos > wsStart &&
                spaceCount <= MAX_POST_MARKER_SPACES &&
                isTaskCheckboxAt(content, pos, logicalEnd)
            ) {
                return buildToggleEdit(content, stateIdx = pos + 1, newChecked = newChecked)
            }

            if (content[pos] == '>') {
                pos += 1
                sawListMarkerAfterLastQuote = false
                continue
            }

            val afterMarker = parseListMarker(content, pos, logicalEnd) ?: return null
            if (afterMarker >= logicalEnd || (content[afterMarker] != ' ' && content[afterMarker] != '\t')) {
                return null
            }
            pos = afterMarker
            sawListMarkerAfterLastQuote = true
        }
        return null
    }

    private fun isTaskCheckboxAt(content: String, pos: Int, logicalEnd: Int): Boolean {
        if (pos + 2 >= logicalEnd) return false
        if (content[pos] != '[' || content[pos + 2] != ']') return false
        val stateChar = content[pos + 1]
        if (stateChar != ' ' && stateChar != 'x' && stateChar != 'X') return false
        val afterClose = pos + 3
        return afterClose == logicalEnd || content[afterClose] == ' ' || content[afterClose] == '\t'
    }

    private fun buildToggleEdit(content: String, stateIdx: Int, newChecked: Boolean): TaskToggleEdit? {
        val currentChecked = content[stateIdx] == 'x' || content[stateIdx] == 'X'
        if (currentChecked == newChecked) return null
        val replacement = if (newChecked) "x" else " "
        val updated = StringBuilder(content.length)
            .append(content, 0, stateIdx)
            .append(replacement)
            .append(content, stateIdx + 1, content.length)
            .toString()
        return TaskToggleEdit(
            startUtf16 = stateIdx,
            endUtf16 = stateIdx + 1,
            replacement = replacement,
            updatedContent = updated
        )
    }

    private fun findLineBounds(content: String, targetLine: Int): Pair<Int, Int>? {
        var currentLine = 0
        var start = 0
        var idx = 0
        while (idx < content.length) {
            if (content[idx] == '\n') {
                if (currentLine == targetLine) {
                    return start to idx
                }
                currentLine += 1
                start = idx + 1
            }
            idx += 1
        }
        return if (currentLine == targetLine) start to content.length else null
    }

    private fun parseListMarker(content: String, start: Int, end: Int): Int? {
        if (start >= end) return null
        val ch = content[start]
        if (ch == '-' || ch == '*' || ch == '+') {
            return start + 1
        }
        if (ch in '0'..'9') {
            var pos = start
            var digits = 0
            while (pos < end && content[pos] in '0'..'9' && digits < MAX_ORDERED_MARKER_DIGITS) {
                pos += 1
                digits += 1
            }
            if (pos < end && (content[pos] == '.' || content[pos] == ')')) {
                return pos + 1
            }
        }
        return null
    }
}
