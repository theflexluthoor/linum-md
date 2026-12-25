package app.linum.feature.reader

import app.linum.core.model.SearchMatch
import app.linum.core.model.SearchOptions
import java.util.Locale

/**
 * Active search highlight descriptor applied lazily to visible rendered blocks only.
 *
 * [activeOccurrenceInBlock] identifies the zero-based match ordinal inside [activeBlockIndex]
 * so stepping through multiple occurrences inside a single block visually advances the active
 * highlight span.
 */
data class ReaderSearchHighlight(
    val query: String = "",
    val caseSensitive: Boolean = false,
    val activeBlockIndex: Int = -1,
    val activeOccurrenceInBlock: Int = -1
) {
    val isActive: Boolean
        get() = query.isNotEmpty()

    companion object {
        val EMPTY: ReaderSearchHighlight = ReaderSearchHighlight()
    }
}

/**
 * Pure, JVM-testable in-document search navigation and Unicode-accurate visible-block
 * highlight matching helpers aligned with `linum-core::search`.
 */
object ReaderSearchNavigator {
    const val DEFAULT_MAX_HIGHLIGHTS_PER_BLOCK: Int = 256

    /**
     * Selects the first match at or after [currentLineIndex] (wrapping to `0` if all matches
     * precede the current viewport), or `-1` when [matches] is empty.
     */
    fun findInitialMatchIndex(matches: List<SearchMatch>, currentLineIndex: Int): Int {
        if (matches.isEmpty()) return -1
        var low = 0
        var high = matches.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (matches[mid].lineIndex < currentLineIndex) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return if (low < matches.size) low else 0
    }

    /**
     * Selects the match index closest to [previousStartUtf16] after a small local edit (such as
     * toggling a checkbox) without jumping away from the user's current position.
     */
    fun findClosestMatchIndex(matches: List<SearchMatch>, previousStartUtf16: Int): Int {
        if (matches.isEmpty()) return -1
        var low = 0
        var high = matches.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (matches[mid].startUtf16 < previousStartUtf16) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low.coerceIn(0, matches.lastIndex)
    }

    /**
     * Computes the zero-based occurrence ordinal of [activeMatchIndex] among all matches whose
     * `lineIndex` falls inside `[blockStartLine, blockEndLine]`.
     */
    fun countActiveOccurrenceInBlock(
        matches: List<SearchMatch>,
        activeMatchIndex: Int,
        blockStartLine: Int,
        blockEndLine: Int
    ): Int {
        if (activeMatchIndex !in matches.indices) return -1
        val activeLine = matches[activeMatchIndex].lineIndex
        if (activeLine !in blockStartLine..blockEndLine) return -1
        var ordinal = 0
        var idx = activeMatchIndex - 1
        while (idx >= 0 && matches[idx].lineIndex >= blockStartLine) {
            ordinal += 1
            idx -= 1
        }
        return ordinal
    }

    /**
     * Advances to the next search match index with wrap-around, or `-1` when [totalCount] `<= 0`.
     */
    fun stepNext(currentIndex: Int, totalCount: Int): Int {
        if (totalCount <= 0) return -1
        if (currentIndex !in 0 until totalCount) return 0
        return (currentIndex + 1) % totalCount
    }

    /**
     * Steps to the previous search match index with wrap-around, or `-1` when [totalCount] `<= 0`.
     */
    fun stepPrevious(currentIndex: Int, totalCount: Int): Int {
        if (totalCount <= 0) return -1
        if (currentIndex !in 0 until totalCount) return totalCount - 1
        return (currentIndex - 1 + totalCount) % totalCount
    }

    /**
     * Finds non-overlapping UTF-16 highlight ranges `[start, endExclusive)` of [query] inside [text],
     * bounded by [maxMatchesPerBlock] and matching `linum-core::search`'s Unicode code-point
     * lowercase folding and char-alignment semantics (e.g., rejecting partial `'İ'` matches).
     */
    fun findHighlightRangesInText(
        text: String,
        query: String,
        caseSensitive: Boolean,
        maxMatchesPerBlock: Int = DEFAULT_MAX_HIGHLIGHTS_PER_BLOCK
    ): List<IntRange> {
        if (query.isEmpty() || text.isEmpty() || maxMatchesPerBlock <= 0) return emptyList()
        if (caseSensitive) {
            return findExactUtf16Ranges(text, query, maxMatchesPerBlock)
        }
        return findFoldedUnicodeRanges(text, query, maxMatchesPerBlock)
    }

    /**
     * Pure Kotlin literal search fallback used only if the native Rust session is unavailable
     * for the current ABI; preserves exact `'\n'` line indexing, Unicode folding parity, and
     * UTF-16 match ranges.
     */
    fun fallbackLiteralSearch(
        content: String,
        query: String,
        caseSensitive: Boolean,
        maxMatches: Int = SearchOptions.DEFAULT_MAX_MATCHES
    ): List<SearchMatch> {
        if (query.isEmpty() || content.isEmpty() || maxMatches <= 0) return emptyList()
        val ranges = findHighlightRangesInText(
            text = content,
            query = query,
            caseSensitive = caseSensitive,
            maxMatchesPerBlock = maxMatches
        )
        if (ranges.isEmpty()) return emptyList()

        val matches = ArrayList<SearchMatch>(ranges.size)
        var lineIndex = 0
        var lineCursor = 0
        for (range in ranges) {
            val startUtf16 = range.first
            while (lineCursor < startUtf16) {
                if (content[lineCursor] == '\n') lineIndex += 1
                lineCursor += 1
            }
            matches.add(SearchMatch(lineIndex = lineIndex, startUtf16 = startUtf16, endUtf16 = range.last + 1))
        }
        return matches
    }

    private fun findExactUtf16Ranges(text: String, query: String, maxMatches: Int): List<IntRange> {
        val results = ArrayList<IntRange>()
        var searchFrom = 0
        while (searchFrom <= text.length - query.length && results.size < maxMatches) {
            val found = text.indexOf(query, startIndex = searchFrom, ignoreCase = false)
            if (found < 0) break
            val endExclusive = found + query.length
            results.add(found until endExclusive)
            searchFrom = endExclusive
        }
        return results
    }

    private fun findFoldedUnicodeRanges(text: String, query: String, maxMatches: Int): List<IntRange> {
        val foldedQuery = foldCodePoints(query)
        if (foldedQuery.isEmpty()) return emptyList()

        val foldedText = StringBuilder(text.length)
        val utf16Starts = IntArray(text.length * 2 + 4)
        val utf16Ends = IntArray(text.length * 2 + 4)
        val charAligned = BooleanArray(text.length * 2 + 5)

        var outLen = 0
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val cpUtf16Len = Character.charCount(cp)
            val folded = foldSingleCodePoint(cp)
            val needed = outLen + folded.length + 1
            if (needed > utf16Starts.size) {
                return findFoldedUnicodeRangesDynamic(text, foldedQuery, maxMatches)
            }
            for (k in folded.indices) {
                foldedText.append(folded[k])
                utf16Starts[outLen] = i
                utf16Ends[outLen] = i + cpUtf16Len
                charAligned[outLen] = (k == 0)
                outLen += 1
            }
            i += cpUtf16Len
        }
        charAligned[outLen] = true

        return extractAlignedRanges(
            foldedText = foldedText.toString(),
            foldedQuery = foldedQuery,
            utf16Starts = utf16Starts,
            utf16Ends = utf16Ends,
            charAligned = charAligned,
            maxMatches = maxMatches
        )
    }

    private fun findFoldedUnicodeRangesDynamic(text: String, foldedQuery: String, maxMatches: Int): List<IntRange> {
        val foldedText = StringBuilder(text.length * 2)
        val starts = ArrayList<Int>(text.length * 2)
        val ends = ArrayList<Int>(text.length * 2)
        val aligned = ArrayList<Boolean>(text.length * 2 + 1)

        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val cpUtf16Len = Character.charCount(cp)
            val folded = foldSingleCodePoint(cp)
            for (k in folded.indices) {
                foldedText.append(folded[k])
                starts.add(i)
                ends.add(i + cpUtf16Len)
                aligned.add(k == 0)
            }
            i += cpUtf16Len
        }
        aligned.add(true)

        val startsArr = IntArray(starts.size) { starts[it] }
        val endsArr = IntArray(ends.size) { ends[it] }
        val alignedArr = BooleanArray(aligned.size) { aligned[it] }
        return extractAlignedRanges(
            foldedText = foldedText.toString(),
            foldedQuery = foldedQuery,
            utf16Starts = startsArr,
            utf16Ends = endsArr,
            charAligned = alignedArr,
            maxMatches = maxMatches
        )
    }

    private fun extractAlignedRanges(
        foldedText: String,
        foldedQuery: String,
        utf16Starts: IntArray,
        utf16Ends: IntArray,
        charAligned: BooleanArray,
        maxMatches: Int
    ): List<IntRange> {
        val results = ArrayList<IntRange>()
        var searchFrom = 0
        while (searchFrom <= foldedText.length - foldedQuery.length && results.size < maxMatches) {
            val found = foldedText.indexOf(foldedQuery, startIndex = searchFrom, ignoreCase = false)
            if (found < 0) break
            val end = found + foldedQuery.length
            if (charAligned[found] && charAligned[end]) {
                val origStart = utf16Starts[found]
                val origEnd = utf16Ends[end - 1]
                results.add(origStart until origEnd)
                searchFrom = end
            } else {
                searchFrom = found + 1
            }
        }
        return results
    }

    private fun foldCodePoints(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val cp = Character.codePointAt(value, i)
            sb.append(foldSingleCodePoint(cp))
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun foldSingleCodePoint(cp: Int): String = if (cp < 0x80) {
        if (cp in 'A'.code..'Z'.code) (cp + 32).toChar().toString() else cp.toChar().toString()
    } else {
        String(Character.toChars(cp)).lowercase(Locale.ROOT)
    }
}
