package app.linum.android

/**
 * Pure, `O(1)` conversion from Rust `ropey::Rope::len_lines()` (internal cursor line slots) to
 * human-facing document line counts matching POSIX `wc -l` and modern Markdown editors:
 * - Truly empty text (`""`, `0` chars) reports `0` lines (never `1`).
 * - A trailing `'\n'` terminates the final line rather than inflating the count by a phantom line
 *   (`"Hello\n"` -> `1`, `"\n"` -> `1`, `"A\nB\n"` -> `2`).
 */
internal object DocumentStatusMetrics {

    fun displayLineCount(rawRopeLineCount: Int, charCount: Int, endsWithNewline: Boolean): Int {
        if (charCount <= 0 || rawRopeLineCount <= 0) return 0
        return if (endsWithNewline) {
            (rawRopeLineCount - 1).coerceAtLeast(1)
        } else {
            rawRopeLineCount
        }
    }

    fun displayLineCountFromText(text: CharSequence): Int {
        if (text.isEmpty()) return 0
        var newlines = 0
        for (i in 0 until text.length) {
            if (text[i] == '\n') newlines += 1
        }
        return if (text[text.length - 1] == '\n') newlines else newlines + 1
    }
}
