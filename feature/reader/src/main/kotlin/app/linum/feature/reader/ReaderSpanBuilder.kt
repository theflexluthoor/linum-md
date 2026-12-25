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
            }
        }

        if (searchRanges.isNotEmpty()) {
            val activeOrd = if (isActiveMatchBlock) searchHighlight.activeOccurrenceInBlock else -1
            val highlightAllActive = isActiveMatchBlock && activeOrd !in searchRanges.indices
            for (idx in searchRanges.indices) {
                val range = searchRanges[idx]
                val start = range.first.coerceIn(0, len)
                val end = (range.last + 1).coerceIn(start, len)
                if (start < end) {
                    val isActiveSpan = highlightAllActive || (isActiveMatchBlock && idx == activeOrd)
                    val bgColor = if (isActiveSpan) palette.docSearchHighlightActive else palette.docSearchHighlight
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
        }

        return builder
    }
}
