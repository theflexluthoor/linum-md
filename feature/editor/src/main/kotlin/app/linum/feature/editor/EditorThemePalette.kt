package app.linum.feature.editor

import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import app.linum.core.designsystem.R as DesignR
import com.google.android.material.R as MaterialR

/**
 * Pre-resolved color and metric snapshot for Editing mode, preserving the strict Document Canvas
 * (`#FFFFFF`/`#000000` day, `#000000`/`#FFFFFF` AMOLED night) alongside WCAG AA+ botanical syntax
 * tokens and transient Linum chrome controls (floating zoom pill).
 */
internal data class EditorThemePalette(
    @param:ColorInt val docBackground: Int,
    @param:ColorInt val docText: Int,
    @param:ColorInt val docTextSecondary: Int,
    @param:ColorInt val docCodeBackground: Int,
    @param:ColorInt val docDivider: Int,
    @param:ColorInt val syntaxMarker: Int,
    @param:ColorInt val syntaxAccent: Int,
    @param:ColorInt val syntaxLink: Int,
    @param:ColorInt val syntaxLinkUrl: Int,
    @param:ColorInt val syntaxCodeText: Int,
    @param:ColorInt val syntaxCodeBg: Int,
    @param:ColorInt val syntaxHtml: Int,
    @param:ColorInt val syntaxPunctuation: Int,
    @param:ColorInt val syntaxMathText: Int,
    @param:ColorInt val syntaxMathBg: Int,
    @param:ColorInt val chromeSurfaceContainer: Int,
    @param:ColorInt val chromeSurfaceHigh: Int,
    @param:ColorInt val chromeOnSurface: Int,
    @param:ColorInt val chromeOutlineVariant: Int,
    val density: Float
) {
    fun dp(value: Float): Int = (value * density + 0.5f).toInt()
    fun dpF(value: Float): Float = value * density

    companion object {
        fun fromContext(context: Context): EditorThemePalette = EditorThemePalette(
            docBackground = resolveColor(context, DesignR.attr.linumDocBackground, DesignR.color.linum_doc_background),
            docText = resolveColor(context, DesignR.attr.linumDocText, DesignR.color.linum_doc_text),
            docTextSecondary = resolveColor(
                context,
                DesignR.attr.linumDocTextSecondary,
                DesignR.color.linum_doc_text_secondary
            ),
            docCodeBackground = resolveColor(
                context,
                DesignR.attr.linumDocCodeBackground,
                DesignR.color.linum_doc_code_background
            ),
            docDivider = resolveColor(context, DesignR.attr.linumDocDivider, DesignR.color.linum_doc_divider),
            syntaxMarker = resolveColor(context, DesignR.attr.linumSyntaxMarker, DesignR.color.linum_syntax_marker),
            syntaxAccent = resolveColor(context, DesignR.attr.linumSyntaxAccent, DesignR.color.linum_syntax_accent),
            syntaxLink = resolveColor(context, DesignR.attr.linumSyntaxLink, DesignR.color.linum_syntax_link),
            syntaxLinkUrl = resolveColor(context, DesignR.attr.linumSyntaxLinkUrl, DesignR.color.linum_syntax_link_url),
            syntaxCodeText = resolveColor(
                context,
                DesignR.attr.linumSyntaxCodeText,
                DesignR.color.linum_syntax_code_text
            ),
            syntaxCodeBg = resolveColor(
                context,
                DesignR.attr.linumSyntaxCodeBg,
                DesignR.color.linum_syntax_code_bg
            ),
            syntaxHtml = resolveColor(context, DesignR.attr.linumSyntaxHtml, DesignR.color.linum_syntax_html),
            syntaxPunctuation = resolveColor(
                context,
                DesignR.attr.linumSyntaxPunctuation,
                DesignR.color.linum_syntax_punctuation
            ),
            syntaxMathText = resolveColor(
                context,
                DesignR.attr.linumSyntaxMathText,
                DesignR.color.linum_syntax_math_text
            ),
            syntaxMathBg = resolveColor(
                context,
                DesignR.attr.linumSyntaxMathBg,
                DesignR.color.linum_syntax_math_bg
            ),
            chromeSurfaceContainer = resolveColor(
                context,
                MaterialR.attr.colorSurfaceContainer,
                DesignR.color.linum_surface_container
            ),
            chromeSurfaceHigh = resolveColor(
                context,
                MaterialR.attr.colorSurfaceContainerHigh,
                DesignR.color.linum_surface_container_high
            ),
            chromeOnSurface = resolveColor(context, MaterialR.attr.colorOnSurface, DesignR.color.linum_on_surface),
            chromeOutlineVariant = resolveColor(
                context,
                MaterialR.attr.colorOutlineVariant,
                DesignR.color.linum_outline_variant
            ),
            density = context.resources.displayMetrics.density
        )

        @ColorInt
        private fun resolveColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
            val tv = TypedValue()
            if (context.theme.resolveAttribute(attr, tv, true) && tv.type != TypedValue.TYPE_NULL) {
                if (tv.resourceId != 0) {
                    return ContextCompat.getColor(context, tv.resourceId)
                }
                if (tv.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
                    return tv.data
                }
            }
            return ContextCompat.getColor(context, fallbackRes)
        }
    }
}
