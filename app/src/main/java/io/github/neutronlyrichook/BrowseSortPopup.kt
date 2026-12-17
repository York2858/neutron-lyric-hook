package io.github.neutronlyrichook

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal object BrowseSortPopup {
    data class Entry(
        val label: String,
        val selected: Boolean = false,
        val dim: Boolean = false,
        val onClick: (() -> Unit)? = null
    )

    fun show(
        activity: Activity,
        assets: HalcyonModuleAssets,
        rootView: FrameLayout,
        anchor: View,
        insetTop: Int,
        insetBottom: Int,
        entries: List<Entry?>,
        interpolator: PathInterpolator,
        dismissBrowseSortPopup: () -> Unit,
        backgroundColor: Int = PopupColors.BACKGROUND
    ): View {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()
        fun dpF(v: Float): Float = v * density
        val backdrop = FrameLayout(activity).apply {
            isClickable = true
            setOnClickListener { dismissBrowseSortPopup() }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dpF(12f)
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(backgroundColor)
            }
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val rows = ArrayList<LinearLayout>(entries.size)
        val labelViews = ArrayList<Pair<TextView, Boolean>>(entries.size)
        val dividers = ArrayList<View>(entries.size)
        val divH = (activity.resources.displayMetrics.density * 0.5f).roundToInt().coerceAtLeast(1)

        fun addDivider() {
            val div = View(activity).apply { setBackgroundColor(PopupColors.DIVIDER) }
            listCol.addView(div, LinearLayout.LayoutParams(1, divH))
            dividers.add(div)
        }

        fun addRow(
            label: String,
            selected: Boolean = false,
            dim: Boolean = false,
            clickable: Boolean = true,
            onClick: () -> Unit = {}
        ) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val vPad = if (dim) dp(9) else dp(12)
                setPadding(dp(16), vPad, dp(16), vPad)
                isClickable = clickable
                if (clickable) setOnClickListener { onClick() }
            }
            val labelTv = TextView(activity).apply {
                text = label
                typeface = if (selected) assets.sfSemibold else assets.sfRegular
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (dim) 12.5f else 15f)
                setTextColor(
                    when {
                        selected -> PopupColors.PRIMARY
                        dim -> PopupColors.SECONDARY
                        else -> PopupColors.ACTION
                    }
                )
                maxLines = if (dim) 2 else 1
                if (dim) setLineSpacing(dpF(2f), 1f)
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            row.addView(
                labelTv,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            listCol.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            rows.add(row)
            labelViews.add(labelTv to dim)
        }

        entries.forEach { entry ->
            if (entry == null) addDivider()
            else addRow(entry.label, entry.selected, entry.dim, entry.onClick != null) {
                entry.onClick?.invoke()
            }
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                listCol,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        card.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        backdrop.addView(card, cardLp)

        val anchorLoc = IntArray(2)
        val rootLoc = IntArray(2)
        anchor.getLocationInWindow(anchorLoc)
        rootView.getLocationInWindow(rootLoc)
        val anchorLeft = anchorLoc[0] - rootLoc[0]
        val anchorTop = anchorLoc[1] - rootLoc[1]
        val anchorRight = anchorLeft + anchor.width
        val anchorBottom = anchorTop + anchor.height
        val rootW = rootView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val rootH = rootView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels

        card.measure(
            View.MeasureSpec.makeMeasureSpec((rootW - dp(48)).coerceAtLeast(dp(150)), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec((rootH * 0.52f).toInt().coerceAtLeast(dp(180)), View.MeasureSpec.AT_MOST)
        )
        val maxPopupW = minOf(dp(280), (rootW - dp(32)).coerceAtLeast(dp(180)))
        val compactW = card.measuredWidth.coerceIn(dp(180), maxPopupW)

        cardLp.width = compactW
        (scroll.layoutParams as LinearLayout.LayoutParams).width = ViewGroup.LayoutParams.MATCH_PARENT
        (listCol.layoutParams as FrameLayout.LayoutParams).width = ViewGroup.LayoutParams.MATCH_PARENT
        for (r in rows) {
            r.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        for ((tv, isDim) in labelViews) {
            tv.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = if (isDim) 0 else dp(18)
            }
        }
        for (div in dividers) {
            div.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, divH)
        }

        val maxCardH = (rootH * 0.52f).toInt().coerceAtLeast(dp(180))
        card.measure(
            View.MeasureSpec.makeMeasureSpec(compactW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxCardH, View.MeasureSpec.AT_MOST)
        )
        val cardH = card.measuredHeight.coerceAtMost(maxCardH)
        cardLp.height = cardH

        val leftPx = (anchorRight - compactW).coerceIn(dp(16), (rootW - compactW - dp(16)).coerceAtLeast(dp(16)))
        val openBelow = anchorBottom + dp(6) + cardH <= rootH - insetBottom - dp(16)
        val topPx = if (openBelow) {
            anchorBottom + dp(6)
        } else {
            (anchorTop - cardH - dp(8)).coerceAtLeast(insetTop + dp(12))
        }
        cardLp.leftMargin = leftPx
        cardLp.topMargin = topPx
        card.pivotX = (anchorLeft + anchor.width * 0.5f - leftPx).coerceIn(0f, compactW.toFloat())
        card.pivotY = if (openBelow) 0f else cardH.toFloat()
        card.alpha = 0f
        card.scaleX = 0.88f
        card.scaleY = 0.88f

        rootView.addView(
            backdrop,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(interpolator)
            .start()
        return backdrop
    }
}
