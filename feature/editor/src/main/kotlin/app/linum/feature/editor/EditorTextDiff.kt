package app.linum.feature.editor

/**
 * Minimal UTF-16 incremental replacement computed between two versions of a Markdown document
 * (for example, after Rust `session.undo()` / `session.redo()`), guaranteed never to split a
 * UTF-16 surrogate pair.
 */
internal data class MinimalTextDiff(val startUtf16: Int, val oldEndUtf16: Int, val replacement: String) {
    val isNoOp: Boolean
        get() = startUtf16 == oldEndUtf16 && replacement.isEmpty()
}

/**
 * Pure, surrogate-safe common-prefix / common-suffix differ so Undo/Redo updates mutate only the
 * changed slice of `Editable`, preserving surrounding `EditorTokenSpan`s and avoiding full
 * `DynamicLayout` rebuilds and scroll jumps.
 */
internal object EditorTextDiff {

    fun computeMinimalDiff(oldText: CharSequence, newText: CharSequence): MinimalTextDiff {
        val oldLen = oldText.length
        val newLen = newText.length
        val minLen = minOf(oldLen, newLen)

        var prefix = 0
        while (prefix < minLen && oldText[prefix] == newText[prefix]) {
            prefix += 1
        }
        if (prefix == oldLen && prefix == newLen) {
            return MinimalTextDiff(startUtf16 = 0, oldEndUtf16 = 0, replacement = "")
        }

        // Never split a UTF-16 surrogate pair at the prefix boundary (e.g. "🌿" vs "🌾").
        if (prefix > 0 && (isSplitSurrogate(oldText, prefix) || isSplitSurrogate(newText, prefix))) {
            prefix -= 1
        }

        var suffix = 0
        val maxSuffix = minOf(oldLen - prefix, newLen - prefix)
        while (suffix < maxSuffix && oldText[oldLen - 1 - suffix] == newText[newLen - 1 - suffix]) {
            suffix += 1
        }

        var oldEnd = oldLen - suffix
        var newEnd = newLen - suffix
        // Never split a UTF-16 surrogate pair at the suffix boundary either.
        if (suffix > 0 && (isSplitSurrogate(oldText, oldEnd) || isSplitSurrogate(newText, newEnd))) {
            oldEnd += 1
            newEnd += 1
        }

        return MinimalTextDiff(
            startUtf16 = prefix,
            oldEndUtf16 = oldEnd,
            replacement = newText.subSequence(prefix, newEnd).toString()
        )
    }

    /**
     * Snaps a UTF-16 offset so it never lands between a high surrogate and low surrogate.
     */
    fun clampOffsetToCharBoundary(text: CharSequence, offset: Int, roundUp: Boolean): Int {
        val clamped = offset.coerceIn(0, text.length)
        if (!isSplitSurrogate(text, clamped)) return clamped
        return if (roundUp) {
            (clamped + 1).coerceAtMost(text.length)
        } else {
            (clamped - 1).coerceAtLeast(0)
        }
    }

    private fun isSplitSurrogate(text: CharSequence, index: Int): Boolean =
        index > 0 && index < text.length && text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()
}
