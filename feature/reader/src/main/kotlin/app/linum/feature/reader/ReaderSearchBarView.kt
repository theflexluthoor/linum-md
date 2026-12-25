package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import app.linum.core.designsystem.R as DesignR

/**
 * Callbacks emitted by [ReaderSearchBarView] to drive Rust-powered in-document search.
 */
interface ReaderSearchBarCallbacks {
    fun onSearchQueryChanged(query: String, caseSensitive: Boolean)
    fun onSearchSubmitted()
    fun onPreviousMatchRequested()
    fun onNextMatchRequested()
    fun onSearchClosed()
}

/**
 * Compact 2-row collapsible in-document search bar styled strictly in Linum's app chrome
 * (*Noble Sage Linen* day / *Deep Pine* night), keeping the input field spacious even on
 * narrow `360 dp` phones while providing `48 dp` accessible controls for match count,
 * case-sensitivity (`Aa`), and next/previous navigation.
 */
@SuppressLint("ViewConstructor")
class ReaderSearchBarView(container: ViewGroup, private val callbacks: ReaderSearchBarCallbacks) {

    private val context: Context = container.context
    private val palette = ReaderThemePalette.fromContext(context)
    private val imm: InputMethodManager? =
        context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    private val selectableBorderlessRes: Int = TypedValue().also { tv ->
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
    }.resourceId

    private val queryInput: EditText
    private val counterText: TextView
    private val caseToggleButton: TextView
    private val prevButton: ImageButton
    private val nextButton: ImageButton
    private val closeButton: ImageButton
    private val rootContainer: LinearLayout

    private var suppressTextWatcher: Boolean = false
    private var caseSensitive: Boolean = false
    private var showKeyboardRunnable: Runnable? = null

    val isOpen: Boolean
        get() = rootContainer.isVisible

    val currentQuery: String
        get() = queryInput.text?.toString().orEmpty()

    val isCaseSensitive: Boolean
        get() = caseSensitive

    init {
        val singleLinePasteFilter = InputFilter { source, start, end, _, _, _ ->
            var hasBreak = false
            for (i in start until end) {
                if (source[i] == '\n' || source[i] == '\r') {
                    hasBreak = true
                    break
                }
            }
            if (!hasBreak) {
                null
            } else {
                buildString(end - start) {
                    var i = start
                    while (i < end) {
                        val ch = source[i]
                        if (ch == '\r' || ch == '\n') {
                            append(' ')
                            if (ch == '\r' && i + 1 < end && source[i + 1] == '\n') i += 1
                        } else {
                            append(ch)
                        }
                        i += 1
                    }
                }
            }
        }

        queryInput = EditText(context).apply {
            background = null
            hint = context.getString(R.string.reader_search_hint)
            setTextColor(palette.chromeOnSurface)
            setHintTextColor(palette.chromeOnSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isSingleLine = true
            maxLines = 1
            filters = arrayOf(singleLinePasteFilter)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            minHeight = palette.dp(48f)
            setPaddingRelative(palette.dp(14f), palette.dp(8f), palette.dp(6f), palette.dp(8f))
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(editable: Editable?) {
                        if (suppressTextWatcher) return
                        callbacks.onSearchQueryChanged(editable?.toString().orEmpty(), caseSensitive)
                    }
                }
            )
            setOnEditorActionListener { _, actionId, event ->
                val isEnterKey = event?.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                val isSearchAction = actionId == EditorInfo.IME_ACTION_SEARCH
                if (!isSearchAction && !isEnterKey) {
                    return@setOnEditorActionListener false
                }
                // Consume both ACTION_DOWN and ACTION_UP to stop focus traversal, firing callback strictly once.
                val shouldSubmit = if (event == null) {
                    isSearchAction
                } else {
                    event.action == KeyEvent.ACTION_DOWN
                }
                if (shouldSubmit) {
                    hideKeyboard()
                    callbacks.onSearchSubmitted()
                }
                true
            }
        }

        counterText = TextView(context).apply {
            setTextColor(palette.chromeOnSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(palette.dp(14f), 0, palette.dp(8f), 0)
            isVisible = false
        }

        caseToggleButton = TextView(context).apply {
            text = "Aa"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            minimumWidth = palette.dp(48f)
            minimumHeight = palette.dp(48f)
            contentDescription = context.getString(R.string.reader_search_case_sensitive_cd)
            isClickable = true
            isFocusable = true
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                caseSensitive = !caseSensitive
                renderCaseToggleVisual()
                callbacks.onSearchQueryChanged(currentQuery, caseSensitive)
            }
        }
        renderCaseToggleVisual()

        prevButton = ImageButton(context).apply {
            if (selectableBorderlessRes != 0) setBackgroundResource(selectableBorderlessRes)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(DesignR.drawable.ic_linum_arrow_up)
            setColorFilter(palette.chromeOnSurface)
            contentDescription = context.getString(R.string.reader_search_prev_cd)
            isEnabled = false
            alpha = DISABLED_ALPHA
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onPreviousMatchRequested()
            }
        }

        nextButton = ImageButton(context).apply {
            if (selectableBorderlessRes != 0) setBackgroundResource(selectableBorderlessRes)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(DesignR.drawable.ic_linum_arrow_down)
            setColorFilter(palette.chromeOnSurface)
            contentDescription = context.getString(R.string.reader_search_next_cd)
            isEnabled = false
            alpha = DISABLED_ALPHA
            setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                callbacks.onNextMatchRequested()
            }
        }

        closeButton = ImageButton(context).apply {
            if (selectableBorderlessRes != 0) setBackgroundResource(selectableBorderlessRes)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(DesignR.drawable.ic_linum_close)
            setColorFilter(palette.chromeOnSurfaceVariant)
            contentDescription = context.getString(R.string.reader_search_close_cd)
            setOnClickListener { close(notifyCallback = true) }
        }

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.chromeSurfaceContainer)
            setPaddingRelative(0, palette.dp(2f), palette.dp(4f), 0)
            addView(queryInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(closeButton, LinearLayout.LayoutParams(palette.dp(48f), palette.dp(48f)))
        }

        val controlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.chromeSurfaceContainer)
            setPaddingRelative(0, 0, palette.dp(4f), palette.dp(2f))
            addView(
                counterText,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, palette.dp(48f))
            )
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(caseToggleButton, LinearLayout.LayoutParams(palette.dp(48f), palette.dp(48f)))
            addView(prevButton, LinearLayout.LayoutParams(palette.dp(48f), palette.dp(48f)))
            addView(nextButton, LinearLayout.LayoutParams(palette.dp(48f), palette.dp(48f)))
        }

        val hairline = View(context).apply {
            setBackgroundColor(palette.chromeOutlineVariant)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, palette.dp(1f))
        }

        rootContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isVisible = false
            addView(
                inputRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            addView(
                controlsRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            addView(hairline)
        }

        container.addView(rootContainer)
    }

    fun open(
        initialQuery: String? = null,
        initialCaseSensitive: Boolean? = null,
        requestKeyboard: Boolean = true,
        notifyInitialQuery: Boolean = true
    ) {
        if (initialCaseSensitive != null && initialCaseSensitive != caseSensitive) {
            caseSensitive = initialCaseSensitive
            renderCaseToggleVisual()
        }
        rootContainer.isVisible = true
        if (initialQuery != null && initialQuery != currentQuery) {
            suppressTextWatcher = true
            queryInput.setText(initialQuery)
            queryInput.setSelection(initialQuery.length)
            suppressTextWatcher = false
            if (notifyInitialQuery) {
                callbacks.onSearchQueryChanged(initialQuery, caseSensitive)
            }
        }
        if (requestKeyboard) {
            queryInput.requestFocus()
            cancelPendingKeyboardShow()
            val showAction = Runnable {
                showKeyboardRunnable = null
                if (isOpen && queryInput.isFocused) {
                    imm?.showSoftInput(queryInput, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            showKeyboardRunnable = showAction
            queryInput.post(showAction)
        }
    }

    fun close(notifyCallback: Boolean = true) {
        val wasOpen = rootContainer.isVisible
        cancelPendingKeyboardShow()
        hideKeyboard()
        suppressTextWatcher = true
        queryInput.setText("")
        suppressTextWatcher = false
        updateMatchCounter(activeIndexZeroBased = -1, totalMatches = 0)
        rootContainer.isVisible = false
        if (notifyCallback && wasOpen) {
            callbacks.onSearchClosed()
        }
    }

    fun clearInputFocus() {
        cancelPendingKeyboardShow()
        hideKeyboard()
    }

    fun updateMatchCounter(activeIndexZeroBased: Int, totalMatches: Int) {
        val hasQuery = currentQuery.isNotEmpty()
        counterText.isVisible = hasQuery
        if (hasQuery) {
            counterText.text = if (totalMatches > 0 && activeIndexZeroBased in 0 until totalMatches) {
                context.getString(R.string.reader_search_counter, activeIndexZeroBased + 1, totalMatches)
            } else {
                context.getString(R.string.reader_search_no_matches)
            }
        }
        val canStep = totalMatches > 0
        prevButton.isEnabled = canStep
        nextButton.isEnabled = canStep
        prevButton.alpha = if (canStep) 1f else DISABLED_ALPHA
        nextButton.alpha = if (canStep) 1f else DISABLED_ALPHA
    }

    private fun renderCaseToggleVisual() {
        caseToggleButton.isSelected = caseSensitive
        ViewCompat.setStateDescription(
            caseToggleButton,
            context.getString(if (caseSensitive) R.string.reader_search_case_on else R.string.reader_search_case_off)
        )
        if (caseSensitive) {
            caseToggleButton.setTextColor(palette.chromeOnPrimaryContainer)
            val pill = GradientDrawable().apply {
                setColor(palette.chromePrimaryContainer)
                cornerRadius = palette.dpF(10f)
            }
            val ripple = RippleDrawable(ColorStateList.valueOf(palette.chromeOutlineVariant), pill, null)
            val insetPx = palette.dp(6f)
            caseToggleButton.background = InsetDrawable(ripple, insetPx, insetPx, insetPx, insetPx)
        } else {
            caseToggleButton.setTextColor(palette.chromeOnSurfaceVariant)
            if (selectableBorderlessRes != 0) {
                caseToggleButton.setBackgroundResource(selectableBorderlessRes)
            } else {
                caseToggleButton.background = null
            }
        }
    }

    private fun cancelPendingKeyboardShow() {
        showKeyboardRunnable?.let { queryInput.removeCallbacks(it) }
        showKeyboardRunnable = null
    }

    private fun hideKeyboard() {
        queryInput.clearFocus()
        imm?.hideSoftInputFromWindow(queryInput.windowToken, 0)
    }

    private companion object {
        const val DISABLED_ALPHA: Float = 0.35f
    }
}
