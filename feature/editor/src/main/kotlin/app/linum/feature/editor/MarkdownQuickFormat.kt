package app.linum.feature.editor

/**
 * Formatting actions exposed by Linum MD's compact quick-formatting bar above the keyboard.
 */
enum class MarkdownFormatAction {
    HEADING,
    BOLD,
    ITALIC,
    BULLET_LIST,
    TASK_LIST,
    LINK,
    CODE,
    BLOCKQUOTE
}

/**
 * Minimal UTF-16 incremental replacement computed by [MarkdownQuickFormat.apply] so formatting
 * updates `Editable`, `EditorLineIndex`, and the shared Rust `Rope` in `O(changed)` time.
 */
data class QuickFormatEdit(
    val replaceStartUtf16: Int,
    val replaceEndUtf16: Int,
    val replacement: String,
    val newSelectionStartUtf16: Int,
    val newSelectionEndUtf16: Int
)

/**
 * Pure, JVM-testable Markdown formatting transform engine for Linum MD's quick-formatting bar.
 *
 * Splits lines strictly on `'\n'` (`U+000A`) to maintain 1:1 offset parity with `linum-core`
 * (`ropey`), preserves `\r\n` endings on CRLF documents without splitting `\r\n` in restored
 * selections, and clamps selection bounds cleanly to UTF-16 surrogate boundaries.
 */
object MarkdownQuickFormat {

    private const val URL_PLACEHOLDER: String = "https://"
    private const val MAX_HEADING_CYCLE_LEVEL: Int = 3

    fun apply(
        text: CharSequence,
        selectionStartUtf16: Int,
        selectionEndUtf16: Int,
        action: MarkdownFormatAction
    ): QuickFormatEdit {
        val rawStart = minOf(selectionStartUtf16, selectionEndUtf16)
        val rawEnd = maxOf(selectionStartUtf16, selectionEndUtf16)
        val selStart = EditorTextDiff.clampOffsetToCharBoundary(text, rawStart, roundUp = false)
        val selEnd = EditorTextDiff.clampOffsetToCharBoundary(text, rawEnd, roundUp = true)
            .coerceAtLeast(selStart)

        return when (action) {
            MarkdownFormatAction.HEADING -> applyLineTransform(text, selStart, selEnd, LineTransformKind.HEADING)

            MarkdownFormatAction.BOLD -> applyStarDelimiter(text, selStart, selEnd, isBold = true)

            MarkdownFormatAction.ITALIC -> applyStarDelimiter(text, selStart, selEnd, isBold = false)

            MarkdownFormatAction.BULLET_LIST -> applyLineTransform(
                text,
                selStart,
                selEnd,
                LineTransformKind.BULLET_LIST
            )

            MarkdownFormatAction.TASK_LIST -> applyLineTransform(text, selStart, selEnd, LineTransformKind.TASK_LIST)

            MarkdownFormatAction.LINK -> applyLink(text, selStart, selEnd)

            MarkdownFormatAction.CODE -> applyCode(text, selStart, selEnd)

            MarkdownFormatAction.BLOCKQUOTE -> applyLineTransform(text, selStart, selEnd, LineTransformKind.BLOCKQUOTE)
        }
    }

    private fun applyStarDelimiter(text: CharSequence, selStart: Int, selEnd: Int, isBold: Boolean): QuickFormatEdit {
        val delim = if (isBold) "**" else "*"
        val d = delim.length

        val beforeStars = countConsecutiveCharBefore(text, selStart, '*')
        val afterStars = countConsecutiveCharAfter(text, selEnd, '*')
        val outerWrapped = if (isBold) {
            beforeStars >= 2 && afterStars >= 2
        } else {
            beforeStars % 2 == 1 && afterStars % 2 == 1
        }

        if (selStart == selEnd) {
            if (outerWrapped) {
                return QuickFormatEdit(
                    replaceStartUtf16 = selStart - d,
                    replaceEndUtf16 = selEnd + d,
                    replacement = "",
                    newSelectionStartUtf16 = selStart - d,
                    newSelectionEndUtf16 = selStart - d
                )
            }
            val emptyPair = "$delim$delim"
            return QuickFormatEdit(
                replaceStartUtf16 = selStart,
                replaceEndUtf16 = selEnd,
                replacement = emptyPair,
                newSelectionStartUtf16 = selStart + d,
                newSelectionEndUtf16 = selStart + d
            )
        }

        val selected = text.subSequence(selStart, selEnd).toString()
        if (outerWrapped) {
            return QuickFormatEdit(
                replaceStartUtf16 = selStart - d,
                replaceEndUtf16 = selEnd + d,
                replacement = selected,
                newSelectionStartUtf16 = selStart - d,
                newSelectionEndUtf16 = selEnd - d
            )
        }

        // Unwrap only when the selection is a single contiguous span (never spanning "**a** and **b**").
        val innerLeadStars = countLeadingChar(selected, '*')
        val innerTrailStars = countTrailingChar(selected, '*')
        val candidateInnerWrapped = if (isBold) {
            selected.length >= 4 && innerLeadStars >= 2 && innerTrailStars >= 2
        } else {
            selected.length >= 2 && innerLeadStars % 2 == 1 && innerTrailStars % 2 == 1
        }
        if (candidateInnerWrapped) {
            val unwrapped = selected.substring(d, selected.length - d)
            if (!containsSpanBreakingStars(unwrapped, isBold)) {
                return QuickFormatEdit(
                    replaceStartUtf16 = selStart,
                    replaceEndUtf16 = selEnd,
                    replacement = unwrapped,
                    newSelectionStartUtf16 = selStart,
                    newSelectionEndUtf16 = selStart + unwrapped.length
                )
            }
        }

        // Keep leading/trailing horizontal spaces outside delimiters for valid CommonMark emphasis.
        val leadWs = countLeadingHorizontalSpaces(selected)
        val trailWs = countTrailingHorizontalSpaces(selected, minIndex = leadWs)
        val coreStart = selStart + leadWs
        val coreEnd = selEnd - trailWs
        if (coreStart < coreEnd) {
            val core = selected.substring(leadWs, selected.length - trailWs)
            val wrapped = "$delim$core$delim"
            val newStart = coreStart + d
            return QuickFormatEdit(
                replaceStartUtf16 = coreStart,
                replaceEndUtf16 = coreEnd,
                replacement = wrapped,
                newSelectionStartUtf16 = newStart,
                newSelectionEndUtf16 = newStart + core.length
            )
        }

        val wrapped = "$delim$selected$delim"
        val newStart = selStart + d
        return QuickFormatEdit(
            replaceStartUtf16 = selStart,
            replaceEndUtf16 = selEnd,
            replacement = wrapped,
            newSelectionStartUtf16 = newStart,
            newSelectionEndUtf16 = newStart + selected.length
        )
    }

    private fun applyCode(text: CharSequence, selStart: Int, selEnd: Int): QuickFormatEdit {
        val len = text.length
        if (selStart == selEnd) {
            val beforeTicks = countConsecutiveCharBefore(text, selStart, '`')
            val afterTicks = countConsecutiveCharAfter(text, selEnd, '`')
            if (beforeTicks == 1 && afterTicks == 1) {
                return QuickFormatEdit(
                    replaceStartUtf16 = selStart - 1,
                    replaceEndUtf16 = selEnd + 1,
                    replacement = "",
                    newSelectionStartUtf16 = selStart - 1,
                    newSelectionEndUtf16 = selStart - 1
                )
            }
            return QuickFormatEdit(
                replaceStartUtf16 = selStart,
                replaceEndUtf16 = selEnd,
                replacement = "``",
                newSelectionStartUtf16 = selStart + 1,
                newSelectionEndUtf16 = selStart + 1
            )
        }

        val selected = text.subSequence(selStart, selEnd).toString()
        if ('\n' in selected) {
            return applyFencedCode(text, selStart, selEnd, selected)
        }

        val beforeTicks = countConsecutiveCharBefore(text, selStart, '`')
        val afterTicks = countConsecutiveCharAfter(text, selEnd, '`')
        if (beforeTicks == 1 && afterTicks == 1) {
            return QuickFormatEdit(
                replaceStartUtf16 = selStart - 1,
                replaceEndUtf16 = selEnd + 1,
                replacement = selected,
                newSelectionStartUtf16 = selStart - 1,
                newSelectionEndUtf16 = selEnd - 1
            )
        }
        if (selected.length >= 2 &&
            countLeadingChar(selected, '`') == 1 &&
            countTrailingChar(selected, '`') == 1
        ) {
            val inner = selected.substring(1, selected.length - 1)
            if ('`' !in inner) {
                return QuickFormatEdit(
                    replaceStartUtf16 = selStart,
                    replaceEndUtf16 = selEnd,
                    replacement = inner,
                    newSelectionStartUtf16 = selStart,
                    newSelectionEndUtf16 = selStart + inner.length
                )
            }
        }

        val wrapped = "`$selected`"
        return QuickFormatEdit(
            replaceStartUtf16 = selStart,
            replaceEndUtf16 = selEnd,
            replacement = wrapped,
            newSelectionStartUtf16 = selStart + 1,
            newSelectionEndUtf16 = selStart + 1 + selected.length
        )
    }

    private fun applyFencedCode(text: CharSequence, selStart: Int, selEnd: Int, selected: String): QuickFormatEdit {
        // 1. Check outer fenced code block directly enclosing [selStart, selEnd) (supports immediate 2nd-tap unwrap).
        val outerRange = findEnclosingFenceRange(text, selStart, selEnd, selected)
        if (outerRange != null) {
            val (fenceStart, fenceEnd) = outerRange
            return QuickFormatEdit(
                replaceStartUtf16 = fenceStart,
                replaceEndUtf16 = fenceEnd,
                replacement = selected,
                newSelectionStartUtf16 = fenceStart,
                newSelectionEndUtf16 = fenceStart + selected.length
            )
        }

        // 2. Check if the selection itself includes opening & closing fence lines (including language tags).
        val innerUnwrapped = unwrapInnerFenceBlock(selected)
        if (innerUnwrapped != null) {
            return QuickFormatEdit(
                replaceStartUtf16 = selStart,
                replaceEndUtf16 = selEnd,
                replacement = innerUnwrapped,
                newSelectionStartUtf16 = selStart,
                newSelectionEndUtf16 = selStart + innerUnwrapped.length
            )
        }

        // 3. Wrap cleanly preserving document line-ending style (CRLF vs LF).
        val nl = detectLineEnding(text)
        val len = text.length
        val needsLeadingNl = selStart > 0 && text[selStart - 1] != '\n'
        val atLineEnd = selEnd >= len ||
            text[selEnd] == '\n' ||
            (text[selEnd] == '\r' && selEnd + 1 < len && text[selEnd + 1] == '\n')
        val needsTrailingNl = !atLineEnd

        val prefix = (if (needsLeadingNl) nl else "") + "```" + nl
        val suffix = nl + "```" + (if (needsTrailingNl) nl else "")
        val wrapped = "$prefix$selected$suffix"
        return QuickFormatEdit(
            replaceStartUtf16 = selStart,
            replaceEndUtf16 = selEnd,
            replacement = wrapped,
            newSelectionStartUtf16 = selStart + prefix.length,
            newSelectionEndUtf16 = selStart + prefix.length + selected.length
        )
    }

    private fun findEnclosingFenceRange(
        text: CharSequence,
        selStart: Int,
        selEnd: Int,
        selected: String
    ): Pair<Int, Int>? {
        if (containsStandaloneClosingFenceLine(selected)) return null
        if (selStart <= 0 || text[selStart - 1] != '\n') return null

        // Opening fence line immediately before selStart.
        val openLineContentEnd = if (selStart >= 2 && text[selStart - 2] == '\r') selStart - 2 else selStart - 1
        var openLineStart = openLineContentEnd
        while (openLineStart > 0 && text[openLineStart - 1] != '\n') {
            openLineStart -= 1
        }
        val openLine = text.subSequence(openLineStart, openLineContentEnd).toString()
        if (!isOpeningFenceLine(openLine)) return null

        // Closing fence line immediately after selEnd.
        val len = text.length
        var closeLineStart = selEnd
        if (closeLineStart < len && text[closeLineStart] == '\r') closeLineStart += 1
        if (closeLineStart >= len || text[closeLineStart] != '\n') return null
        closeLineStart += 1

        var closeLineEnd = closeLineStart
        while (closeLineEnd < len && text[closeLineEnd] != '\n' && text[closeLineEnd] != '\r') {
            closeLineEnd += 1
        }
        val closeLine = text.subSequence(closeLineStart, closeLineEnd).toString()
        if (!isClosingFenceLine(closeLine)) return null

        return openLineStart to closeLineEnd
    }

    private fun unwrapInnerFenceBlock(selected: String): String? {
        val firstNl = selected.indexOf('\n')
        val lastNl = selected.lastIndexOf('\n')
        if (firstNl < 0 || lastNl <= firstNl) return null

        val openLine = selected.substring(0, firstNl).trimEnd('\r')
        val closeLine = selected.substring(lastNl + 1).trimEnd('\r')
        if (!isOpeningFenceLine(openLine) || !isClosingFenceLine(closeLine)) return null

        val innerEnd = if (lastNl > firstNl + 1 && selected[lastNl - 1] == '\r') lastNl - 1 else lastNl
        val inner = selected.substring(firstNl + 1, innerEnd)
        if (containsStandaloneClosingFenceLine(inner)) return null
        return inner
    }

    private fun isOpeningFenceLine(line: String): Boolean {
        val trimmedLeft = trimUpToThreeSpaces(line)
        if (!trimmedLeft.startsWith("```")) return false
        val info = trimmedLeft.substring(3)
        return '`' !in info
    }

    private fun isClosingFenceLine(line: String): Boolean {
        val trimmedLeft = trimUpToThreeSpaces(line)
        return trimmedLeft.startsWith("```") && trimmedLeft.substring(3).all { it == ' ' || it == '\t' }
    }

    private fun containsStandaloneClosingFenceLine(content: String): Boolean =
        content.split('\n').any { isClosingFenceLine(it.trimEnd('\r')) }

    private fun trimUpToThreeSpaces(line: String): String {
        var i = 0
        while (i < line.length && i < 3 && line[i] == ' ') i += 1
        return line.substring(i)
    }

    private fun detectLineEnding(text: CharSequence): String {
        for (i in 0 until text.length) {
            if (text[i] == '\n') {
                return if (i > 0 && text[i - 1] == '\r') "\r\n" else "\n"
            }
        }
        return "\n"
    }

    private fun applyLink(text: CharSequence, selStart: Int, selEnd: Int): QuickFormatEdit {
        if (selStart == selEnd) {
            val snippet = "[]($URL_PLACEHOLDER)"
            return QuickFormatEdit(
                replaceStartUtf16 = selStart,
                replaceEndUtf16 = selEnd,
                replacement = snippet,
                newSelectionStartUtf16 = selStart + 1,
                newSelectionEndUtf16 = selStart + 1
            )
        }

        val selected = text.subSequence(selStart, selEnd).toString()

        // Guard against double-tapping Link while the freshly inserted "https://" placeholder is highlighted.
        if (selected == URL_PLACEHOLDER &&
            selStart > 0 &&
            selEnd < text.length &&
            text[selStart - 1] == '(' &&
            text[selEnd] == ')'
        ) {
            return QuickFormatEdit(
                replaceStartUtf16 = selStart,
                replaceEndUtf16 = selStart,
                replacement = "",
                newSelectionStartUtf16 = selStart,
                newSelectionEndUtf16 = selEnd
            )
        }

        // Preserve leading/trailing horizontal spaces outside the Markdown link syntax.
        val leadWs = countLeadingHorizontalSpaces(selected)
        val trailWs = countTrailingHorizontalSpaces(selected, minIndex = leadWs)
        val coreStart = selStart + leadWs
        val coreEnd = selEnd - trailWs
        if (coreStart >= coreEnd) {
            val snippet = "[]($URL_PLACEHOLDER)"
            return QuickFormatEdit(
                replaceStartUtf16 = selStart,
                replaceEndUtf16 = selEnd,
                replacement = snippet,
                newSelectionStartUtf16 = selStart + 1,
                newSelectionEndUtf16 = selStart + 1
            )
        }

        val core = selected.substring(leadWs, selected.length - trailWs)
        return if (isConcreteUrl(core)) {
            val snippet = "[]($core)"
            QuickFormatEdit(
                replaceStartUtf16 = coreStart,
                replaceEndUtf16 = coreEnd,
                replacement = snippet,
                newSelectionStartUtf16 = coreStart + 1,
                newSelectionEndUtf16 = coreStart + 1
            )
        } else {
            val snippet = "[$core]($URL_PLACEHOLDER)"
            val urlStart = coreStart + core.length + 3
            QuickFormatEdit(
                replaceStartUtf16 = coreStart,
                replaceEndUtf16 = coreEnd,
                replacement = snippet,
                newSelectionStartUtf16 = urlStart,
                newSelectionEndUtf16 = urlStart + URL_PLACEHOLDER.length
            )
        }
    }

    private fun isConcreteUrl(value: String): Boolean {
        if (value.any { it.isWhitespace() }) return false
        return when {
            value.startsWith("https://", ignoreCase = true) -> value.length > 8
            value.startsWith("http://", ignoreCase = true) -> value.length > 7
            value.startsWith("mailto:", ignoreCase = true) -> value.length > 7
            else -> false
        }
    }

    private enum class LineTransformKind {
        HEADING,
        BULLET_LIST,
        TASK_LIST,
        BLOCKQUOTE
    }

    private fun applyLineTransform(
        text: CharSequence,
        selStart: Int,
        selEnd: Int,
        kind: LineTransformKind
    ): QuickFormatEdit {
        val len = text.length
        var blockStart = selStart
        while (blockStart > 0 && text[blockStart - 1] != '\n') {
            blockStart -= 1
        }

        val effectiveEnd = if (selEnd > selStart && text[selEnd - 1] == '\n') {
            selEnd - 1
        } else {
            selEnd
        }
        var blockEnd = effectiveEnd
        while (blockEnd < len && text[blockEnd] != '\n') {
            blockEnd += 1
        }

        val rawBlock = text.subSequence(blockStart, blockEnd).toString()
        val rawLines = rawBlock.split('\n')
        val hasMultiNonBlank = rawLines.size > 1 && rawLines.any { it.trimEnd('\r').isNotBlank() }

        val targetIndices = if (hasMultiNonBlank) {
            rawLines.indices.filter { rawLines[it].trimEnd('\r').isNotBlank() }
        } else {
            rawLines.indices.toList()
        }

        val allAlreadyMatch = when (kind) {
            LineTransformKind.HEADING -> false
            LineTransformKind.BULLET_LIST -> targetIndices.all { isPlainBulletLine(rawLines[it].trimEnd('\r')) }
            LineTransformKind.TASK_LIST -> targetIndices.all { isTaskLine(rawLines[it].trimEnd('\r')) }
            LineTransformKind.BLOCKQUOTE -> targetIndices.all { isBlockQuoteLine(rawLines[it].trimEnd('\r')) }
        }

        val targetSet = targetIndices.toHashSet()
        val transformed = ArrayList<String>(rawLines.size)
        for (i in rawLines.indices) {
            val rawLine = rawLines[i]
            if (i !in targetSet) {
                transformed.add(rawLine)
                continue
            }
            val hasCr = rawLine.endsWith('\r')
            val line = if (hasCr) rawLine.substring(0, rawLine.length - 1) else rawLine
            val next = when (kind) {
                LineTransformKind.HEADING -> cycleHeading(line)
                LineTransformKind.BULLET_LIST -> transformBulletLine(line, removeExisting = allAlreadyMatch)
                LineTransformKind.TASK_LIST -> transformTaskLine(line, removeExisting = allAlreadyMatch)
                LineTransformKind.BLOCKQUOTE -> transformBlockQuoteLine(line, removeExisting = allAlreadyMatch)
            }
            transformed.add(if (hasCr) "$next\r" else next)
        }

        val replacement = transformed.joinToString("\n")
        // Never leave restored caret/selection end between '\r' and '\n' on CRLF documents.
        val endsWithCrlfCr = replacement.endsWith('\r') && blockEnd < len && text[blockEnd] == '\n'
        val selectionCeiling = blockStart + replacement.length - if (endsWithCrlfCr) 1 else 0

        val newSelStart: Int
        val newSelEnd: Int
        if (selStart == selEnd && rawLines.size == 1) {
            val delta = replacement.length - rawBlock.length
            val shifted = (selStart + delta).coerceIn(blockStart, selectionCeiling)
            newSelStart = shifted
            newSelEnd = shifted
        } else {
            newSelStart = blockStart
            newSelEnd = selectionCeiling.coerceAtLeast(blockStart)
        }

        return QuickFormatEdit(
            replaceStartUtf16 = blockStart,
            replaceEndUtf16 = blockEnd,
            replacement = replacement,
            newSelectionStartUtf16 = newSelStart,
            newSelectionEndUtf16 = newSelEnd
        )
    }

    private fun cycleHeading(line: String): String {
        var indentEnd = 0
        while (indentEnd < line.length && indentEnd < 3 && line[indentEnd] == ' ') {
            indentEnd += 1
        }
        val indent = line.substring(0, indentEnd)
        val rest = line.substring(indentEnd)

        var hashes = 0
        while (hashes < rest.length && hashes < 6 && rest[hashes] == '#') {
            hashes += 1
        }
        val hasValidHeadingPrefix = hashes > 0 && (hashes == rest.length || rest[hashes] == ' ')
        return if (!hasValidHeadingPrefix) {
            "$indent# $rest"
        } else {
            val contentStart = if (hashes < rest.length && rest[hashes] == ' ') hashes + 1 else hashes
            val content = rest.substring(contentStart)
            if (hashes < MAX_HEADING_CYCLE_LEVEL) {
                val nextHashes = "#".repeat(hashes + 1)
                "$indent$nextHashes $content"
            } else {
                "$indent$content"
            }
        }
    }

    private fun transformBulletLine(line: String, removeExisting: Boolean): String {
        val indentLen = leadingWhitespaceCount(line)
        val indent = line.substring(0, indentLen)
        val body = line.substring(indentLen)

        if (removeExisting) {
            val bulletLen = plainBulletPrefixLength(body)
            return if (bulletLen > 0) indent + body.substring(bulletLen) else line
        }

        val taskLen = taskPrefixLength(body)
        if (taskLen > 0) {
            return "$indent- ${body.substring(taskLen)}"
        }
        val bulletLen = plainBulletPrefixLength(body)
        if (bulletLen > 0) {
            return "$indent- ${body.substring(bulletLen)}"
        }
        val orderedLen = orderedListPrefixLength(body)
        if (orderedLen > 0) {
            return "$indent- ${body.substring(orderedLen)}"
        }
        return "$indent- $body"
    }

    private fun transformTaskLine(line: String, removeExisting: Boolean): String {
        val indentLen = leadingWhitespaceCount(line)
        val indent = line.substring(0, indentLen)
        val body = line.substring(indentLen)

        val taskLen = taskPrefixLength(body)
        if (removeExisting) {
            return if (taskLen > 0) indent + body.substring(taskLen) else line
        }
        if (taskLen > 0) return line

        val bulletLen = plainBulletPrefixLength(body)
        if (bulletLen > 0) {
            return "$indent- [ ] ${body.substring(bulletLen)}"
        }
        val orderedLen = orderedListPrefixLength(body)
        if (orderedLen > 0) {
            return "$indent- [ ] ${body.substring(orderedLen)}"
        }
        return "$indent- [ ] $body"
    }

    private fun transformBlockQuoteLine(line: String, removeExisting: Boolean): String {
        val indentLen = leadingWhitespaceCount(line)
        val indent = line.substring(0, indentLen)
        val body = line.substring(indentLen)

        if (removeExisting) {
            return when {
                body.startsWith("> ") -> indent + body.substring(2)
                body.startsWith(">") -> indent + body.substring(1)
                else -> line
            }
        }
        return "$indent> $body"
    }

    private fun isPlainBulletLine(line: String): Boolean {
        val body = line.substring(leadingWhitespaceCount(line))
        return plainBulletPrefixLength(body) > 0 && taskPrefixLength(body) == 0
    }

    private fun isTaskLine(line: String): Boolean {
        val body = line.substring(leadingWhitespaceCount(line))
        return taskPrefixLength(body) > 0
    }

    private fun isBlockQuoteLine(line: String): Boolean {
        val body = line.substring(leadingWhitespaceCount(line))
        return body.startsWith(">")
    }

    private fun leadingWhitespaceCount(line: String): Int {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) {
            i += 1
        }
        return i
    }

    private fun countLeadingHorizontalSpaces(text: String): Int {
        var i = 0
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i += 1
        return i
    }

    private fun countTrailingHorizontalSpaces(text: String, minIndex: Int): Int {
        var count = 0
        var i = text.length - 1
        while (i >= minIndex && (text[i] == ' ' || text[i] == '\t')) {
            count += 1
            i -= 1
        }
        return count
    }

    private fun containsSpanBreakingStars(inner: String, isBold: Boolean): Boolean {
        if ("\n\n" in inner || "\r\n\r\n" in inner) return true
        var i = 0
        while (i < inner.length) {
            if (inner[i] == '*') {
                val start = i
                while (i < inner.length && inner[i] == '*') i += 1
                val runLen = i - start
                if (isBold && runLen >= 2) return true
                if (!isBold && runLen % 2 == 1) return true
            } else {
                i += 1
            }
        }
        return false
    }

    private fun plainBulletPrefixLength(body: String): Int =
        if (body.length >= 2 && (body[0] == '-' || body[0] == '*' || body[0] == '+') && body[1] == ' ') {
            2
        } else {
            0
        }

    private fun orderedListPrefixLength(body: String): Int {
        var i = 0
        while (i < body.length && i < 9 && body[i] in '0'..'9') {
            i += 1
        }
        if (i == 0 || i + 1 >= body.length) return 0
        return if ((body[i] == '.' || body[i] == ')') && body[i + 1] == ' ') i + 2 else 0
    }

    private fun taskPrefixLength(body: String): Int {
        val markerLen = plainBulletPrefixLength(body).takeIf { it > 0 } ?: orderedListPrefixLength(body)
        if (markerLen == 0) return 0
        if (body.length < markerLen + 3) return 0
        if (body[markerLen] != '[' || body[markerLen + 2] != ']') return 0
        val stateChar = body[markerLen + 1]
        if (stateChar != ' ' && stateChar != 'x' && stateChar != 'X') return 0
        val afterBracket = markerLen + 3
        return when {
            afterBracket == body.length -> afterBracket
            body[afterBracket] == ' ' -> afterBracket + 1
            else -> 0
        }
    }

    private fun countConsecutiveCharBefore(text: CharSequence, index: Int, target: Char): Int {
        var count = 0
        var i = index - 1
        while (i >= 0 && text[i] == target) {
            count += 1
            i -= 1
        }
        return count
    }

    private fun countConsecutiveCharAfter(text: CharSequence, index: Int, target: Char): Int {
        var count = 0
        var i = index
        while (i < text.length && text[i] == target) {
            count += 1
            i += 1
        }
        return count
    }

    private fun countLeadingChar(text: String, target: Char): Int {
        var count = 0
        while (count < text.length && text[count] == target) count += 1
        return count
    }

    private fun countTrailingChar(text: String, target: Char): Int {
        var count = 0
        var i = text.length - 1
        while (i >= 0 && text[i] == target) {
            count += 1
            i -= 1
        }
        return count
    }
}
