package app.linum.feature.reader

import app.linum.core.model.TocEntry

/**
 * Pure, JVM-testable Table of Contents navigation helpers.
 */
object ReaderTocNavigator {

    /**
     * Returns the index into [toc] of the heading section currently enclosing [currentLineIndex]
     * in `O(log n)` time, or `-1` when [toc] is empty.
     */
    fun findActiveTocIndex(toc: List<TocEntry>, currentLineIndex: Int): Int {
        if (toc.isEmpty()) return -1
        if (currentLineIndex < toc[0].startLine) return 0

        var low = 0
        var high = toc.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (toc[mid].startLine <= currentLineIndex) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return (low - 1).coerceIn(0, toc.lastIndex)
    }
}
