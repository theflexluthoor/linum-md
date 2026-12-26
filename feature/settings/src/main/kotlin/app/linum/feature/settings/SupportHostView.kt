package app.linum.feature.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * Callbacks emitted by [SupportHostView] when the user opens or copies the voluntary support link.
 */
interface SupportCallbacks {
    fun onOpenSupportLink(url: String)
    fun onCopySupportLink(url: String)
}

/**
 * Minimalist, clutter-free native voluntary support screen styled in Linum app chrome
 * (*Noble Sage Linen* day / *Deep Pine* night).
 *
 * Displays only the warm headline, the transparent clickable support URL with Open / Copy actions,
 * and a clear parenthetical note stating that Linum MD is completely free and voluntary support is
 * available from Russia only. Uses zero network permissions (`Intent.ACTION_VIEW` delegates opening
 * the link to the user's external browser).
 */
class SupportHostView(container: ViewGroup, supportUrl: String, private val callbacks: SupportCallbacks) {

    private val context: Context = container.context
    private val palette = SettingsThemePalette.fromContext(context)
    private val normalizedUrl: String? = SupportUrlFormatter.normalizeHttpsUrl(supportUrl)

    private var insetLeftPx: Int = 0
    private var insetRightPx: Int = 0
    private var insetBottomPx: Int = 0
    private var copyButtonView: TextView? = null
    private val resetCopyLabelRunnable = Runnable {
        resetCopiedFeedback()
    }

    private val contentColumn: CenteredColumnLayout = CenteredColumnLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )
        orientation = LinearLayout.VERTICAL
        buildCard(this)
    }

    private val scrollView: ScrollView = ScrollView(context).apply {
        id = R.id.support_scroll_view
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(palette.chromeSurface)
        clipToPadding = false
        isVerticalScrollBarEnabled = true
        addView(contentColumn)
    }

    val root: View
        get() = scrollView

    val isAvailable: Boolean
        get() = normalizedUrl != null

    init {
        applyPadding()
        scrollView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                resetCopiedFeedback()
            }
        })
        container.addView(scrollView)
    }

    /**
     * Briefly swaps the copy button caption to "Copied" and emits a polite live-region update so
     * every Android ROM and screen reader provides clear confirmation.
     */
    fun showCopiedFeedback() {
        val button = copyButtonView ?: return
        scrollView.removeCallbacks(resetCopyLabelRunnable)
        button.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        button.setText(R.string.support_action_copied)
        scrollView.postDelayed(resetCopyLabelRunnable, COPIED_FEEDBACK_DURATION_MS)
    }

    /**
     * Cancels any pending copied-state timer and restores the default copy button label quietly.
     */
    fun resetCopiedFeedback() {
        scrollView.removeCallbacks(resetCopyLabelRunnable)
        val button = copyButtonView ?: return
        button.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        button.setText(R.string.support_action_copy)
    }

    /**
     * Applies edge-to-edge system bar and display cutout insets cleanly to the scrollable column.
     */
    fun applyInsets(leftPx: Int, rightPx: Int, bottomPx: Int) {
        insetLeftPx = leftPx
        insetRightPx = rightPx
        insetBottomPx = bottomPx
        applyPadding()
    }

    private fun applyPadding() {
        scrollView.setPadding(
            insetLeftPx,
            palette.dp(24f),
            insetRightPx,
            palette.dp(32f) + insetBottomPx
        )
    }

    private fun buildCard(parent: LinearLayout) {
        val url = normalizedUrl ?: return
        val card = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.VERTICAL
            setPadding(palette.dp(20f), palette.dp(20f), palette.dp(20f), palette.dp(20f))
            background = GradientDrawable().apply {
                setColor(palette.chromeSurfaceContainer)
                cornerRadius = palette.dpF(16f)
                setStroke(palette.dp(1f).coerceAtLeast(1), palette.chromeOutlineVariant)
            }
        }

        val headline = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            text = context.getString(R.string.support_headline)
            setTextColor(palette.chromeOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(0f, 1.25f)
            ViewCompat.setAccessibilityHeading(this, true)
        }

        val linkBox = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(14f)
            }
            text = SupportUrlFormatter.displayLabel(url)
            textDirection = View.TEXT_DIRECTION_LTR
            contentDescription = context.getString(R.string.support_link_cd, SupportUrlFormatter.displayLabel(url))
            typeface = Typeface.MONOSPACE
            setTextColor(palette.chromePrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(0f, 1.35f)
            minHeight = palette.dp(48f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(palette.dp(14f), palette.dp(12f), palette.dp(14f), palette.dp(12f))
            background = createPillBackground(
                fillColor = palette.chromeSurface,
                strokeColor = palette.chromeOutlineVariant,
                cornerRadiusDp = 12f
            )
            isClickable = true
            isFocusable = true
            applyButtonRole(this)
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onOpenSupportLink(url)
            }
        }

        val actionsRow = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(14f)
            }
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }

        val openButton = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            text = context.getString(R.string.support_action_open)
            gravity = Gravity.CENTER
            minHeight = palette.dp(48f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.chromeOnPrimary)
            setPadding(palette.dp(8f), palette.dp(10f), palette.dp(8f), palette.dp(10f))
            background = createPillBackground(
                fillColor = palette.chromePrimary,
                strokeColor = palette.chromePrimary,
                cornerRadiusDp = 14f,
                rippleColor = ColorUtils.setAlphaComponent(palette.chromeOnPrimary, 0x33)
            )
            isClickable = true
            isFocusable = true
            applyButtonRole(this)
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onOpenSupportLink(url)
            }
        }

        val copyButton = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = palette.dp(10f)
            }
            text = context.getString(R.string.support_action_copy)
            gravity = Gravity.CENTER
            minHeight = palette.dp(48f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.chromeOnSurface)
            setPadding(palette.dp(8f), palette.dp(10f), palette.dp(8f), palette.dp(10f))
            background = createPillBackground(
                fillColor = palette.chromeSurface,
                strokeColor = palette.chromeOutlineVariant,
                cornerRadiusDp = 14f
            )
            isClickable = true
            isFocusable = true
            applyButtonRole(this)
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onCopySupportLink(url)
            }
        }
        copyButtonView = copyButton

        actionsRow.addView(openButton)
        actionsRow.addView(copyButton)

        val disclaimer = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(16f)
            }
            text = context.getString(R.string.support_disclaimer)
            setTextColor(palette.chromeOnSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.4f)
        }

        card.addView(headline)
        card.addView(linkBox)
        card.addView(actionsRow)
        card.addView(disclaimer)
        parent.addView(card)
    }

    private fun createPillBackground(
        fillColor: Int,
        strokeColor: Int,
        cornerRadiusDp: Float,
        rippleColor: Int = palette.chromeRipple
    ): Drawable {
        val cornerRadiusPx = palette.dpF(cornerRadiusDp)
        val focusedShape = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = cornerRadiusPx
            setStroke(palette.dp(2f).coerceAtLeast(2), palette.chromeOnSurface)
        }
        val defaultShape = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = cornerRadiusPx
            setStroke(palette.dp(1f).coerceAtLeast(1), strokeColor)
        }
        val stateList = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedShape)
            addState(IntArray(0), defaultShape)
        }
        val rippleMask = GradientDrawable().apply {
            setColor(palette.chromeOnSurface)
            cornerRadius = cornerRadiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), stateList, rippleMask)
    }

    private fun applyButtonRole(view: View) {
        ViewCompat.setAccessibilityDelegate(
            view,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
        )
    }

    @SuppressLint("ViewConstructor")
    private inner class CenteredColumnLayout(context: Context) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val specWidth = MeasureSpec.getSize(widthMeasureSpec)
            val minMarginPx = palette.dp(HORIZONTAL_MARGIN_DP)
            val maxMeasurePx = palette.dp(MAX_COLUMN_WIDTH_DP)
            val targetWidth = if (specWidth > 0) {
                (specWidth - minMarginPx * 2).coerceIn(1, maxMeasurePx)
            } else {
                maxMeasurePx
            }
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(targetWidth, MeasureSpec.EXACTLY),
                heightMeasureSpec
            )
        }
    }

    private companion object {
        const val HORIZONTAL_MARGIN_DP: Float = 20f
        const val MAX_COLUMN_WIDTH_DP: Float = 560f
        const val COPIED_FEEDBACK_DURATION_MS: Long = 1500L
    }
}
