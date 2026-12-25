package app.linum.feature.reader

import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.appcompat.R as AppCompatR
import androidx.core.content.ContextCompat
import app.linum.core.designsystem.R as DesignR
import com.google.android.material.R as MaterialR

/**
 * Pre-resolved color and metric snapshot separating the strict Document Canvas
 * (`#FFFFFF`/`#000000` day paper, `#000000`/`#FFFFFF` AMOLED night) from transient Linum
 * chrome overlays such as the floating pinch-to-zoom percentage pill and TOC sheet.
 */
internal data class ReaderThemePalette(
    @param:ColorInt val docBackground: Int,
    @param:ColorInt val docText: Int,
    @param:ColorInt val docTextSecondary: Int,
    @param:ColorInt val docCodeBackground: Int,
    @param:ColorInt val docDivider: Int,
    @param:ColorInt val docSearchHighlight: Int,
    @param:ColorInt val docSearchHighlightActive: Int,
    @param:ColorInt val accentPrimary: Int,
    @param:ColorInt val chromeSurface: Int,
    @param:ColorInt val chromeSurfaceContainer: Int,
    @param:ColorInt val chromeSurfaceHigh: Int,
    @param:ColorInt val chromePrimaryContainer: Int,
    @param:ColorInt val chromeOnPrimaryContainer: Int,
    @param:ColorInt val chromeOnSurface: Int,
    @param:ColorInt val chromeOnSurfaceVariant: Int,
    @param:ColorInt val chromeOutlineVariant: Int,
    val density: Float
) {
    fun dp(value: Float): Int = (value * density + 0.5f).toInt()
    fun dpF(value: Float): Float = value * density

    companion object {
        fun fromContext(context: Context): ReaderThemePalette = ReaderThemePalette(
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
            docSearchHighlight = resolveColor(
                context,
                DesignR.attr.linumDocSearchHighlight,
                DesignR.color.linum_doc_search_highlight
            ),
            docSearchHighlightActive = resolveColor(
                context,
                DesignR.attr.linumDocSearchHighlightActive,
                DesignR.color.linum_doc_search_highlight_active
            ),
            accentPrimary = resolveColor(context, AppCompatR.attr.colorPrimary, DesignR.color.linum_primary),
            chromeSurface = resolveColor(context, MaterialR.attr.colorSurface, DesignR.color.linum_surface),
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
            chromePrimaryContainer = resolveColor(
                context,
                MaterialR.attr.colorPrimaryContainer,
                DesignR.color.linum_primary_container
            ),
            chromeOnPrimaryContainer = resolveColor(
                context,
                MaterialR.attr.colorOnPrimaryContainer,
                DesignR.color.linum_on_primary_container
            ),
            chromeOnSurface = resolveColor(context, MaterialR.attr.colorOnSurface, DesignR.color.linum_on_surface),
            chromeOnSurfaceVariant = resolveColor(
                context,
                MaterialR.attr.colorOnSurfaceVariant,
                DesignR.color.linum_on_surface_variant
            ),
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
