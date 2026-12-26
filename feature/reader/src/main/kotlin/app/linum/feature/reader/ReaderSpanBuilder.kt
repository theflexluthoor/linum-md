package app.linum.feature.reader

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import app.linum.core.model.InlineSpan
import app.linum.core.model.InlineStyle

/**
 * Converts plain UTF-16 text + [InlineSpan] slices (and optional active search match ranges)
 * into a bounds-checked [CharSequence] ready for `StaticLayout`.
 */
internal object ReaderSpanBuilder {
    private const val INLINE_CODE_SIZE_MULT: Float = 0.90f

    fun build(
        text: String,
        spans: List<InlineSpan>,
        palette: ReaderThemePalette,
        searchHighlight: ReaderSearchHighlight = ReaderSearchHighlight.EMPTY,
        isActiveMatchBlock: Boolean = false
    ): CharSequence {
        if (text.isEmpty()) return text
        val searchRanges = if (searchHighlight.isActive) {
            ReaderSearchNavigator.findHighlightRangesInText(
                text = text,
                query = searchHighlight.query,
                caseSensitive = searchHighlight.caseSensitive
            )
        } else {
            emptyList()
        }
        if (spans.isEmpty() && searchRanges.isEmpty()) return text

        val builder = SpannableStringBuilder(text)
        val len = text.length
        val activeOrd = if (isActiveMatchBlock) searchHighlight.activeOccurrenceInBlock else -1
        val highlightAllActive = isActiveMatchBlock && activeOrd !in searchRanges.indices
        val mathIntervals = ArrayList<IntRange>()

        for (span in spans) {
            val start = span.startUtf16.coerceIn(0, len)
            val end = span.endUtf16.coerceIn(start, len)
            if (start >= end) continue

            when (span.style) {
                InlineStyle.STRONG -> builder.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )

                InlineStyle.EMPHASIS -> builder.setSpan(
                    StyleSpan(Typeface.ITALIC),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )

                InlineStyle.STRIKETHROUGH -> builder.setSpan(
                    StrikethroughSpan(),
                    start,
                    end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )

                InlineStyle.CODE -> {
                    builder.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(
                        RelativeSizeSpan(INLINE_CODE_SIZE_MULT),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    builder.setSpan(
                        BackgroundColorSpan(palette.docCodeBackground),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }

                InlineStyle.LINK -> {
                    builder.setSpan(
                        ForegroundColorSpan(palette.accentPrimary),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    builder.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                InlineStyle.MATH -> {
                    val ast = span.mathAst ?: continue
                    mathIntervals.add(start until end)
                    var mathBg: Int? = null
                    var mathInk: Int? = null
                    for (idx in searchRanges.indices) {
                        val r = searchRanges[idx]
                        if (r.first < end && (r.last + 1) > start) {
                            val isActive = highlightAllActive || (isActiveMatchBlock && idx == activeOrd)
                            if (isActive) {
                                mathBg = palette.docSearchHighlightActive
                                mathInk = palette.docText
                                break
                            } else if (mathBg == null) {
                                mathBg = palette.docSearchHighlight
                            }
                        }
                    }
                    builder.setSpan(
                        InlineMathSpan(ast = ast, highlightBgColor = mathBg, inkColorOverride = mathInk),
                        start,
                        end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
        }

        if (searchRanges.isNotEmpty()) {
            for (idx in searchRanges.indices) {
                val range = searchRanges[idx]
                val rawStart = range.first.coerceIn(0, len)
                val rawEnd = (range.last + 1).coerceIn(rawStart, len)
                if (rawStart >= rawEnd) continue
                val isActiveSpan = highlightAllActive || (isActiveMatchBlock && idx == activeOrd)
                val bgColor = if (isActiveSpan) palette.docSearchHighlightActive else palette.docSearchHighlight
                // Subtract InlineMathSpan ranges so InlineMathSpan is the sole background/ink painter for math.
                applyNonMathSearchHighlight(builder, rawStart, rawEnd, mathIntervals, bgColor, isActiveSpan, palette)
            }
        }

        return builder
    }

    private fun applyNonMathSearchHighlight(
        builder: SpannableStringBuilder,
        rangeStart: Int,
        rangeEnd: Int,
        mathIntervals: List<IntRange>,
        bgColor: Int,
        isActiveSpan: Boolean,
        palette: ReaderThemePalette
    ) {
        if (mathIntervals.isEmpty()) {
            attachSearchSpans(builder, rangeStart, rangeEnd, bgColor, isActiveSpan, palette)
            return
        }
        var cursor = rangeStart
        for (math in mathIntervals) {
            val mathStart = math.first
            val mathEnd = math.last + 1
            if (mathEnd <= cursor) continue
            if (mathStart >= rangeEnd) break
            if (mathStart > cursor) {
                attachSearchSpans(builder, cursor, mathStart, bgColor, isActiveSpan, palette)
            }
            cursor = maxOf(cursor, mathEnd)
            if (cursor >= rangeEnd) return
        }
        if (cursor < rangeEnd) {
            attachSearchSpans(builder, cursor, rangeEnd, bgColor, isActiveSpan, palette)
        }
    }

    private fun attachSearchSpans(
        builder: SpannableStringBuilder,
        start: Int,
        end: Int,
        bgColor: Int,
        isActiveSpan: Boolean,
        palette: ReaderThemePalette
    ) {
        if (start >= end) return
        builder.setSpan(BackgroundColorSpan(bgColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (isActiveSpan) {
            // Guarantee WCAG AA+ contrast for active matches even inside links and blockquotes.
            builder.setSpan(
                ForegroundColorSpan(palette.docText),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }
}
