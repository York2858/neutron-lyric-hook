package io.github.neutronlyrichook

import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal class LibraryScanSourcePopup(
    private val host: View,
    assets: HalcyonModuleAssets,
    sources: List<LibraryScanSource>,
    palette: HalcyonPalette,
    onSelected: (List<LibraryScanSource>) -> Unit,
    onDismiss: () -> Unit
) {
    private val context = host.context
    private val density = host.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()

    private val surface = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, null).apply {
        cornerRadius = dp(16).toFloat()
    }
    private val title = TextView(context).apply {
        text = "选择要扫描的音乐源"
        typeface = assets.sfSemibold
        textSize = 16f
        setPadding(dp(16), dp(14), dp(16), dp(8))
    }
    private val rows = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val scroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxHeight = minOf(dp(360), host.height / 2).coerceAtLeast(dp(80))
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                maxHeight
            } else {
                minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeight)
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        }
    }.apply {
        addView(rows)
    }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, dp(6))
        addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val popup = PopupWindow(panel, dp(296), WRAP_CONTENT, true).apply {
        setBackgroundDrawable(surface)
        elevation = dp(10).toFloat()
        isOutsideTouchable = true
        inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        setOnDismissListener(onDismiss)
    }
    private val rowViews = ArrayList<Pair<TextView, TextView>>()
    private var currentPalette: HalcyonPalette? = null

    init {
        for (source in sources) {
            val path = source.roots.firstOrNull()?.path.orEmpty()
            val details = if (source.roots.size > 1) "$path（共 ${source.roots.size} 个目录）" else path
            addRow(source.label, details, assets) { onSelected(listOf(source)) }
        }
        if (sources.size > 1) {
            addRow("扫描全部音乐源", "${sources.size} 个音乐源", assets) { onSelected(sources) }
        }
        applyPalette(palette)
    }

    private fun addRow(label: String, detail: String, assets: HalcyonModuleAssets, onClick: () -> Unit) {
        val name = TextView(context).apply {
            text = label
            typeface = assets.sfMedium
            textSize = 15f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val path = TextView(context).apply {
            text = detail
            typeface = assets.sfRegular
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            if (detail.isBlank()) visibility = View.GONE
        }
        rows.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(9), dp(16), dp(9))
            isFocusable = true
            addView(name, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(path, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnClickListener {
                dismiss()
                onClick()
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        rowViews.add(name to path)
    }

    fun applyPalette(palette: HalcyonPalette) {
        if (currentPalette == palette) return
        currentPalette = palette
        surface.colors = intArrayOf(palette.middle, palette.bottom)
        surface.setStroke(dp(1), HalcyonPalette.withAlpha(palette.accent, 0.42f))
        title.setTextColor(palette.onBackground)
        val secondary = HalcyonPalette.withAlpha(palette.onBackground, 0.75f)
        val ripple = ColorStateList.valueOf(HalcyonPalette.withAlpha(palette.onBackground, 0.22f))
        rowViews.forEachIndexed { index, (name, path) ->
            name.setTextColor(palette.onBackground)
            path.setTextColor(secondary)
            rows.getChildAt(index).background = RippleDrawable(ripple, null, GradientDrawable().apply {
                setColor(palette.onBackground)
            })
        }
    }

    fun show() {
        popup.width = popup.width.coerceAtMost((host.width - dp(24)).coerceAtLeast(1))
        popup.showAtLocation(host, Gravity.CENTER, 0, 0)
    }

    fun dismiss() = popup.dismiss()
}
