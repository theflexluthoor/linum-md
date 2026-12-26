package app.linum.feature.editor

import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import app.linum.core.model.MarkdownTokenKind

/**
 * Lightweight, strictly non-metric appearance span representing one Markdown syntax token inside
 * the visible editor viewport.
 *
 * Extending [CharacterStyle] + [UpdateAppearance] (never `MetricAffectingSpan`) guarantees that
 * attaching or detaching viewport syntax spans never triggers `DynamicLayout` text re-measurement,
 * vertical scroll jitter, or IME composing-region disruption.
 */
internal class EditorTokenSpan(val kind: MarkdownTokenKind, private val palette: EditorThemePalette) :
    CharacterStyle(),
    UpdateAppearance {

    override fun updateDrawState(tp: TextPaint) {
        when (kind) {
            MarkdownTokenKind.HEADING_MARKER -> {
                tp.color = palette.syntaxMarker
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.HEADING_TEXT -> {
                tp.color = palette.docText
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.CODE_FENCE -> {
                tp.color = palette.docTextSecondary
            }

            MarkdownTokenKind.CODE_FENCE_LANGUAGE -> {
                tp.color = palette.syntaxAccent
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.INLINE_CODE,
            MarkdownTokenKind.CODE_BLOCK_CONTENT -> {
                tp.color = palette.syntaxCodeText
                tp.bgColor = palette.syntaxCodeBg
            }

            MarkdownTokenKind.BLOCK_QUOTE_MARKER,
            MarkdownTokenKind.LIST_MARKER -> {
                tp.color = palette.syntaxAccent
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.TASK_MARKER -> {
                tp.color = palette.syntaxLink
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.STRONG -> {
                tp.color = palette.docText
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.EMPHASIS -> {
                tp.color = palette.docText
                tp.textSkewX = ITALIC_SKEW_X
            }

            MarkdownTokenKind.STRIKETHROUGH -> {
                tp.color = palette.docTextSecondary
                tp.isStrikeThruText = true
            }

            MarkdownTokenKind.LINK_TEXT -> {
                tp.color = palette.syntaxLink
            }

            MarkdownTokenKind.LINK_URL -> {
                tp.color = palette.syntaxLinkUrl
                tp.isUnderlineText = true
            }

            MarkdownTokenKind.THEMATIC_BREAK,
            MarkdownTokenKind.TABLE_DELIMITER -> {
                tp.color = palette.syntaxMarker
            }

            MarkdownTokenKind.MARKUP_PUNCTUATION -> {
                tp.color = palette.syntaxPunctuation
            }

            MarkdownTokenKind.HTML_TAG -> {
                tp.color = palette.syntaxHtml
            }

            MarkdownTokenKind.MATH_DELIMITER -> {
                tp.color = palette.syntaxMarker
                tp.isFakeBoldText = true
            }

            MarkdownTokenKind.MATH_CONTENT -> {
                tp.color = palette.syntaxMathText
                tp.bgColor = palette.syntaxMathBg
            }
        }
    }

    companion object {
        private const val ITALIC_SKEW_X: Float = -0.22f
    }
}
