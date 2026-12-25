package app.linum.feature.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.linum.core.designsystem.R as DesignR
import app.linum.core.model.TocEntry
import com.google.android.material.R as MaterialR
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * Calm Material 3 bottom sheet displaying the document's Table of Contents (`H1`–`H6`)
 * styled strictly in Linum's *Noble Sage Linen* / *Deep Pine* app chrome, respecting
 * edge-to-edge window insets, landscape expansion, RTL indentation, and active-section state.
 */
object ReaderTocSheet {

    fun show(
        context: Context,
        toc: List<TocEntry>,
        currentLineIndex: Int,
        onEntrySelected: (TocEntry) -> Unit
    ): BottomSheetDialog {
        val palette = ReaderThemePalette.fromContext(context)
        val dialog = BottomSheetDialog(context)
        val activeIndex = ReaderTocNavigator.findActiveTocIndex(toc, currentLineIndex)
        val cornerRadiusPx = palette.dpF(28f)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(palette.chromeSurface)
                cornerRadii = floatArrayOf(
                    cornerRadiusPx,
                    cornerRadiusPx,
                    cornerRadiusPx,
                    cornerRadiusPx,
                    0f,
                    0f,
                    0f,
                    0f
                )
            }
            setPadding(0, palette.dp(10f), 0, 0)
        }

        val handle = View(context).apply {
            background = GradientDrawable().apply {
                setColor(palette.chromeOutlineVariant)
                cornerRadius = palette.dpF(2f)
            }
            layoutParams = LinearLayout.LayoutParams(palette.dp(36f), palette.dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = palette.dp(8f)
            }
        }
        root.addView(handle)

        val selectableBgRes = TypedValue().also { tv ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        }.resourceId

        val titleView = TextView(context).apply {
            text = context.getString(R.string.reader_toc_title)
            setTextColor(palette.chromeOnSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

        val countBadge = TextView(context).apply {
            text = context.getString(R.string.reader_toc_count, toc.size)
            setTextColor(palette.chromeOnSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            fontFeatureSettings = "tnum"
            setPadding(palette.dp(8f), palette.dp(2f), palette.dp(8f), palette.dp(2f))
            background = GradientDrawable().apply {
                setColor(palette.chromeSurfaceHigh)
                cornerRadius = palette.dpF(10f)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = palette.dp(8f)
            }
        }

        val closeButton = ImageButton(context).apply {
            if (selectableBgRes != 0) setBackgroundResource(selectableBgRes)
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(DesignR.drawable.ic_linum_close)
            setColorFilter(palette.chromeOnSurfaceVariant)
            contentDescription = context.getString(R.string.reader_toc_close_cd)
            setOnClickListener { dialog.dismiss() }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(palette.dp(20f), palette.dp(4f), palette.dp(8f), palette.dp(8f))
            addView(titleView)
            addView(countBadge)
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(closeButton, LinearLayout.LayoutParams(palette.dp(48f), palette.dp(48f)))
        }
        root.addView(header)

        val divider = View(context).apply {
            setBackgroundColor(palette.chromeOutlineVariant)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, palette.dp(1f))
        }
        root.addView(divider)

        var listView: RecyclerView? = null
        var emptyView: TextView? = null
        val baseListPadH = palette.dp(12f)
        val baseListPadTop = palette.dp(8f)
        val baseListPadBottom = palette.dp(16f)

        if (toc.isEmpty()) {
            emptyView = TextView(context).apply {
                text = context.getString(R.string.reader_toc_empty)
                setTextColor(palette.chromeOnSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(palette.dp(24f), palette.dp(36f), palette.dp(24f), palette.dp(36f))
            }
            root.addView(emptyView)
        } else {
            val layoutManager = LinearLayoutManager(context)
            val maxHeightPx = (context.resources.displayMetrics.heightPixels * 0.60f).toInt()
                .coerceAtLeast(palette.dp(220f))
            listView = MaxHeightRecyclerView(context, maxHeightPx).apply {
                this.layoutManager = layoutManager
                clipToPadding = false
                setPadding(baseListPadH, baseListPadTop, baseListPadH, baseListPadBottom)
                adapter = TocAdapter(
                    context = context,
                    entries = toc,
                    activeIndex = activeIndex,
                    palette = palette,
                    onClick = { entry ->
                        dialog.dismiss()
                        onEntrySelected(entry)
                    }
                )
            }
            root.addView(
                listView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            // Only apply top context offset when scrolled past the first heading (avoids a top void at index 0).
            if (activeIndex > 0) {
                listView.post { layoutManager.scrollToPositionWithOffset(activeIndex, palette.dp(48f)) }
            }
        }

        val rootTopPad = root.paddingTop
        val emptyPadH = palette.dp(24f)
        val emptyPadV = palette.dp(36f)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(safe.left, rootTopPad, safe.right, 0)
            listView?.setPadding(baseListPadH, baseListPadTop, baseListPadH, baseListPadBottom + safe.bottom)
            emptyView?.setPadding(emptyPadH, emptyPadV, emptyPadH, emptyPadV + safe.bottom)
            insets
        }

        dialog.setContentView(root)
        dialog.setOnShowListener {
            // Make Material's sheet wrapper transparent so our top-rounded 28 dp chrome surface renders cleanly.
            dialog.findViewById<View>(MaterialR.id.design_bottom_sheet)?.setBackgroundColor(Color.TRANSPARENT)
            dialog.behavior.skipCollapsed = true
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        dialog.show()
        return dialog
    }

    @SuppressLint("ViewConstructor")
    private class MaxHeightRecyclerView(context: Context, private val maxHeightPx: Int) : RecyclerView(context) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthSpec, cappedHeightSpec)
        }
    }

    private class TocAdapter(
        context: Context,
        private val entries: List<TocEntry>,
        private val activeIndex: Int,
        private val palette: ReaderThemePalette,
        private val onClick: (TocEntry) -> Unit
    ) : RecyclerView.Adapter<TocAdapter.Holder>() {

        private val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private val selectableItemBgRes: Int = TypedValue().also { tv ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        }.resourceId
        private val currentSectionStateLabel: String =
            context.getString(R.string.reader_toc_current_section_state)

        override fun getItemCount(): Int = entries.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val tv = TextView(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                minHeight = palette.dp(48f)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            return Holder(tv)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = entries[position]
            val isActive = position == activeIndex
            val indentDp = 12f + (entry.headingLevel - 1).coerceIn(0, 5) * 14f

            holder.label.apply {
                text = entry.title
                contentDescription = context.getString(
                    R.string.reader_toc_heading_cd,
                    entry.headingLevel,
                    entry.title
                )
                ViewCompat.setStateDescription(this, if (isActive) currentSectionStateLabel else null)
                setPaddingRelative(palette.dp(indentDp), palette.dp(10f), palette.dp(14f), palette.dp(10f))
                setTextSize(
                    TypedValue.COMPLEX_UNIT_SP,
                    when (entry.headingLevel) {
                        1 -> 15.5f
                        2 -> 14.5f
                        else -> 13.5f
                    }
                )
                typeface = when {
                    isActive || entry.headingLevel == 1 -> Typeface.DEFAULT_BOLD
                    entry.headingLevel == 2 -> mediumTypeface
                    else -> Typeface.DEFAULT
                }
                setTextColor(
                    when {
                        isActive -> palette.chromeOnPrimaryContainer
                        entry.headingLevel <= 2 -> palette.chromeOnSurface
                        else -> palette.chromeOnSurfaceVariant
                    }
                )
                if (isActive) {
                    val activePill = GradientDrawable().apply {
                        setColor(palette.chromePrimaryContainer)
                        cornerRadius = palette.dpF(10f)
                    }
                    background = RippleDrawable(
                        ColorStateList.valueOf(palette.chromeOutlineVariant),
                        activePill,
                        null
                    )
                } else if (selectableItemBgRes != 0) {
                    setBackgroundResource(selectableItemBgRes)
                } else {
                    background = null
                }
                setOnClickListener { onClick(entry) }
            }
        }

        class Holder(val label: TextView) : RecyclerView.ViewHolder(label)
    }
}
