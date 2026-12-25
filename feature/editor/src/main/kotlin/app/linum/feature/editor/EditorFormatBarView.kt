package app.linum.feature.editor

import android.content.Context
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import app.linum.core.designsystem.R as DesignR

/**
 * Callbacks emitted by [EditorFormatBarView] for quick Markdown formatting and Rust Undo/Redo.
 */
interface EditorFormatBarCallbacks {
    fun onFormatAction(action: MarkdownFormatAction)
    fun onUndoRequested()
    fun onRedoRequested()
}

/**
 * Compact `48 dp` Linum chrome quick-formatting accessory bar positioned directly above the
 * keyboard in Editing mode (*Noble Sage Linen* day / *Deep Pine* night with `1 dp` top hairline).
 *
 * All buttons keep `isFocusableInTouchMode = false` so tapping formatting actions or Undo/Redo
 * never steals focus from `EditorHostView`, drops text selection, or dismisses the soft keyboard.
 */
class EditorFormatBarView(container: ViewGroup, private val callbacks: EditorFormatBarCallbacks) {

    private val context: Context = container.context
    private val palette = EditorThemePalette.fromContext(context)
    private val borderlessRippleResId: Int = resolveBorderlessRippleResId(context)

    private val undoButton: ImageButton = createToolbarButton(
        iconRes = DesignR.drawable.ic_linum_undo,
        labelRes = R.string.editor_format_undo_cd
    ) {
        callbacks.onUndoRequested()
    }

    private val redoButton: ImageButton = createToolbarButton(
        iconRes = DesignR.drawable.ic_linum_redo,
        labelRes = R.string.editor_format_redo_cd
    ) {
        callbacks.onRedoRequested()
    }

    private val rootView: LinearLayout = LinearLayout(context).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        orientation = LinearLayout.VERTICAL
        isVisible = false

        // 1 dp hairline cleanly separating the white/black Document Canvas from Linum app chrome.
        addView(
            View(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    palette.dp(1f).coerceAtLeast(1)
                )
                setBackgroundColor(palette.chromeOutlineVariant)
            }
        )

        val row = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = palette.dp(48f)
            setBackgroundColor(palette.chromeSurfaceContainer)
            setPaddingRelative(palette.dp(4f), 0, palette.dp(4f), 0)
        }

        // Pinned history controls stay reachable without horizontal scrolling.
        row.addView(undoButton)
        row.addView(redoButton)

        row.addView(
            View(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    palette.dp(1f).coerceAtLeast(1),
                    palette.dp(22f)
                ).apply {
                    marginStart = palette.dp(2f)
                    marginEnd = palette.dp(2f)
                }
                setBackgroundColor(palette.chromeOutlineVariant)
            }
        )

        val actionsStrip = LinearLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            for (item in FORMAT_ITEMS) {
                addView(
                    createToolbarButton(iconRes = item.iconRes, labelRes = item.labelRes) {
                        callbacks.onFormatAction(item.action)
                    }
                )
            }
        }

        val scrollStrip = HorizontalScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(palette.dp(16f))
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFocusable = false
            isFocusableInTouchMode = false
            addView(actionsStrip)
        }
        row.addView(scrollStrip)

        addView(row)
    }

    val root: View
        get() = rootView

    init {
        updateHistoryState(canUndo = false, canRedo = false)
        container.addView(rootView)
    }

    /**
     * Shows or hides the quick-formatting bar (shown only for writable documents in Editing mode).
     */
    fun setVisible(visible: Boolean) {
        rootView.isVisible = visible
    }

    /**
     * Updates Undo / Redo availability directly from Rust `DocumentSession` history status.
     */
    fun updateHistoryState(canUndo: Boolean, canRedo: Boolean) {
        applyEnabledVisual(undoButton, canUndo)
        applyEnabledVisual(redoButton, canRedo)
    }

    private fun applyEnabledVisual(button: ImageButton, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) ENABLED_ALPHA else DISABLED_ALPHA
    }

    private fun createToolbarButton(
        @DrawableRes iconRes: Int,
        @StringRes labelRes: Int,
        onClick: () -> Unit
    ): ImageButton {
        val label = context.getString(labelRes)
        val sizePx = palette.dp(BUTTON_SIZE_DP)
        return ImageButton(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(palette.chromeOnSurface)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = label
            TooltipCompat.setTooltipText(this, label)
            if (borderlessRippleResId != 0) {
                setBackgroundResource(borderlessRippleResId)
            } else {
                background = null
            }
            // Keep TalkBack/hardware focusable while never stealing touch focus from EditText.
            isFocusable = true
            isFocusableInTouchMode = false
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }
    }

    private data class FormatItem(
        val action: MarkdownFormatAction,
        @param:DrawableRes val iconRes: Int,
        @param:StringRes val labelRes: Int
    )

    companion object {
        private const val BUTTON_SIZE_DP: Float = 48f
        private const val ENABLED_ALPHA: Float = 1.0f
        private const val DISABLED_ALPHA: Float = 0.36f

        private val FORMAT_ITEMS: List<FormatItem> = listOf(
            FormatItem(
                MarkdownFormatAction.HEADING,
                DesignR.drawable.ic_linum_format_heading,
                R.string.editor_format_heading_cd
            ),
            FormatItem(
                MarkdownFormatAction.BOLD,
                DesignR.drawable.ic_linum_format_bold,
                R.string.editor_format_bold_cd
            ),
            FormatItem(
                MarkdownFormatAction.ITALIC,
                DesignR.drawable.ic_linum_format_italic,
                R.string.editor_format_italic_cd
            ),
            FormatItem(
                MarkdownFormatAction.BULLET_LIST,
                DesignR.drawable.ic_linum_format_list,
                R.string.editor_format_list_cd
            ),
            FormatItem(
                MarkdownFormatAction.TASK_LIST,
                DesignR.drawable.ic_linum_format_checkbox,
                R.string.editor_format_checkbox_cd
            ),
            FormatItem(
                MarkdownFormatAction.LINK,
                DesignR.drawable.ic_linum_format_link,
                R.string.editor_format_link_cd
            ),
            FormatItem(
                MarkdownFormatAction.CODE,
                DesignR.drawable.ic_linum_format_code,
                R.string.editor_format_code_cd
            ),
            FormatItem(
                MarkdownFormatAction.BLOCKQUOTE,
                DesignR.drawable.ic_linum_format_quote,
                R.string.editor_format_quote_cd
            )
        )

        private fun resolveBorderlessRippleResId(context: Context): Int {
            val tv = TypedValue()
            return if (context.theme.resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless,
                    tv,
                    true
                )
            ) {
                tv.resourceId
            } else {
                0
            }
        }
    }
}
