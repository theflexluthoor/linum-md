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
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import app.linum.core.designsystem.LinumTokens
import app.linum.core.model.ColumnWidthPreference
import app.linum.core.model.EditorTypeface
import app.linum.core.model.ReaderTypeface
import app.linum.core.model.ThemePreference
import app.linum.core.model.ZoomState

/**
 * Callbacks emitted by [SettingsHostView] whenever the user updates a Linum preference.
 */
interface SettingsCallbacks {
    fun onThemeSelected(theme: ThemePreference)
    fun onZoomChanged(zoom: ZoomState)
    fun onReaderTypefaceSelected(typeface: ReaderTypeface)
    fun onEditorTypefaceSelected(typeface: EditorTypeface)
    fun onColumnWidthSelected(columnWidth: ColumnWidthPreference)
}

/**
 * Minimalist, clutter-free native Settings surface styled with Linum app chrome
 * (*Noble Sage Linen* day / *Deep Pine* night) and an inline pure-paper typography preview card.
 */
class SettingsHostView(container: ViewGroup, private val callbacks: SettingsCallbacks) {

    private val context: Context = container.context
    private val palette = SettingsThemePalette.fromContext(context)

    private val themePills = LinkedHashMap<ThemePreference, TextView>()
    private val readerFontPills = LinkedHashMap<ReaderTypeface, TextView>()
    private val editorFontPills = LinkedHashMap<EditorTypeface, TextView>()
    private val columnWidthPills = LinkedHashMap<ColumnWidthPreference, TextView>()

    private lateinit var previewHeadingText: TextView
    private lateinit var previewBodyText: TextView
    private lateinit var zoomValueText: TextView
    private lateinit var zoomDecreaseButton: TextView
    private lateinit var zoomIncreaseButton: TextView
    private lateinit var zoomResetButton: TextView
    private lateinit var aboutVersionText: TextView

    private var currentState: SettingsUiState = SettingsUiState()
    private var insetLeftPx: Int = 0
    private var insetRightPx: Int = 0
    private var insetBottomPx: Int = 0

    private val contentColumn: CenteredColumnLayout = CenteredColumnLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )
        orientation = LinearLayout.VERTICAL
        buildSections(this)
    }

    private val scrollView: ScrollView = ScrollView(context).apply {
        id = R.id.settings_scroll_view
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

    init {
        applyPadding()
        container.addView(scrollView)
        render(currentState)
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

    /**
     * Updates all visual controls and the live document preview card to match [state].
     */
    fun render(state: SettingsUiState) {
        currentState = state
        val prefs = state.preferences

        for ((option, view) in themePills) {
            styleChoicePill(view, selected = option == prefs.theme)
        }
        for ((option, view) in readerFontPills) {
            styleChoicePill(view, selected = option == prefs.readerTypeface)
        }
        for ((option, view) in editorFontPills) {
            styleChoicePill(view, selected = option == prefs.editorTypeface)
        }
        for ((option, view) in columnWidthPills) {
            styleChoicePill(view, selected = option == prefs.columnWidth)
        }

        val zoom = prefs.zoom
        val newZoomLabel = context.getString(R.string.settings_zoom_percent, zoom.toPercent())
        if (zoomValueText.text != newZoomLabel) {
            zoomValueText.text = newZoomLabel
        }
        val canEditZoom = state.preferencesLoaded
        setButtonEnabledVisual(zoomDecreaseButton, canEditZoom && SettingsZoomStepper.canStepDown(zoom))
        setButtonEnabledVisual(zoomIncreaseButton, canEditZoom && SettingsZoomStepper.canStepUp(zoom))
        setButtonEnabledVisual(zoomResetButton, canEditZoom && !SettingsZoomStepper.isDefault(zoom))

        val previewBaseTf = when (prefs.readerTypeface) {
            ReaderTypeface.SANS -> Typeface.SANS_SERIF
            ReaderTypeface.SERIF -> Typeface.SERIF
            ReaderTypeface.MONOSPACE -> Typeface.MONOSPACE
        }
        val previewBoldTf = when (prefs.readerTypeface) {
            ReaderTypeface.SANS -> BOLD_SANS
            ReaderTypeface.SERIF -> BOLD_SERIF
            ReaderTypeface.MONOSPACE -> BOLD_MONO
        }
        previewHeadingText.typeface = previewBoldTf
        previewBodyText.typeface = previewBaseTf
        val bodySp = LinumTokens.BASE_BODY_TEXT_SP * zoom.clampedScale
        previewHeadingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, (bodySp * 1.25f).coerceIn(14f, 34f))
        previewBodyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp.coerceIn(11f, 30f))

        aboutVersionText.text = formatAboutVersion(state)
    }

    private fun formatAboutVersion(state: SettingsUiState): String {
        val appVer = state.appVersionName.trim()
        if (appVer.isEmpty()) {
            return context.getString(R.string.settings_about_app_only)
        }
        return when (state.rustEngineStatus) {
            NativeEngineVersionStatus.LOADING ->
                context.getString(R.string.settings_about_version_loading, appVer)

            NativeEngineVersionStatus.UNAVAILABLE ->
                context.getString(R.string.settings_about_version_unavailable, appVer)

            NativeEngineVersionStatus.AVAILABLE -> {
                val rustVer = state.rustEngineVersion.trim()
                if (rustVer.isEmpty()) {
                    context.getString(R.string.settings_about_version_loading, appVer)
                } else {
                    context.getString(R.string.settings_about_version, appVer, rustVer)
                }
            }
        }
    }

    private fun applyPadding() {
        scrollView.setPadding(
            insetLeftPx,
            palette.dp(16f),
            insetRightPx,
            palette.dp(32f) + insetBottomPx
        )
    }

    private fun buildSections(parent: LinearLayout) {
        // 1. Appearance
        parent.addView(createSectionHeader(R.string.settings_section_appearance, topMarginDp = 0f))
        parent.addView(createFieldLabel(R.string.settings_theme_label, topMarginDp = 8f))
        parent.addView(
            createChoiceRow(
                listOf(
                    Triple(ThemePreference.SYSTEM, R.string.settings_theme_system, Typeface.SANS_SERIF),
                    Triple(ThemePreference.LIGHT, R.string.settings_theme_light, Typeface.SANS_SERIF),
                    Triple(ThemePreference.DARK, R.string.settings_theme_dark, Typeface.SANS_SERIF)
                ),
                registry = themePills
            ) { selected ->
                callbacks.onThemeSelected(selected)
            }
        )
        parent.addView(createHelperCaption(R.string.settings_theme_note))

        parent.addView(createSectionDivider())

        // 2. Typography
        parent.addView(createSectionHeader(R.string.settings_section_typography, topMarginDp = 4f))
        parent.addView(createLivePreviewCard())

        parent.addView(createFieldLabel(R.string.settings_zoom_label, topMarginDp = 16f))
        parent.addView(createZoomStepperRow())

        parent.addView(createFieldLabel(R.string.settings_reader_font_label, topMarginDp = 16f))
        parent.addView(
            createChoiceRow(
                listOf(
                    Triple(ReaderTypeface.SANS, R.string.settings_font_sans, Typeface.SANS_SERIF),
                    Triple(ReaderTypeface.SERIF, R.string.settings_font_serif, Typeface.SERIF),
                    Triple(ReaderTypeface.MONOSPACE, R.string.settings_font_mono, Typeface.MONOSPACE)
                ),
                registry = readerFontPills
            ) { selected ->
                callbacks.onReaderTypefaceSelected(selected)
            }
        )

        parent.addView(createFieldLabel(R.string.settings_editor_font_label, topMarginDp = 16f))
        parent.addView(
            createChoiceRow(
                listOf(
                    Triple(EditorTypeface.SANS, R.string.settings_editor_font_sans, Typeface.SANS_SERIF),
                    Triple(EditorTypeface.MONOSPACE, R.string.settings_editor_font_mono, Typeface.MONOSPACE)
                ),
                registry = editorFontPills
            ) { selected ->
                callbacks.onEditorTypefaceSelected(selected)
            }
        )

        parent.addView(createFieldLabel(R.string.settings_column_width_label, topMarginDp = 16f))
        parent.addView(
            createChoiceRow(
                listOf(
                    Triple(ColumnWidthPreference.COMPACT, R.string.settings_width_compact, Typeface.SANS_SERIF),
                    Triple(ColumnWidthPreference.STANDARD, R.string.settings_width_standard, Typeface.SANS_SERIF)
                ),
                registry = columnWidthPills
            ) { selected ->
                callbacks.onColumnWidthSelected(selected)
            }
        )
        parent.addView(
            createChoiceRow(
                listOf(
                    Triple(ColumnWidthPreference.WIDE, R.string.settings_width_wide, Typeface.SANS_SERIF),
                    Triple(ColumnWidthPreference.FULL, R.string.settings_width_full, Typeface.SANS_SERIF)
                ),
                registry = columnWidthPills,
                topMarginDp = 8f
            ) { selected ->
                callbacks.onColumnWidthSelected(selected)
            }
        )
        parent.addView(createHelperCaption(R.string.settings_column_width_note))

        parent.addView(createSectionDivider())

        // 3. Privacy & About
        parent.addView(createSectionHeader(R.string.settings_section_about, topMarginDp = 4f))
        parent.addView(createAboutCard())
    }

    private fun createLivePreviewCard(): View {
        val card = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(10f)
            }
            orientation = LinearLayout.VERTICAL
            setPadding(palette.dp(16f), palette.dp(14f), palette.dp(16f), palette.dp(14f))
            background = GradientDrawable().apply {
                setColor(palette.docBackground)
                cornerRadius = palette.dpF(12f)
                setStroke(palette.dp(1f).coerceAtLeast(1), palette.docDivider)
            }
        }

        previewHeadingText = TextView(context).apply {
            text = context.getString(R.string.settings_preview_heading)
            setTextColor(palette.docText)
            setLineSpacing(0f, 1.25f)
        }
        previewBodyText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(4f)
            }
            text = context.getString(R.string.settings_preview_body)
            setTextColor(palette.docText)
            setLineSpacing(0f, LinumTokens.READER_LINE_HEIGHT_MULTIPLIER)
        }

        card.addView(previewHeadingText)
        card.addView(previewBodyText)
        return card
    }

    private fun createZoomStepperRow(): View {
        val row = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(8f)
            }
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        zoomDecreaseButton = createActionPill(
            label = "−",
            contentDesc = context.getString(R.string.settings_zoom_decrease_cd),
            minWidthDp = 48f,
            textSizeSp = 18f
        ) {
            if (!currentState.preferencesLoaded) return@createActionPill
            val next = SettingsZoomStepper.stepDown(currentState.preferences.zoom)
            if (next != currentState.preferences.zoom) {
                callbacks.onZoomChanged(next)
            }
        }

        zoomValueText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            minWidth = palette.dp(68f)
            setPadding(palette.dp(6f), 0, palette.dp(6f), 0)
            gravity = Gravity.CENTER
            setTextColor(palette.chromeOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }

        zoomIncreaseButton = createActionPill(
            label = "+",
            contentDesc = context.getString(R.string.settings_zoom_increase_cd),
            minWidthDp = 48f,
            textSizeSp = 18f
        ) {
            if (!currentState.preferencesLoaded) return@createActionPill
            val next = SettingsZoomStepper.stepUp(currentState.preferences.zoom)
            if (next != currentState.preferences.zoom) {
                callbacks.onZoomChanged(next)
            }
        }

        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        zoomResetButton = createActionPill(
            label = context.getString(R.string.settings_zoom_reset),
            contentDesc = context.getString(R.string.settings_zoom_reset_cd),
            minWidthDp = 76f,
            textSizeSp = 14f
        ) {
            if (!currentState.preferencesLoaded) return@createActionPill
            if (!SettingsZoomStepper.isDefault(currentState.preferences.zoom)) {
                callbacks.onZoomChanged(ZoomState(ZoomState.DEFAULT_SCALE))
            }
        }

        row.addView(zoomDecreaseButton)
        row.addView(zoomValueText)
        row.addView(zoomIncreaseButton)
        row.addView(spacer)
        row.addView(zoomResetButton)
        return row
    }

    private fun createAboutCard(): View {
        val card = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(10f)
            }
            orientation = LinearLayout.VERTICAL
            setPadding(palette.dp(16f), palette.dp(14f), palette.dp(16f), palette.dp(14f))
            background = GradientDrawable().apply {
                setColor(palette.chromeSurfaceContainer)
                cornerRadius = palette.dpF(14f)
                setStroke(palette.dp(1f).coerceAtLeast(1), palette.chromeOutlineVariant)
            }
        }

        aboutVersionText = TextView(context).apply {
            setTextColor(palette.chromeOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val licenseText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(4f)
            }
            text = context.getString(R.string.settings_about_license)
            setTextColor(palette.chromeOnSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val privacyText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(8f)
            }
            text = context.getString(R.string.settings_about_privacy)
            setTextColor(palette.chromeOnSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setLineSpacing(0f, 1.35f)
        }

        card.addView(aboutVersionText)
        card.addView(licenseText)
        card.addView(privacyText)
        return card
    }

    private fun <T> createChoiceRow(
        items: List<Triple<T, Int, Typeface>>,
        registry: MutableMap<T, TextView>,
        topMarginDp: Float = 8f,
        onSelected: (T) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = palette.dp(topMarginDp)
            }
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        val gapPx = palette.dp(8f)
        items.forEachIndexed { index, (option, labelRes, optionTypeface) ->
            val pill = TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (index > 0) marginStart = gapPx
                }
                text = context.getString(labelRes)
                typeface = optionTypeface
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                minHeight = palette.dp(48f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(palette.dp(6f), palette.dp(8f), palette.dp(6f), palette.dp(8f))
                isClickable = true
                isFocusable = true
                applyChoiceRole(this)
                setOnClickListener { view ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onSelected(option)
                }
            }
            registry[option] = pill
            row.addView(pill)
        }
        return row
    }

    private fun createActionPill(
        label: String,
        contentDesc: String,
        minWidthDp: Float,
        textSizeSp: Float,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        text = label
        contentDescription = contentDesc
        gravity = Gravity.CENTER
        minWidth = palette.dp(minWidthDp)
        minHeight = palette.dp(48f)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(palette.chromeOnSurface)
        setPadding(palette.dp(12f), palette.dp(10f), palette.dp(12f), palette.dp(10f))
        background = createPillBackground(selected = false)
        isClickable = true
        isFocusable = true
        applyButtonRole(this)
        setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onClick()
        }
    }

    private fun styleChoicePill(view: TextView, selected: Boolean) {
        if (view.background != null && view.isSelected == selected) return
        view.isSelected = selected
        view.setTextColor(if (selected) palette.chromeOnPrimaryContainer else palette.chromeOnSurface)
        view.background = createPillBackground(selected = selected)
    }

    private fun createPillBackground(selected: Boolean): Drawable {
        val cornerRadiusPx = palette.dpF(12f)
        val fillColor = if (selected) palette.chromePrimaryContainer else palette.chromeSurfaceContainer
        val defaultStrokeWidth = if (selected) palette.dp(1.5f).coerceAtLeast(2) else palette.dp(1f).coerceAtLeast(1)
        val defaultStrokeColor = if (selected) palette.chromePrimary else palette.chromeOutlineVariant

        val focusedShape = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = cornerRadiusPx
            setStroke(palette.dp(2f).coerceAtLeast(2), palette.chromePrimary)
        }
        val defaultShape = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = cornerRadiusPx
            setStroke(defaultStrokeWidth, defaultStrokeColor)
        }
        val stateList = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedShape)
            addState(IntArray(0), defaultShape)
        }
        val rippleMask = GradientDrawable().apply {
            setColor(palette.chromeOnSurface)
            cornerRadius = cornerRadiusPx
        }
        return RippleDrawable(ColorStateList.valueOf(palette.chromeRipple), stateList, rippleMask)
    }

    private fun setButtonEnabledVisual(view: TextView, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
        view.alpha = if (enabled) 1.0f else 0.40f
    }

    private fun createSectionHeader(@StringRes titleRes: Int, topMarginDp: Float): TextView = TextView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = palette.dp(topMarginDp)
        }
        text = context.getString(titleRes)
        setTextColor(palette.chromeOnSurface)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun createFieldLabel(@StringRes labelRes: Int, topMarginDp: Float): TextView = TextView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = palette.dp(topMarginDp)
        }
        text = context.getString(labelRes)
        setTextColor(palette.chromeOnSurfaceVariant)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun createHelperCaption(@StringRes captionRes: Int): TextView = TextView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = palette.dp(8f)
        }
        text = context.getString(captionRes)
        setTextColor(palette.chromeOnSurfaceVariant)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setLineSpacing(0f, 1.35f)
    }

    private fun createSectionDivider(): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            palette.dp(1f).coerceAtLeast(1)
        ).apply {
            topMargin = palette.dp(20f)
            bottomMargin = palette.dp(16f)
        }
        setBackgroundColor(palette.chromeOutlineVariant)
    }

    private fun applyChoiceRole(view: View) {
        ViewCompat.setAccessibilityDelegate(
            view,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = RadioButton::class.java.name
                    info.isSelected = false
                    info.isCheckable = true
                    info.isChecked = host.isSelected
                }
            }
        )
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

    companion object {
        private const val HORIZONTAL_MARGIN_DP: Float = 20f
        private const val MAX_COLUMN_WIDTH_DP: Float = 680f
        private val BOLD_SANS: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        private val BOLD_SERIF: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        private val BOLD_MONO: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
}
