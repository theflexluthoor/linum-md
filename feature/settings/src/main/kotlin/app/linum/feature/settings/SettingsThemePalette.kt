package app.linum.feature.settings

import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import app.linum.core.designsystem.R as DesignR
import com.google.android.material.R as MaterialR

/**
 * Resolved color and density snapshot for the minimalist Linum Settings screen, combining
 * *Noble Sage Linen* / *Deep Pine* app chrome with strict Document Canvas colors for the live
 * typography preview card.
 */
internal data class SettingsThemePalette(
    @param:ColorInt val chromeSurface: Int,
    @param:ColorInt val chromeSurfaceContainer: Int,
    @param:ColorInt val chromePrimary: Int,
    @param:ColorInt val chromeOnPrimary: Int,
    @param:ColorInt val chromePrimaryContainer: Int,
    @param:ColorInt val chromeOnPrimaryContainer: Int,
    @param:ColorInt val chromeOnSurface: Int,
    @param:ColorInt val chromeOnSurfaceVariant: Int,
    @param:ColorInt val chromeOutlineVariant: Int,
    @param:ColorInt val chromeRipple: Int,
    @param:ColorInt val docBackground: Int,
    @param:ColorInt val docText: Int,
    @param:ColorInt val docDivider: Int,
    val density: Float
) {
    fun dp(value: Float): Int = (value * density + 0.5f).toInt()
    fun dpF(value: Float): Float = value * density

    companion object {
        fun fromContext(context: Context): SettingsThemePalette {
            val onSurface = resolveColor(context, MaterialR.attr.colorOnSurface, DesignR.color.linum_on_surface)
            return SettingsThemePalette(
                chromeSurface = resolveColor(context, MaterialR.attr.colorSurface, DesignR.color.linum_surface),
                chromeSurfaceContainer = resolveColor(
                    context,
                    MaterialR.attr.colorSurfaceContainer,
                    DesignR.color.linum_surface_container
                ),
                chromePrimary = resolveColor(context, MaterialR.attr.colorPrimary, DesignR.color.linum_primary),
                chromeOnPrimary = resolveColor(context, MaterialR.attr.colorOnPrimary, DesignR.color.linum_on_primary),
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
                chromeOnSurface = onSurface,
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
                chromeRipple = ColorUtils.setAlphaComponent(onSurface, 0x24),
                docBackground = resolveColor(
                    context,
                    DesignR.attr.linumDocBackground,
                    DesignR.color.linum_doc_background
                ),
                docText = resolveColor(context, DesignR.attr.linumDocText, DesignR.color.linum_doc_text),
                docDivider = resolveColor(context, DesignR.attr.linumDocDivider, DesignR.color.linum_doc_divider),
                density = context.resources.displayMetrics.density
            )
        }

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
