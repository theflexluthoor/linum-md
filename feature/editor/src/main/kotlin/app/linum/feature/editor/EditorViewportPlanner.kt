package app.linum.feature.editor

import app.linum.core.model.HighlightSpan
import app.linum.core.model.MarkdownTokenKind

/**
 * Document-absolute UTF-16 syntax highlight span ready to be diffed and applied to an `Editable`.
 */
internal data class AbsoluteHighlightSpan(val startUtf16: Int, val endUtf16: Int, val kind: MarkdownTokenKind)

/**
 * Minimal edit plan produced by [EditorViewportPlanner.diffSpans] so untouched lines retain their
 * existing spans without invalidation or churn.
 */
internal data class SpanDiffResult(val removeIndices: IntArray, val toAdd: List<AbsoluteHighlightSpan>) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpanDiffResult) return false
        return removeIndices.contentEquals(other.removeIndices) && toAdd == other.toAdd
    }

    override fun hashCode(): Int = 31 * removeIndices.contentHashCode() + toAdd.hashCode()
}

/**
 * Pure, JVM-testable viewport window planner, coordinate projector, and live-span differ for
 * Linum MD's viewport-only Markdown syntax highlighter.
 */
internal object EditorViewportPlanner {

    const val OVERSCAN_LINES: Int = 24
    const val MAX_HIGHLIGHT_WINDOW_LINES: Int = 512

    /**
     * Computes the inclusive zero-based logical line window to request from Rust
     * `session.highlightViewport(startLine, count)`, expanding by [overscanLines] while strictly
     * staying within [maxWindowLines] and `[0, totalLineCount - 1]`.
     */
    fun computeHighlightWindow(
        firstVisibleLine: Int,
        lastVisibleLine: Int,
        totalLineCount: Int,
        overscanLines: Int = OVERSCAN_LINES,
        maxWindowLines: Int = MAX_HIGHLIGHT_WINDOW_LINES
    ): IntRange {
        if (totalLineCount <= 0 || maxWindowLines <= 0) return IntRange.EMPTY
        val lastDocLine = totalLineCount - 1
        val visFirst = firstVisibleLine.coerceIn(0, lastDocLine)
        val visLast = lastVisibleLine.coerceIn(visFirst, lastDocLine)
        val safeOverscan = overscanLines.coerceAtLeast(0)

        val visibleCount = visLast - visFirst + 1
        if (visibleCount >= maxWindowLines) {
            return visFirst..(visFirst + maxWindowLines - 1).coerceAtMost(lastDocLine)
        }

        val extraBudget = maxWindowLines - visibleCount
        val padBefore = minOf(safeOverscan, extraBudget / 2)
        val padAfter = minOf(safeOverscan, extraBudget - padBefore)

        val start = (visFirst - padBefore).coerceAtLeast(0)
        val end = (visLast + padAfter).coerceAtMost(lastDocLine)
        return start..end
    }

    /**
     * Returns `true` when the editor must query Rust for updated viewport highlights – either
     * because the buffer changed or because scrolling moved outside the cached overscan cushion.
     */
    fun shouldRefreshHighlight(
        firstVisibleLine: Int,
        lastVisibleLine: Int,
        totalLineCount: Int,
        highlightedRange: IntRange,
        bufferVersion: Long,
        highlightedVersion: Long,
        maxWindowLines: Int = MAX_HIGHLIGHT_WINDOW_LINES
    ): Boolean {
        if (totalLineCount <= 0 || maxWindowLines <= 0) return false
        if (bufferVersion != highlightedVersion || highlightedRange.isEmpty()) return true

        val lastDocLine = totalLineCount - 1
        val visFirst = firstVisibleLine.coerceIn(0, lastDocLine)
        val visLast = lastVisibleLine.coerceIn(visFirst, lastDocLine)
        val effectiveLast = minOf(visLast, visFirst + maxWindowLines - 1)
        return visFirst < highlightedRange.first || effectiveLast > highlightedRange.last
    }

    /**
     * Projects per-line relative UTF-16 spans returned by `DocumentSession.highlightViewport` into
     * clamped document-absolute UTF-16 spans bounded strictly inside each line and `[0, textLengthUtf16]`.
     */
    fun projectToAbsoluteSpans(
        windowStartLine: Int,
        viewportLineSpans: List<List<HighlightSpan>>,
        lineIndex: EditorLineIndex,
        textLengthUtf16: Int
    ): List<AbsoluteHighlightSpan> {
        if (windowStartLine < 0 || viewportLineSpans.isEmpty() || textLengthUtf16 <= 0) {
            return emptyList()
        }
        val totalLines = lineIndex.lineCount
        val out = ArrayList<AbsoluteHighlightSpan>(viewportLineSpans.size * 2)
        for (offset in viewportLineSpans.indices) {
            val lineIdx = windowStartLine + offset
            if (lineIdx >= totalLines) break
            val lineSpans = viewportLineSpans[offset]
            if (lineSpans.isEmpty()) continue

            val lineStart = lineIndex.lineStartUtf16(lineIdx).coerceIn(0, textLengthUtf16)
            val lineEnd = lineIndex.lineEndContentUtf16(lineIdx).coerceIn(lineStart, textLengthUtf16)
            if (lineEnd <= lineStart) continue

            for (span in lineSpans) {
                val absStart = (lineStart + span.startUtf16).coerceIn(lineStart, lineEnd)
                val absEnd = (lineStart + span.endUtf16).coerceIn(absStart, lineEnd)
                if (absEnd > absStart) {
                    out.add(AbsoluteHighlightSpan(absStart, absEnd, span.kind))
                }
            }
        }
        return out
    }

    /**
     * Diffs currently attached live span coordinates (`null` entries indicate detached/collapsed spans)
     * against [desired] spans in linear time so unchanged and auto-shifted spans remain untouched.
     */
    fun diffSpans(current: List<AbsoluteHighlightSpan?>, desired: List<AbsoluteHighlightSpan>): SpanDiffResult {
        if (current.isEmpty()) {
            return SpanDiffResult(removeIndices = IntArray(0), toAdd = desired)
        }
        if (desired.isEmpty()) {
            return SpanDiffResult(
                removeIndices = IntArray(current.size) { it },
                toAdd = emptyList()
            )
        }

        val remainingDesired = HashSet<AbsoluteHighlightSpan>(desired.size * 2)
        for (span in desired) {
            remainingDesired.add(span)
        }

        val removeList = IntArray(current.size)
        var removeCount = 0
        for (idx in current.indices) {
            val live = current[idx]
            if (live != null && remainingDesired.remove(live)) {
                // Keep existing span object in place with zero Editable mutation.
            } else {
                removeList[removeCount] = idx
                removeCount += 1
            }
        }

        val toAdd = if (remainingDesired.isEmpty()) {
            emptyList()
        } else {
            val added = ArrayList<AbsoluteHighlightSpan>(remainingDesired.size)
            for (span in desired) {
                if (remainingDesired.remove(span)) {
                    added.add(span)
                }
            }
            added
        }

        return SpanDiffResult(
            removeIndices = removeList.copyOf(removeCount),
            toAdd = toAdd
        )
    }
}
