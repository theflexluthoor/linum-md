package app.linum.feature.editor

/**
 * Compact primitive UTF-16 logical line-offset index matching Rust `linum-core` (`ropey` LF-only
 * line splitting) 1:1.
 *
 * Lines are separated strictly on `'\n'` (`U+000A`). An empty document has `lineCount == 1` with
 * `lineStartUtf16(0) == 0`. Trailing `'\n'` terminates a line and starts a subsequent empty line,
 * mirroring `ropey::Rope::len_lines()`.
 */
internal class EditorLineIndex {

    private var lineStarts: IntArray = IntArray(INITIAL_CAPACITY)
    private var count: Int = 1

    var textLengthUtf16: Int = 0
        private set

    val lineCount: Int
        get() = count

    init {
        lineStarts[0] = 0
    }

    /**
     * Rebuilds the index in a single allocation-free linear scan over [text].
     */
    fun reset(text: CharSequence) {
        val len = text.length
        textLengthUtf16 = len
        count = 1
        lineStarts[0] = 0

        for (i in 0 until len) {
            if (text[i] == '\n') {
                ensureCapacity(count + 1)
                lineStarts[count] = i + 1
                count += 1
            }
        }
    }

    /**
     * Incrementally updates logical line offsets after replacing `[startUtf16, startUtf16 + beforeLenUtf16)`
     * with [inserted].
     */
    fun applyEdit(startUtf16: Int, beforeLenUtf16: Int, inserted: CharSequence) {
        val oldLen = textLengthUtf16
        val start = startUtf16.coerceIn(0, oldLen)
        val before = beforeLenUtf16.coerceIn(0, oldLen - start)
        val oldEnd = start + before
        val insertedLen = inserted.length
        val delta = insertedLen - before

        // Every '\n' at k inside [start, oldEnd) produced a lineStart at k + 1 in [start + 1, oldEnd].
        val firstRemovedIdx = lowerBound(start + 1).coerceAtLeast(1)
        val firstTrailingIdx = lowerBound(oldEnd + 1).coerceAtLeast(firstRemovedIdx)
        val removedLines = firstTrailingIdx - firstRemovedIdx

        // Count newlines in inserted text once so array resizing happens at most once.
        var addedLines = 0
        for (i in 0 until insertedLen) {
            if (inserted[i] == '\n') addedLines += 1
        }

        val trailingCount = count - firstTrailingIdx
        val newCount = count - removedLines + addedLines

        if (addedLines == 0 && removedLines == 0) {
            if (delta != 0) {
                for (i in firstTrailingIdx until count) {
                    lineStarts[i] += delta
                }
            }
            textLengthUtf16 = oldLen + delta
            return
        }

        ensureCapacity(newCount)

        val newTrailingIdx = firstRemovedIdx + addedLines
        if (trailingCount > 0 && newTrailingIdx != firstTrailingIdx) {
            lineStarts.copyInto(
                destination = lineStarts,
                destinationOffset = newTrailingIdx,
                startIndex = firstTrailingIdx,
                endIndex = count
            )
        }

        if (addedLines > 0) {
            var writeIdx = firstRemovedIdx
            for (i in 0 until insertedLen) {
                if (inserted[i] == '\n') {
                    lineStarts[writeIdx] = start + i + 1
                    writeIdx += 1
                }
            }
        }

        if (delta != 0) {
            for (i in newTrailingIdx until newCount) {
                lineStarts[i] += delta
            }
        }

        count = newCount
        textLengthUtf16 = oldLen + delta
    }

    /**
     * Returns the inclusive UTF-16 starting offset of zero-based [lineIndex] in `O(1)` time.
     */
    fun lineStartUtf16(lineIndex: Int): Int {
        val clamped = lineIndex.coerceIn(0, count - 1)
        return lineStarts[clamped]
    }

    /**
     * Returns the exclusive UTF-16 end offset of zero-based [lineIndex] excluding its trailing `'\n'`.
     */
    fun lineEndContentUtf16(lineIndex: Int): Int {
        val clamped = lineIndex.coerceIn(0, count - 1)
        return if (clamped + 1 < count) {
            (lineStarts[clamped + 1] - 1).coerceAtLeast(lineStarts[clamped])
        } else {
            textLengthUtf16
        }
    }

    /**
     * Resolves a UTF-16 offset to its zero-based logical line index in `O(log L)` time.
     */
    fun lineForUtf16(utf16Offset: Int): Int {
        val clamped = utf16Offset.coerceIn(0, textLengthUtf16)
        var low = 0
        var high = count - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val start = lineStarts[mid]
            if (start <= clamped) {
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return (low - 1).coerceIn(0, count - 1)
    }

    private fun lowerBound(target: Int): Int {
        var low = 1
        var high = count
        while (low < high) {
            val mid = (low + high) ushr 1
            if (lineStarts[mid] < target) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    private fun ensureCapacity(required: Int) {
        if (required <= lineStarts.size) return
        var nextCapacity = lineStarts.size.coerceAtLeast(INITIAL_CAPACITY)
        while (nextCapacity < required) {
            nextCapacity = nextCapacity * 2
        }
        lineStarts = lineStarts.copyOf(nextCapacity)
    }

    companion object {
        private const val INITIAL_CAPACITY: Int = 64
    }
}
